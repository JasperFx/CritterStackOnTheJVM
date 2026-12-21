# Spike 1: batched SQL and resilient execution on the JVM

**Status:** plan, 2026-12-21. Nothing built yet.
**Repo:** `this repository` (new, local, no remote), worked on in its own Claude session.
**Inputs:** `dotnet_baseline.md` (how Marten + Weasel do it today, with 26 testable statements) and
`jvm_options.md` (what pgJDBC, the other drivers and the retry libraries can do), both in this folder.

## The question

Can a Kotlin library on the JVM reproduce what Weasel's `ICommandBuilder` + `NpgsqlBatch` and Marten's
read/write resilience pipelines do today — **one round trip per unit of work, the same retry semantics,
and no allocations of its own beyond what the driver forces** — on a stack that can still share a Spring
JDBC transaction later?

Everything else in the port (Modulith, the query DSL, the event model) sits on top of this layer, which is
why it goes first.

## What the research already settled (do not re-litigate in the spike)

- **Driver: pgJDBC.** It is the only JVM driver that can send Marten's heterogeneous commit in one round
  trip *and* share a Spring/Modulith JDBC transaction. Vert.x pipelines for real but cannot join a JDBC
  transaction; r2dbc-postgresql does not pipeline parameterised statements; jasync and pgjdbc-ng are out.
- **Mechanism: one `PreparedStatement` holding a `;`-separated composite.** pgJDBC splits it client-side
  and sends Parse/Bind/Execute per statement with **one Sync**. Placeholders are `?` numbered across the
  whole composite (renumbered `$1..$k` per statement on the wire), so the builder emits `?`, and a jsonb
  `?` operator must be written `??`. pgJDBC has no pipeline API across separate `execute` calls (#2325).
- **Retry: a hand-written Kotlin `inline` loop** with a reviewed SQLSTATE allowlist, not Resilience4j or
  Spring `RetryTemplate` (≈5 objects per call each, counted from source) and not Failsafe (dormant).
- **Concurrency: blocking core on JDK 25 virtual threads.** JEP 491 removed `synchronized` pinning;
  pgJDBC uses `ReentrantLock`. No `ThreadLocal` pooling (JEP 444).
- **Error shapes differ from Npgsql in one useful way:** HikariCP pool exhaustion is a
  `SQLTransientConnectionException` from `getConnection()`, before anything is sent — distinguishable
  from a mid-flight timeout, unlike in Npgsql. But Hikari copies the last connect failure's SQLSTATE
  (often `08001`) onto it, so classify by type and call site, never by `08*`.

## What the spike must find out

Each question has a pass condition. "Reshape" means the port is still viable but the design changes.

| # | Question | Pass | Reshape if not |
|---|---|---|---|
| Q1 | Does a Marten-shaped commit (upserts to two tables, an `mt_quick_append_events`-style function call with `bigint[]`/`text[]`/`jsonb[]` array parameters, a version-check select) go in **one round trip**? | One Sync and one RTT under 20 ms injected latency | Contribute pipeline mode to pgJDBC (#2325, PRs #4010/#4066), or use the internal `QueryExecutor.execute(Query[], …)` API |
| Q2 | Can a failure **mid-composite** be attributed to the statement that raised it (Marten #5914), given that pgJDBC drops the earlier statements' results when it throws? | The failing statement is identified from the error alone (position, constraint/table name, or statement index) for every failure in the matrix | Attribution moves to the SQL itself (e.g. per-statement markers) or the commit splits |
| Q3 | What does every failure in the error matrix (below) look like on pgJDBC + Hikari, and what state is the connection left in? | A filled-in matrix, measured, equivalent to `reference_npgsql_timeout_vs_broken_matrix` for Npgsql | — (this is a measurement, it cannot fail) |
| Q4 | Can the write and read classifiers keep every one of Marten's safety guarantees (40001 never retried, an unknown outcome poisons the batch, 25P02 chained to its real cause, wrappers walked) **and retry more than Marten can** wherever the JVM can prove the attempt left nothing behind? | The ported `write_retry_classification` and `read_retry_classification` tables pass, every extra retry is backed by a fault-injection test proving it is safe | Document each semantic that cannot be reproduced and why |
| Q5 | Does the library add **zero allocations** for retry on the success path, and how close to the raw-JDBC floor can building and dispatching results get? | Retry: 0 B/op. Builder + dispatch: minimised; every byte above the raw-JDBC floor is attributed to a line of our code and either removed or justified | Name the allocation sources and whether they are ours or the driver's |
| Q6 | How badly does the composite-as-cache-key behaviour hurt (re-parse, cache churn, no server-side prepare, text-only results)? | Shape canonicalisation reaches `prepareThreshold` and binary results for repeating shapes, at a measured shape count | Split into a few stable composites per unit of work and measure the extra round trips |

## Stack

- JDK 25 (Temurin 25.0.5.1, installed), Kotlin 2.x latest stable, Gradle wrapper (Kotlin DSL).
- pgJDBC ≥ 42.7.15, HikariCP 7.1.0.
- `docker-compose.yml` with PostgreSQL (latest, plus 15 to match CI's floor) and **Toxiproxy** in front of it.
  Use a port other than 5432 so it never collides with Marten's container.
- JUnit 5 for tests; JMH via the Gradle JMH plugin with `-prof gc`; async-profiler for allocation flame graphs.
- Connection properties to start from: `autosave=never`, `binaryTransfer=true`, `tcpKeepAlive=true`,
  `socketTimeout` above the server `statement_timeout`, autocommit off. Prefer server `statement_timeout`
  over `setQueryTimeout`.

Out of scope for this spike: Spring transactions and Modulith (the next spike), JSON serialisation
choices beyond "a `String` or `byte[]` reaches the driver", coroutine wrappers, LINQ, schema management.

## Work, in order

### 0. Scaffold
Gradle project, compose file, a test fixture that opens connections directly and through Toxiproxy, and
a round-trip counter (pgJDBC `loggerLevel=TRACE` logs `FE=> Sync`; count them per execute). A hand-written
raw-JDBC composite for the commit shape, as the baseline everything else is compared to.

### 1. Command builder (answers Q1, feeds Q5/Q6)
A Kotlin `CommandBuilder` mirroring `ICommandBuilder`'s surface: `append(sql)`, typed `appendParameter`
overloads (`Long`, `Int`, `Boolean`, `UUID`, `String`, jsonb as `String`/`ByteArray`, `LongArray`,
`Array<String>`), `startNewCommand()`, and a way to bind a pooled array with an explicit count.
- Pending parameters live in parallel primitive arrays plus a reference array and a type tag — no
  `List<Any>`, no boxing, no varargs on the hot path. Bind with `setLong`/`setInt`/`setObject(i, long[])`.
- Compose to one `?` composite; cache the composite `String` per **shape key** so pgJDBC sees the same
  instance (Q6).
- Page by operation count (500, Marten's `UpdateBatchSize`), **total** parameter count (< 65,535 — pgJDBC
  checks the composite, not each statement) and a request-byte cap; put row-returning statements last
  (pgJDBC's deadlock heuristic estimates an undescribed select at 250 bytes, issue #194).
- Port first: Weasel `BatchBuilderTests` (`can_use_the_batcher`,
  `parameterless_sql_is_not_discarded_by_the_next_command`) and baseline statements 1–4 (with `?` in place
  of `$N`; #5569: unassigned pooled array slots reach the server as NULL).

### 2. Execution and result dispatch (answers Q1, Q2)
Execute the composite and walk results strictly in statement order with `getMoreResults()` /
`getUpdateCount()`, dispatching each to its operation's handler (the `IStorageOperation.PostprocessAsync`
and `IQueryHandler.HandleAsync` equivalents).
- Per-statement affected-row counts, never cumulative (#5502).
- Domain failures collected into a list: one → roll back and throw it, more → roll back and throw an
  aggregate (baseline statement 7).
- A read batch of three queries in one round trip; a missing result set is an error; on failure every
  unread item completes exceptionally (#6034).
- Prove Q1 with Toxiproxy at 0, 1 and 20 ms latency and the Sync count.
- Q2: force a failure in statement 1, the middle statement and the last statement (unique violation,
  check violation, function raising) and record what pgJDBC gives back to locate it.

### 3. Error matrix (answers Q3)
Measure each, through Toxiproxy where a network fault is needed. Record exception type and chain,
SQLSTATE, `ServerErrorMessage` present or not, connection state afterwards (`isClosed`, `isValid`, the
next statement's result), and whether a fresh connection fixes it.

| Failure | How to cause it |
|---|---|
| socket timeout, server responsive | `pg_sleep` longer than `socketTimeout` |
| socket timeout, server frozen | `docker pause`, or Toxiproxy `timeout` toxic |
| pool exhaustion | Hikari `maximumPoolSize=1`, hold the connection, request another |
| backend killed | `pg_terminate_backend` from a second connection |
| server restarted | restart the container mid-session |
| server `statement_timeout` | `57014` |
| deadlock | two transactions locking rows in opposite order (`40P01`) |
| lock timeout | `lock_timeout` + a held row lock (`55P03`) |
| serialization failure | Serializable isolation, conflicting writes (`40001`) |
| connection cut mid-batch | Toxiproxy `reset_peer` / `limit_data` while the composite is sending |
| connection cut mid-commit | cut after the composite returns, during `commit()` |
| statement after a failure in the transaction | `25P02`, check it chains to the first error |
| failure inside a deadlock-guard intermediate Sync | composite large enough to trigger `flushIfDeadlockRisk`, then a failure after the Sync |

### 4. Classifiers and the retry loop (answers Q4)
- Port `CoreTests/write_retry_classification.cs` and `read_retry_classification.cs` as pure unit tests
  over synthetic exception graphs (`PSQLException` with and without `ServerErrorMessage`,
  `BatchUpdateException`, Hikari's exception, `SocketTimeoutException` causes, aggregates).
- Write classifier: retry only when every server error is in Marten's allowlist (40P01, 40000, 53000,
  53100, 53200, 53300, 53400, 55000, 55006, 55P03, 57P03, 58000, 58030) and nothing failed on the wire.
  Never 40001.
- **Go beyond Marten where the JVM can prove safety** (decided 2026-12-21). Retry, each backed by a
  fault-injection test:
  - **`NotStarted`: pool exhaustion.** Hikari throws from `getConnection()` before anything is sent, so the
    attempt never began. Marten on .NET must refuse this, because Npgsql reports it exactly like a
    mid-flight read timeout.
  - **A wire failure before `commit()` is called**, when autocommit is off and the composite contains no
    COMMIT: nothing can have committed. Test the residual risk the research flagged — the dead backend may
    still hold row locks until it notices the socket is gone, so the replay could block — and bound it
    (e.g. `idle_in_transaction_session_timeout`, TCP keepalive, a lock wait timeout on the replay).
  - Anything else the error matrix in step 3 shows to be provably safe.
  Each improvement goes in a "Better than Marten on .NET" section of `FINDINGS.md`, with the evidence.
- Read classifier: up to 4 attempts at 50/100/200 ms unless a timeout or 57014 is in the graph; covers
  opening the cursor only, never a failure while reading rows.
- The retry loop re-executes **the same built batch** on a **new connection and transaction** with a
  **new failure list** each attempt (#5585); pooled buffers are released once, after the unit of work
  (#5262); a write at RepeatableRead/Serializable is attempted once (#5528); after-commit hooks run once,
  after the durable commit (#5603).
- Retry machinery as an `inline fun` (Kotlin) plus a Java-facing overload taking a non-capturing
  function and explicit state. Keep the public inline body tiny and delegate to `@PublishedApi internal`
  helpers — an inline body is copied into callers, so it is part of the binary contract.
- Fault-injection versions of the classifier tests against the error matrix from step 3.
- Include the case the baseline flagged as a likely Marten bug: a caller-owned transaction hit by 40P01
  should not burn three more attempts that each end in "transaction unusable".

### 5. Allocation and latency measurement (answers Q5)
JMH with `-prof gc`, reading `gc.alloc.rate.norm` (B/op), on JDK 25 with the default GC:
- **Builder only**, no database: 1, 10 and 100 operations into a reused builder.
- **Retry overhead**, no-op body: no retry vs the inline loop vs Resilience4j vs Spring `RetryTemplate`.
- **End to end** against local PostgreSQL: raw-JDBC composite (the floor) vs the library's composite vs
  `executeBatch` vs N separate `execute`s.
- async-profiler `-e alloc` flame graph of the end-to-end run, to attribute every byte to the driver or
  to us.
- Optional, for an apples-to-apples headline: the same commit shape measured in Marten with
  BenchmarkDotNet `[MemoryDiagnoser]`. That part runs in the Marten session, not the spike repo.

### 6. Composite caching experiment (answers Q6)
Generate a realistic mix of unit-of-work shapes, count distinct shapes, and compare: a fresh composite
string each time; a shape-keyed cached string; and a split into a few stable composites. Check from the
TRACE log whether repeating shapes reach `prepareThreshold` (named statements) and binary result format.

## Deliverables

1. The repo, with the tests from steps 1–4 green and the benchmarks runnable from one Gradle task.
2. `FINDINGS.md` in the repo: the answer to Q1–Q6 with numbers, the filled-in error matrix, the JMH
   tables, a "Better than Marten on .NET" section, and a one-paragraph verdict (go / go with reshape /
   stop) for this layer.
3. A list of pgJDBC contributions worth making, if any (pipeline mode, a public multi-query API, the
   deadlock heuristic, binary jsonb).
4. A list of anything the spike shows to be wrong in Marten itself, for the Marten session.

## Decisions

Made 2026-12-21:
- **Allocations:** no fixed budget. Minimise them; attribute every byte above the raw-JDBC floor.
- **Retry rules:** go beyond Marten's wherever the JVM can prove an attempt left nothing behind (step 4).
  These are a selling point, so record each one with its evidence.

Still open:
- Whether the spike repo gets a GitHub remote, and under which org.

## Found in passing: possible Marten bugs (from reading, not reproduced)

- `AutoClosingLifetime.ExecuteReaderAsync(NpgsqlBatch)` (`AutoClosingLifetime.cs:130-134`) rethrows the
  raw Npgsql exception, so batched reads on the default lifetime skip exception translation, while
  `TransactionalConnection` translates it.
- With `SessionOptions.ForTransaction(tx)`, a retryable `40P01` likely gets three more fast attempts, each
  ending in `SessionTransactionUnusableException`, because the write classifier walks into the inner
  `40P01` and treats it as retryable. No test covers it.
