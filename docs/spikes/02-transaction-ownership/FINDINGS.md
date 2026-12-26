# Spike 2 findings: transaction ownership, with optional Spring joining

> **Renamed (issue #17, 2026-12-21).** Modules `core` → `jasperfx`, `core-kotlin` / `core-ksp` → `jasperfx-kotlin` / `jasperfx-ksp`, `core-ksp-it` / `core-javac-it` → `jasperfx-ksp-it` / `jasperfx-javac-it`, `storage` → `marten`, `spring` → `critterstack-spring`; packages `critterstack.*` → `net.jasperfx.*` (`critterstack.storage` → `net.jasperfx.marten`). The paths and commands below use the new names; the notes on earlier moves keep the names of their day.

> **Split (issue #11, 2026-12-21).** `critterstack-spring` now holds modes B and C only, on Spring Framework without
> Boot; `SpringEventSink` and the fold-in moved to `critterstack-spring-modulith` (package
> `net.jasperfx.critterstack.spring.modulith`). Q2, Q3 and Q6 now run on a plain Spring Framework context that
> reproduces what Boot auto-configured (`JdbcTransactionManager`, the same Hikari settings); Q1 with Modulith, Q4 and Q5
> still run on Spring Boot. The raw evidence `s2-q2q4.md` became `s2-q2.md` (modes A and B, plus mode C's rows without
> Modulith, added by #11) and `s2-q4.md` (the Modulith rows). Re-run after the split, every Q2 and Q4 row below came out
> the same.

> **Renamed (issue #13, 2026-12-26).** The pipeline's `EventSink` is gone: publishing is a `DocumentSessionListener`,
> `PublishIncomingEventsBeforeCommit`, and a listener takes the event or its `EventEnvelope`, no longer a `StreamEvent`.
> `SpringEventSink` below is that listener's first form. The numbers of Q4 and Q5 were not measured again.

> **Code moved (issue #2, 2026-12-21).** The paths and commands below have been updated to the module layout: the low-level JDBC layer is `weasel/` (package `critterstack.weasel`), the Marten-shaped operations and handler pipeline `storage/` (package `critterstack.storage`), the Spring integration `spring/` (package `critterstack.spring`). The numbers were measured before the move.

**Date:** 2026-12-21. **Plan:** [`spike_plan.md`](spike_plan.md).
**Builds on:** spike 1 ([`../01-batching-and-resiliency/FINDINGS.md`](../01-batching-and-resiliency/FINDINGS.md)).

**Stack added:** Spring Boot 4.2.1, Spring Framework 7.1.1 (`JdbcTransactionManager`, auto-configured), Spring
Modulith 2.2.0 with the JDBC event publication registry (schema V2), and Jackson 3 (via Modulith).
`spring.threads.virtual.enabled=true` was set in every Spring context, and the concurrency tests run on virtual threads.

**Legend.** Everything is **measured** unless it is marked *(inferred)*. Raw evidence is regenerated into
`build/spike-results/s2-*.md`.

## Layout and how to run

- **Core** (no Spring dependency):
  - `marten/src/main/kotlin/net/jasperfx/marten/Pipeline.kt`: the aggregate handler pipeline, mode A, handler-level re-run and the
    `AmbientSpring` guard.
  - The `Conflict` outcome in `Classification.kt`.
- **`critterstack-spring/`** (Spring Framework only, no Boot; split from the Modulith code by #11):
  - `SpringTransactions.kt`: mode B (`SpringStartedTransactions`) and mode C (`JoinedTransactions`).
  - Tests: Q2 (`FaultMatrixTests`), Q3 (`JoinedModeTests`) and Q6 (`FootgunAndConcurrencyTests`), on a plain Spring
    Framework context; the shared fault-matrix harness and the mode-C service are its `testFixtures`
    (`net.jasperfx.critterstack.spring.testing`).
- **`critterstack-spring-modulith/`** (package `net.jasperfx.critterstack.spring.modulith`, #11):
  - `PublishIncomingEventsBeforeCommit.kt` (the spike's `SpringEventSink`). The spike's fold-in, `FoldingEventPublicationRepository`, is `PublicationFoldIn`
    since #13: the spike's class passed only `create` and Modulith's abstract methods on, and eleven default methods
    (failed and abandoned publications, resubmission) never reached Modulith's repository.
  - Tests: Q4 (`ModulithFaultMatrixTests`), Q5 (`CostPerCommandTests`), Q1 in mode B with Modulith
    (`ModulithConcurrencyTests`), the smoke test and the allocation profile, on Spring Boot with Modulith.
- **Shared test fixtures** (`weasel/` and `marten/src/testFixtures`): `Db`, `Toxi`, `WireCounter`, `Results` and the `Accounts` decider.

```bash
docker compose up -d
./gradlew :weasel:test :marten:test :spikes:test                                 # core (spike 1 + spike 2 Q1)
./gradlew :critterstack-spring:test :critterstack-spring-modulith:test          # the Spring and Spring Modulith modules
./gradlew :critterstack-spring:test :critterstack-spring-modulith:test -Dspike.pg=15   # the same on PostgreSQL 15
```

## Verdict

**Owned-by-default is right, and mode B is the Spring entry point to recommend.** When the pipeline starts the Spring
transaction itself (mode B), a Spring user gets atomicity with Modulith and with their own Spring-managed writes, and
keeps **every** retry mode A has. Across all 9 faults from the error matrix, mode B classified exactly like mode A.
It costs the same 3 round trips per command and 1.5 KB more per command than mode A.

Handler-level re-run makes 40001 and optimistic version conflicts safe to retry at any isolation level. That turns
Marten's #5528 refusal into a non-event, and the negative control reproduces #5528's lost update on demand.

Joined mode (C) behaves correctly under every Spring rule tested, and never retries. The footgun is real, and the
guard costs 4.6 ns per command.

Modulith is atomic with the store in modes B and C under every fault tested. Its costs are elsewhere:
- one extra round trip per event, which the store can fold into its own composite;
- ~55 KB allocated per event, of which ~45 KB disappears by defining a `JsonMapper` bean.

---

## Q1: owned mode with handler-level re-run. **Pass**

The pipeline runs load → decide → append from a fresh read on every attempt:

1. **Load, one round trip:** stream version `[for update]` plus the stream's events, as one composite.
2. **Append, one round trip:** quick append with the expected version, plus an inline snapshot upsert.
3. **Commit.**

A warm command costs **3 Syncs**. The handler loop re-runs on `Conflict` (40001, MT003, optimistic
`ConcurrencyException`), `RolledBack`, `NotStarted` and `DiedUncommitted`. It never re-runs `Unknown` (a lost commit
response) or a deterministic error such as a refused command.

16 virtual threads × 25 deposits on **one** stream: 400 commands, each with a unique amount, so a lost or doubled update
shows up in the sums. Hikari pool of 16.

| scenario | isolation | fetch | expected version | committed | failed | events = committed | snapshot = sum of committed | lost update | attempts mean / max | p50 / p99 latency | wall |
|---|---|---|---|---|---|---|---|---|---|---|---|
| handler re-run | ReadCommitted | optimistic | yes | 395 | 5 EventStreamUnexpectedMaxEventIdException | yes | yes | no | 1.35 / 12 | 0.804 / 222.762 ms | 387 ms |
| handler re-run | ReadCommitted | for update | yes | 400 | 0 | yes | yes | no | 1.00 / 1 | 1.988 / 110.81 ms | 238 ms |
| handler re-run | RepeatableRead | optimistic | yes | 398 | 2 ConcurrentUpdateException | yes | yes | no | 1.83 / 12 | 1.112 / 214.16 ms | 487 ms |
| handler re-run | RepeatableRead | for update | yes | 399 | 1 PSQLException | yes | yes | no | 1.70 / 12 | 0.936 / 191.758 ms | 410 ms |
| handler re-run | Serializable | optimistic | yes | 398 | 2 ConcurrentUpdateException | yes | yes | no | 1.94 / 11 | 1.062 / 160.11 ms | 520 ms |
| handler re-run | Serializable | for update | yes | 400 | 0 | yes | yes | no | 1.80 / 12 | 0.943 / 166.161 ms | 396 ms |

| scenario | isolation | fetch | expected version | committed | failed | events = committed | snapshot = sum of committed | lost update | attempts mean / max | p50 / p99 latency | wall |
|---|---|---|---|---|---|---|---|---|---|---|---|
| **document state, batch replay of 40001** (#5528) | Serializable | optimistic | no | 400 | 0 | yes | **no** (11430 vs 80200) | **YES** | 1.89 / 11 | 0.883 / 102.999 ms | 321 ms |
| document state, batch replay, 40001 refused (Marten) | Serializable | optimistic | no | 171 | 229 ConcurrentUpdateException | yes | yes | no | 1.00 / 1 | 0.996 / 75.153 ms | 155 ms |
| document state, handler re-run | Serializable | optimistic | no | 399 | 1 ConcurrentUpdateException | yes | yes | no | 1.69 / 12 | 0.837 / 154.974 ms | 369 ms |
| document state, handler re-run | ReadCommitted | optimistic | no | 400 | 0 | yes | **no** (32566 vs 80200) | **YES** | 1.00 / 1 | 0.614 / 89.677 ms | 129 ms |

- **No lost update at any isolation level**, optimistic or exclusive.
- The few failures (0–3 of 400) are commands that lost the race 12 times in a row (`maxAttempts`) and surfaced the
  conflict to the caller. That is a deterministic answer, never a partial write.
- **Exclusive fetch (`for update`) at ReadCommitted needs no retry at all**: 400/400, one attempt each. At
  RepeatableRead and Serializable the `for update` itself raises 40001 under contention, and the handler re-runs it.
- **The negative control reproduces #5528:**
  - Replaying the *built* batch on 40001, with document state at Serializable, loses updates. The balance ends at
    11,430 where it should be 80,200.
  - Marten's actual behaviour, refusing 40001, loses nothing, but 229 of 400 commands fail.
  - Handler re-run on the same document workload commits 399/400 with no loss (one command used up its 12 attempts and surfaced the conflict).
  - At ReadCommitted, without an expected version, nothing detects the conflict. The expected version is what makes
    ReadCommitted safe, and the pipeline always sends one.
- The same contention test in **mode B with Modulith**: 8 virtual threads × 25 deposits (measured on PG15): committed 199, failed 1, attempts mean 1.38 / max 11; events 199, snapshot 20082 = 20082, publication rows 199, listener received 199. Nothing lost, and exactly one publication and one listener delivery per committed event.

## Q2: mode B, the pipeline starts the Spring transaction. **Pass: identical classification**

`SpringStartedTransactions` calls `PlatformTransactionManager.getTransaction()` itself and obtains its connection with
`DataSourceUtils`, so `JdbcTemplate` and Modulith share it. It tracks the phase as follows:

- **Acquire** is `getTransaction()`. Hikari exhaustion arrives as `CannotCreateTransactionException` →
  `SQLTransientConnectionException`, and nothing has been sent.
- **Commit** is set by our own `TransactionSynchronization`. It is registered last with `LOWEST_PRECEDENCE`, so every
  other `beforeCommit` callback still runs under Execute, and only Spring's `doCommit` runs under Commit.
- **AfterCommit** is set by a second synchronization with `HIGHEST_PRECEDENCE`.

Mode B refuses to start inside an active transaction, because there it would silently become mode C. The classifier
walks Spring's wrappers (`CannotCreateTransactionException`, `TransactionSystemException`, `DataAccessException`) to the
SQL cause and never consults Spring's transient/non-transient hierarchy.

| fault (attempt 1 only) | mode A: attempt-1 failure → outcome | mode B: attempt-1 failure → outcome | both |
|---|---|---|---|
| none | – | – | committed, 1 attempt |
| domain refusal (decide throws) | InsufficientFunds → Deterministic | InsufficientFunds → Deterministic | failed, 0 rows |
| pool exhaustion | SQLTransientConnectionException → **NotStarted** | **CannotCreateTransactionException** → SQLTransientConnectionException → **NotStarted** | committed on attempt 2 |
| connection cut before commit | CommandException → 08006 → EOF → DiedUncommitted | same | committed on attempt 2 |
| backend killed before commit | CommandException → 57P01 → DiedUncommitted | same | committed on attempt 2 |
| lock timeout | CommandException → 55P03 → RolledBack | same | committed on attempt 2 |
| version conflict at ReadCommitted | EventStreamUnexpectedMaxEventIdException → MT003 → **Conflict** | same | committed on attempt 2 |
| serialization failure at Serializable | ConcurrentUpdateException → 40001 → **Conflict** | same | committed on attempt 2 |
| commit response lost | 08006 → SocketTimeout → **Unknown** | **TransactionSystemException** → SQLException → **Unknown** | failed, **committed anyway** (1 row), never re-run |

## Q3: mode C, joined. **Pass: one test per rule**

- No retry inside a joined transaction: a 55P03 that mode A would re-run (RolledBack) is attempted once and surfaced to the caller, who owns any retry, outside its transaction (cf. Marten #6360). ✓
- A failed flush marks the transaction rollback-only: the caller swallowed `EventStreamUnexpectedMaxEventIdException` (our exception, not a Spring `DataAccessException`) and its commit became `UnexpectedRollbackException`; the caller's own row was rolled back. ✓
- The store never commits: its events are invisible to another connection before the caller commits (0), and the caller's rollback removes them (0). ✓
- `NESTED`: a store failure (a SQL error, MT003) inside the savepoint scope rolls back only that scope; the outer transaction continues and commits its own row (no 25P02). ✓
- Same physical connection as `JdbcTemplate` in the same transaction: backend pid 15905 for both. ✓
- Spring's isolation reaches the connection (`@Transactional(isolation = SERIALIZABLE)` → `serializable`), and read-only does too: the append fails with 25006. ✓
- `REQUIRES_NEW`: the store joins the NEW transaction (backend 15906 vs the outer 15905); its events commit although the outer transaction rolls back. ✓
- A refused command (decide throws before any write) does NOT mark rollback-only: the caller caught it and committed its own row. ✓
- After-commit hooks run through `TransactionSynchronization.afterCommit`: once after the caller's commit (the events were already visible to another connection), never after its rollback. ✓

Two design points came out of these tests:
- **Rollback-only must be global to be loud.** Marking the declarative status rollback-only, which is "local", makes
  Spring roll back *silently* at commit. A caller that swallowed our exception would think it committed. Joined mode
  therefore marks the connection holder, which fails the caller's commit with `UnexpectedRollbackException`. Inside a
  `NESTED` scope, where the status holds a savepoint, it marks only that scope.
- **A refused command does not mark anything.** The pipeline records whether it had sent writes, and only then does
  joined mode mark the transaction rollback-only.

## Q4: atomicity with Spring Modulith 2.2. **Pass in modes B and C. Mode A gets phantoms**

Each appended event is published as a Spring application event inside the transaction, with Modulith's JDBC registry
and one `@ApplicationModuleListener` (`@Async`, `REQUIRES_NEW`, after commit). The same faults, with Modulith on:

| fault | mode | attempt-1 failure | attempt-1 outcome | attempts | result | deposits committed | publication rows | listener received |
|---|---|---|---|---|---|---|---|---|
| none | B + Modulith | – | – | 1 | committed | 1 | 1 | 1 |
| none | C + Modulith | – | – | 1 | committed | 1 | 1 | 1 |
| domain refusal (decide throws) | B + Modulith | InsufficientFunds | Deterministic | 1 | failed: InsufficientFunds | 0 | 0 | 0 |
| domain refusal (decide throws) | C + Modulith | InsufficientFunds | Deterministic | 1 | failed: InsufficientFunds | 0 | 0 | 0 |
| pool exhaustion | B + Modulith | CannotCreateTransactionException → SQLTransientConnectionException | NotStarted | 2 | committed | 1 | 1 | 1 |
| pool exhaustion | C + Modulith | – | – | 1 | failed: CannotCreateTransactionException | 0 | 0 | 0 |
| connection cut before commit (reset_peer) | B + Modulith | CommandException → PSQLException(08006) → EOFException | DiedUncommitted | 2 | committed | 1 | 1 | 1 |
| connection cut before commit (reset_peer) | C + Modulith | CommandException → PSQLException(08006) → EOFException | Unknown | 1 | failed: TransactionSystemException | 0 | 0 | 0 |
| backend killed before commit (57P01) | B + Modulith | CommandException → PSQLException(57P01) | DiedUncommitted | 2 | committed | 1 | 1 | 1 |
| backend killed before commit (57P01) | C + Modulith | CommandException → PSQLException(57P01) | Unknown | 1 | failed: TransactionSystemException | 0 | 0 | 0 |
| lock timeout (55P03) | B + Modulith | CommandException → PSQLException(55P03) | RolledBack | 2 | committed | 1 | 1 | 1 |
| lock timeout (55P03) | C + Modulith | CommandException → PSQLException(55P03) | RolledBack | 1 | failed: CommandException | 0 | 0 | 0 |
| version conflict at ReadCommitted (MT003) | B + Modulith | EventStreamUnexpectedMaxEventIdException → PSQLException(MT003) | Conflict | 2 | committed | 1 | 1 | 1 |
| version conflict at ReadCommitted (MT003) | C + Modulith | EventStreamUnexpectedMaxEventIdException → PSQLException(MT003) | Conflict | 1 | failed: EventStreamUnexpectedMaxEventIdException | 0 | 0 | 0 |
| serialization failure at Serializable (40001) | B + Modulith | ConcurrentUpdateException → PSQLException(40001) | Conflict | 2 | committed | 1 | 1 | 1 |
| serialization failure at Serializable (40001) | C + Modulith | ConcurrentUpdateException → PSQLException(40001) | Conflict | 1 | failed: ConcurrentUpdateException | 0 | 0 | 0 |
| commit response lost (timeout toxic) | B + Modulith | TransactionSystemException → SQLException | Unknown | 1 | failed: TransactionSystemException | 1 | 1 | 0 |
| commit response lost (timeout toxic) | C + Modulith | – | – | 1 | failed: TransactionSystemException | 1 | 1 | 0 |
| none | A + Modulith | – | – | 1 | committed | 1 | 1 | 0 |
| version conflict at ReadCommitted (MT003) | A + Modulith | EventStreamUnexpectedMaxEventIdException → PSQLException(MT003) | Conflict | 2 | committed | 1 | 2 | 0 |

- **Event rows and publication rows agree** in every row: both committed, or both absent.
- **The listener runs only after commit**, and only for the attempt that committed. Re-runs publish nothing extra
  (#2030's in-memory leak was not observed on this path).
- When the **commit response is lost**, both rows are committed but the listener never runs, because Spring's
  `afterCommit` is skipped. The publication stays incomplete, and Modulith resubmits it on restart (or through its
  resubmission API). That is the correct outcome for an unknown commit.
- **Mode A gets nothing atomic from Modulith, and gets something worse: phantom publications.** Outside a Spring
  transaction, Modulith still inserts the publication row, but through `JdbcTemplate` on **another, autocommitted
  connection**, before the store's append, and the transactional listener never runs. A command that re-ran after an
  MT003 conflict left **2 publication rows for 1 event**. A mode-A user who wants Modulith must use mode B, which is
  the input for the outbox decision below.

## Q5: round trips and allocations per command

The workload is one deposit, so one event, with state loaded from the snapshot so the load has a constant size.
Allocation is read with `ThreadMXBean.getCurrentThreadAllocatedBytes`, the counter JMH's `-prof gc` reads, on the
calling thread, over 2,000 commands after 3,000 warm-up commands. Modulith's async listener runs on other threads, so
its round trips are shown separately and its allocations are not included.

| variant | Syncs / command (calling thread) | Syncs: command + Modulith's async listener | ms / command at 0 ms | at 1 ms | at 20 ms | B / command (calling thread) | above A |
|---|---|---|---|---|---|---|---|
| A owned | 3 | 3 + 0 | 2.01 | 5.78 | 70.2 | 9,596 | — |
| B pipeline-started Spring tx | 3 | 3 + 0 | 1.66 | 5.30 | 69.9 | 11,091 | +1,494 |
| B + Modulith | 4 | 4 + 4 | 1.78 | 7.32 | 93.5 | 64,793 | +55,196 |
| B + Modulith, publication folded in | 3 | 3 + 2 | 1.73 | 5.34 | 69.8 | 63,296 | +53,699 |
| B + Modulith, with a `JsonMapper` bean | 4 | 4 + 4 | 1.28 | 6.45 | 92.5 | 19,374 | +9,777 |
| B + Modulith, `JsonMapper` bean, folded in | 3 | 3 + 2 | 1.93 | 5.66 | 71.3 | 18,544 | +8,947 |
| C joined (`@Transactional` proxy) | 3 | 3 + 0 | 1.66 | 5.34 | 71.0 | 10,512 | +916 |
| C + Modulith | 4 | 4 + 4 | 2.37 | 7.18 | 93.1 | 63,680 | +54,084 |
| C + Modulith, publication folded in | 3 | 3 + 2 | 1.27 | 4.95 | 68.1 | 62,869 | +53,273 |

Publications after the run: 30246; incomplete after draining the async listener backlog (6 ms): 0. Folded-in rows are completed by the listener exactly like Modulith's own.

- **Modes B and C cost no extra round trip** (3 Syncs, like A). Spring adds ~1.5 KB per command in mode B and ~0.9 KB
  in mode C. Mode C's figure includes the `@Transactional` proxy, and mode B's includes our two phase
  synchronizations.
- **Modulith adds one round trip per event on the command path** (+23 ms per command at 20 ms latency: 93.5 vs 70.2 ms). The listener
  then does 2–4 more round trips on its own connection, asynchronously: 4 normally, 2 in the folded-in runs. I did
  not investigate why the count differs. Since #13 *(inferred)*: the spike's fold-in did not pass on the calls with which
  Modulith marks a publication as processing and completed, so those statements were never sent.
- **The fold-in works.** (#13 rebuilt it as `PublicationFoldIn`, which wraps Modulith's bean in place.) `FoldingEventPublicationRepository` is registered `@Primary`, which Modulith's JDBC bean
  allows because it is not `@ConditionalOnMissingBean`. It adds Modulith's own V2 `INSERT` to the store's composite
  when a unit of work is being built on the publishing thread. Results:
  - The command is back to **3 round trips**, matching mode A's latency at 20 ms (69.8 vs 70.2 ms).
  - Every folded-in publication was completed by the listener exactly like Modulith's own rows (0 incomplete
    afterwards).
  - It relies on `create()` running synchronously on the publishing thread (a `ThreadLocal` scope, not a pool), which
    Modulith does not promise.
- **Modulith's ~55 KB per event is mostly a fixable default.** The async-profiler `event=alloc` attribution of the
  command path (`tools/alloc_attribution_spring.py`) puts **79%** of its bytes in `publishEvent`, dominated by Jackson
  3: `BufferRecycler` buffers, symbol tables, `AnnotatedMethod` introspection and `Method.copy`. The cause is in
  Modulith's `JacksonEventSerializer`: `mapper.getIfAvailable(() -> defaultMapper())` builds a **new `JsonMapper` for
  every event** when the context has no `JsonMapper` bean. That is the case with Boot plus the Modulith JDBC starter
  and no Jackson starter *(inferred about other setups)*. Defining one `JsonMapper` bean cuts Modulith's cost from
  ~55 KB to **~9.7 KB per event**, measured.

## Q6: the footgun. **Measured, and guarded**

- Owned mode inside `@Transactional` on the same DataSource, guard OFF: the store ran on backend 15892, the caller on 15891; the caller rolled back and the store's deposit survived (1 row). Two transactions, silently.
- Guard ON (the default): `AmbientTransactionException` before anything is acquired or sent; the message names both opt-ins and `allowAmbientTransaction`.
- A Spring transaction on a different DataSource does not trip the guard; mode B also refuses to start inside an active transaction (it would silently become mode C).
- Guard cost, no transaction active: 10.6 ns and 0.00 B per check (ThreadMXBean, 2000000 checks). Spring is found reflectively, so the core keeps no Spring dependency.

The guard is the plan's recommendation: fail fast, name both opt-ins, and offer `allowAmbientTransaction` to run
independently on purpose. It lives in the **core** and finds Spring reflectively: two `MethodHandle`s, resolved once,
null without Spring. So it protects users who never add the Spring module. The guard is keyed by DataSource, so a
Spring transaction on another database does not trip it.

---

## What a Spring user gives up in each mode

| | A. owned (default) | B. pipeline-started Spring transaction | C. joined (`@Transactional`) |
|---|---|---|---|
| Atomic with Modulith, `JdbcTemplate`, JPA on the same DataSource | **no** (Modulith: phantom publications) | yes | yes |
| Handler-level re-run (40001, conflicts) | yes | yes | **no**: the caller owns retry, outside its transaction |
| Beyond-Marten retries (`NotStarted`, `DiedUncommitted`) | yes | yes | **no** |
| Who controls isolation and read-only | the pipeline | the pipeline (`ISOLATION_DEFAULT` at ReadCommitted, so no `SET` per transaction) | the caller's `@Transactional` (honoured) |
| Round trips per command (+1 per event with Modulith, unless folded in) | 3 | 3 | 3 |
| Allocation above mode A | — | ~1.5 KB | ~0.9 KB (+ the caller's proxy) |
| Can be called inside an active transaction | no: the guard fails fast | no: refuses (it would become C) | it requires one |
| Failure surfaced as | our exception | our exception (Spring wrappers only at commit) | our exception; the transaction is marked rollback-only if writes were sent |

## Additions to "Better than Marten on .NET"

| improvement | Marten on .NET | JVM pipeline | evidence |
|---|---|---|---|
| **40001 at RepeatableRead or Serializable is retried safely** | refused (#5528: replaying the built batch loses updates) | the handler re-runs load → decide → append from a fresh read | document state at Serializable, 16 × 25 contended commands: Marten-style refusal fails 229/400; batch replay loses updates (11,430 vs 80,200); handler re-run commits 399/400, nothing lost |
| **Optimistic version conflicts (MT003) are retried** inside the pipeline | surfaced to the caller | re-run by default (the plan's recommendation) | 400 contended commands at ReadCommitted: 395–400 committed, no lost update, mean 1.35–1.94 attempts |
| **Retries survive a Spring-managed transaction** | an ambient or external transaction gets no retries | mode B keeps every outcome of mode A | the Q2 table: 9/9 faults classify identically |
| **A caller cannot commit half a unit of work by swallowing the store's exception** | n/a | joined mode marks global rollback-only, so the caller's commit fails loudly | Q3: `UnexpectedRollbackException`, caller's row rolled back |

## Spring and Modulith contributions worth making (none filed; each needs your go-ahead)

1. **Modulith `JacksonEventSerializer`: cache the default `JsonMapper`.** It is rebuilt for every event when no bean
   exists. Measured at ~45 KB allocated per event. The fix is a one-line memoisation.
2. **Modulith: an SPI to hand publication writes to a store's own batch.** The fold-in works today only by wrapping the
   repository as `@Primary` and relying on `create()` being synchronous on the publishing thread. A supported "deferred
   create" hook would make it a stable integration point. *(The plan's #1988 context was not re-checked here.)*
3. **Modulith: publishing outside a transaction should warn, or fail.** Today it writes an autocommitted publication
   whose transactional listener never runs: an incomplete publication that later gets resubmitted, and a duplicate per
   re-run. Measured in Q4.
4. Spring Framework: nothing to file. The silent rollback for local rollback-only is documented behaviour. The
   library has to choose global rollback-only, as joined mode does.

## Decisions taken from the plan's recommendations (confirmed by Jeremy, 2026-12-21)

- **Q6 guard:** fail fast by default, opt out with `PipelineOptions.allowAmbientTransaction` (implemented).
- **Optimistic version conflicts:** re-run by default inside the pipeline (implemented). Direct session use is not part
  of this spike.
- **Store-owned outbox:** still a follow-up. Q4 shows that mode-A users get no transactional messaging from Modulith,
  only phantoms, while modes B and C cover the need with Modulith. So the outbox matters only for users who want
  neither Spring transactions nor Modulith.

## Not done, and caveats

- No JMH for the Spring modes. Allocation comes from the same `ThreadMXBean` counter, on the calling thread only.
- JPA was not tested here. #14 measured mode B under `JpaTransactionManager`: [`JPA_FINDINGS.md`](JPA_FINDINGS.md). What
  this document inferred, that a flush failing inside `doCommit` is classified `Unknown`, holds only when the
  connection dies in the flush; a failure with a SQLSTATE is classified by it.
- Spring Boot auto-configuration polish, coroutines, the daemon and LINQ are out of scope, as planned.

**Test runs.**

- **PostgreSQL 18.7:** everything is green.
  - Core: 125/125, which includes spike 2's Q1.
  - Spring module: 15/15, plus 1 profiling-only test that is skipped unless `-Pasprof` is set.
- **PostgreSQL 15.19:** Q1 (4/4) and the whole Spring module (15/15) are green.
