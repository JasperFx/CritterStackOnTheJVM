# Spike 2: transaction ownership, with optional Spring joining

**Status:** plan, 2026-12-21. Nothing built yet.
**Repo:** `this repository`, building on spike 1's library (`CommandBuilder`, composite execution,
classifiers, `RetryPolicy`). Spike 1's results are in that repo's `FINDINGS.md`.

## The decision this spike serves

Decided 2026-12-21: **the store owns its transaction by default, and joining a Spring-managed transaction is an
opt-in mode**, mirroring Marten's lifetimes (the default `AutoClosingLifetime` vs `ForTransaction(tx)` / ambient).

Why: spike 1 showed that once Spring owns the connection and `commit()`, the store cannot know whether a failure
happened before the commit was sent. The two retries Marten on .NET cannot make (pool exhaustion as `NotStarted`,
a connection that died before `commit()`) are then unavailable, and Spring's exception translation treats `40001`
as transient. Joining Spring buys only one thing: atomicity with other Spring-managed writes (Spring Modulith's
publication rows, JPA, `JdbcTemplate`, namastack-outbox). That is worth offering, not worth making the default.

## What the spike must find out

| # | Question | Pass |
|---|---|---|
| Q1 | **Owned mode with handler-level retry.** If the command pipeline owns the transaction and retries by re-running load → decide → append from a fresh read (instead of replaying already-built SQL, as Marten does), can it safely retry what Marten must refuse, including `40001` at Serializable and optimistic version conflicts? | Concurrent conflicting commands at ReadCommitted, RepeatableRead and Serializable lose no update; every command either commits once or fails with a deterministic error. The negative control (replaying the built batch on `40001`) reproduces #5528's lost update |
| Q2 | **Library-started Spring transaction** (call it mode B). If the pipeline opens the transaction itself through Spring's `PlatformTransactionManager` (a `TransactionTemplate` around load → decide → append), so Modulith and JPA writes join it, does the library still know the phase (before vs during commit) and keep the beyond-Marten retries? | Fault injection from spike 1's error matrix gives the same classification as owned mode, including `NotStarted` when Hikari exhaustion arrives as `CannotCreateTransactionException` |
| Q3 | **Joined mode** (mode C: the caller's `@Transactional` is already active). Does the store join correctly: same connection, never commits or rolls back, marks the transaction rollback-only when its flush fails, runs after-commit hooks once and only after a real commit, honours Spring's isolation, read-only, `REQUIRES_NEW` and `NESTED` (savepoint)? | A test per rule. No retries at all in this mode, and the error reaching the caller is the unwrapped cause |
| Q4 | **Atomicity with Spring Modulith 2.2.** In modes B and C, publishing appended events as Spring application events records Modulith's publication rows in the same commit as the events. A rollback leaves neither. `@ApplicationModuleListener` runs only after commit | Measured with the JDBC registry: event rows and publication rows always agree, including under each fault from the error matrix |
| Q5 | **Round trips and allocations per command** in modes A, B and C, against spike 1's floor. In particular: does Modulith's publication insert cost an extra round trip, and can it be folded into the store's composite (for example through a custom `EventPublicationRepository` that hands `create()` to the session)? | Numbers for each mode. The fold-in either works or is documented as blocked, with the reason (e.g. Modulith #1988: built-in repositories do not back off) |
| Q6 | **The footgun.** What happens when an owned-mode session is used inside an active `@Transactional` without opting in? Two transactions on two connections, silently | The behaviour is measured, and the chosen guard (see Decisions) is implemented and tested |

## Modes, as the spike should build them

| Mode | Who opens and commits | Retries | Atomic with Spring-managed writes |
|---|---|---|---|
| **A. Owned** (default) | The library, on its own pool checkout | Handler-level re-run, plus spike 1's beyond-Marten rules | No |
| **B. Library-started Spring transaction** (opt-in) | The library, through Spring's `PlatformTransactionManager` | Handler-level re-run, if Q2 passes | Yes |
| **C. Joined** (opt-in) | The caller's `@Transactional` | None inside; the caller owns retry, outside its transaction | Yes |

Mode B is the interesting bet: if it passes Q2, a Spring user gets atomicity with Modulith **and** the better
retries, as long as the command pipeline, not the caller, starts the transaction. That is how Wolverine's
aggregate handler workflow already works in .NET: the framework owns the unit of work around the handler.

## Stack

Spike 1's stack (JDK 25, Kotlin, pgJDBC 42.7.15, HikariCP 7.1.0, PostgreSQL 18 and 15, Toxiproxy, JMH) plus:
- Spring Framework 7.1.x and Spring Boot 4.2.x (`spring-jdbc`, `JdbcTransactionManager`), with
  `spring.threads.virtual.enabled=true` for at least one run.
- Spring Modulith 2.2.0 with the JDBC event publication registry on PostgreSQL.
- Optional comparison: Spring Data JDBC or a plain `JdbcTemplate` write in the same transaction, as the stand-in
  for "the application's own writes".

Keep spike 1's code as a library module and put the Spring work in a separate Gradle module, so the core stays
free of Spring dependencies (the eventual `-spring` / `-spring-modulith` split).

Out of scope: Spring Boot auto-configuration polish, coroutines, the async daemon and subscriptions, a store-owned
outbox (named in Decisions as a follow-up), .NET schema compatibility, LINQ.

## Work, in order

### 0. Minimal aggregate handler pipeline
A Kotlin `handle(command)` that:
1. derives the stream id from the command;
2. loads in **one round trip**: a composite of `select version from mt_streams where id = ? [for update]` and the
   stream's events (the `FetchForWriting` / `FetchForExclusiveWriting` shape), folded with an explicit
   `evolve(state, event)`;
3. calls a pure `decide(command, state): List<Event>`;
4. appends through spike 1's composite (`mt_quick_append_events` with the expected version, plus one inline
   snapshot upsert), then commits.

Side effects only through returned events (and later, outgoing messages), so the handler is safe to re-run.

### 1. Owned mode and handler-level retry (Q1)
- Classifier outcome for the **handler** loop: re-run on `RolledBack`, `StaleSnapshot` (`40001`), the
  optimistic version conflict, and spike 1's `NotStarted` / `DiedUncommitted`; never on `Unknown` (lost commit
  response), never on deterministic errors.
- Concurrency tests: N threads (virtual) issuing conflicting commands against one stream at each isolation level,
  asserting the final state equals a serial execution and the event count matches the commands that reported
  success.
- Negative control: the same workload with spike 1's batch replay on `40001`, which should lose updates (#5528).
- Record attempts, back-off and latency distribution under contention, and whether exclusive fetch (`for update`)
  needs any retry at all.

### 2. Mode B: the library starts the Spring transaction (Q2)
- The pipeline wraps load → decide → append in Spring's transaction (programmatic `TransactionTemplate` or
  `PlatformTransactionManager.getTransaction/commit` directly, whichever exposes the phase), with the store's
  session obtaining its connection through `DataSourceUtils`.
- Track the phase explicitly: acquire (inside `getTransaction`), execute, commit. Re-run spike 1's fault injection
  (pool exhaustion, cut mid-batch, cut during commit, deadlock, lock timeout, `40001`) through this path and compare
  the classifications with owned mode.
- Unwrap Spring's exceptions before classifying (`CannotCreateTransactionException`, `TransactionSystemException`,
  `DataAccessException`); never classify by Spring's transient/non-transient hierarchy.

### 3. Mode C: joined (Q3)
One test per rule: same physical connection as `JdbcTemplate` in the same transaction; no `commit()`/`rollback()`/
`close()` by the store (`DataSourceUtils.releaseConnection`); a failed flush marks rollback-only and surfaces the
original cause; after-commit hooks through `TransactionSynchronization.afterCommit`, once, and not after rollback;
Spring's isolation and read-only reach the connection; `REQUIRES_NEW` gets a separate session/transaction;
`NESTED` with a savepoint rolls back only the store's work inside it. No retry inside the joined transaction,
including for an error that would be retryable in mode A (compare #6360 in Marten).

### 4. Spring Modulith atomicity (Q4)
- Publish each appended event as a Spring application event inside the transaction (modes B and C), with the JDBC
  registry enabled and one `@ApplicationModuleListener`.
- Assert, for success, domain failure, and every fault from the error matrix: event rows and `event_publication`
  rows commit or vanish together; the listener runs only after commit; nothing is published when the handler
  re-runs, except from the attempt that committed. (Watch Modulith #2030: in-memory publications leaking on
  rollback.)
- Document what a mode-A user gets instead (nothing atomic with Modulith), as input to the outbox decision.

### 5. Round trips, allocations and the publication fold-in (Q5)
- Count Syncs per command in A, B and C, with and without Modulith, at 0/1/20 ms injected latency.
- JMH `-prof gc` B/op per command for each mode, with spike 1's floor as the baseline; attribute Spring's own
  allocations (transaction status objects, synchronization lists, `ThreadLocal` maps under virtual threads).
- Try folding Modulith's `event_publication` insert into the store's composite through a custom
  `EventPublicationRepository`. Report whether it works, what it costs in round trips, and what upstream change it
  would need.

### 6. The footgun guard (Q6)
Measure what happens today when owned mode runs inside an active `@Transactional` on the same `DataSource`, then
implement the guard chosen in Decisions and test it.

## Deliverables

1. The Spring module and tests in the spike repo, green on PostgreSQL 18 and 15.
2. A spike 2 section (or `FINDINGS-2.md`) answering Q1–Q6 with measured evidence, plus a table of what a Spring
   user gives up in each mode.
3. Additions to the "Better than Marten on .NET" list, if handler-level retry passes Q1.
4. Any Spring or Modulith contributions worth making, each needing your go-ahead.

## Decisions

Made 2026-12-21:
- The store owns its transaction by default; joining Spring is opt-in.

Still open, with recommendations:
- **Q6 guard:** when owned mode sees an active Spring transaction on the same `DataSource` and the user has not
  opted in. Recommendation: fail fast with an error that names the two opt-ins (join, or start the transaction
  through the pipeline), with a setting to allow it deliberately. Silently opening a second transaction is the
  Marten-style surprise to avoid.
- **A store-owned outbox** (outgoing messages written into the same composite as the events, relayed after commit)
  so mode-A users get transactional messaging without Spring. Recommendation: a follow-up spike once this one shows
  how much of the need Modulith covers in modes B and C.
- **Optimistic version conflicts:** re-run the handler automatically, or surface them to the caller as Marten does
  today. Recommendation: re-run by default inside the command pipeline (that is the decider's purpose), surface them
  for direct session use.
