# Spike 1 findings: batched SQL and resilient execution on the JVM

> **Renamed (issue #17, 2026-12-21).** Modules `core` → `jasperfx`, `core-kotlin` / `core-ksp` → `jasperfx-kotlin` / `jasperfx-ksp`, `core-ksp-it` / `core-javac-it` → `jasperfx-ksp-it` / `jasperfx-javac-it`, `storage` → `marten`, `spring` → `critterstack-spring`; packages `critterstack.*` → `net.jasperfx.*` (`critterstack.storage` → `net.jasperfx.marten`). The paths and commands below use the new names; the notes on earlier moves keep the names of their day.

> **Code moved (issue #2, 2026-12-21).** The paths and commands below have been updated to the module layout: the low-level JDBC layer is `weasel/` (package `critterstack.weasel`), the Marten-shaped operations and handler pipeline `storage/` (package `critterstack.storage`), the experiments and benchmarks are `spikes/`. The numbers were measured before the move.

> Spike 2 (transaction ownership, Spring, Modulith) is in [`../02-transaction-ownership/FINDINGS.md`](../02-transaction-ownership/FINDINGS.md).

**Date:** 2026-12-21. **Plan:** [`spike_plan.md`](spike_plan.md), with its inputs [`dotnet_baseline.md`](dotnet_baseline.md) and [`jvm_options.md`](jvm_options.md).
**Stack measured:** Temurin 25.0.5.1 (default G1), Kotlin 2.5.0, pgJDBC 42.7.15, HikariCP 7.1.0, PostgreSQL 18
(`postgres:latest`), Toxiproxy 2.13.0, JMH 1.37, async-profiler 4.6, on an 18-core Apple-silicon Mac.

**Legend.** Everything is **measured** in this repository unless it is marked *(inferred)*. Raw evidence is regenerated
into `build/spike-results/*.md` by the tests, and into `build/jmh-*.json` by the benchmarks. The tables below are copies.

## How to run

```bash
docker compose up -d                       # PG latest on 15432, PG 15 on 15433, Toxiproxy API 18474, proxies 16432/16433
./gradlew :weasel:test :marten:test :spikes:test                            # steps 1-4, the step-6 experiment, and spike 2's Q1 (125 tests)
./gradlew :weasel:test :marten:test :spikes:test -Dspike.pg=15               # the same against PostgreSQL 15
./gradlew :spikes:jmh                              # every benchmark, -prof gc (~8 min); -Pjmh.includes=Retry to filter
```

The error-matrix tests restart the PostgreSQL container and disconnect the Toxiproxy container from its network. Run
them while nothing else is using these containers. They do not touch Marten's container on 5432.

## Verdict: **go, with reshape**

pgJDBC can do Marten's commit the way Npgsql does. One composite `PreparedStatement` sends a heterogeneous,
parameterised unit of work with **one Sync**, and results are dispatched per statement, in order, with each
statement's **own** row count. The library adds **no allocations of its own** over a hand-written raw-JDBC floor:
3,061 vs 3,061 B/op for writes and 2,450 vs 2,450 B/op for reads, with every byte above the floor attributed (Q5). The retry machinery is 0 B/op and as fast as no retry. Marten's classifier ports intact,
and, by default since 2026-12-21, the JVM retries four failure shapes that Marten on .NET has to refuse, each proved
by fault injection ("Better than Marten on .NET" below). There are three reshapes,
and none of them is a blocker:

1. **Page at ≤ 255 statements, not 500.** pgJDBC's hard-coded deadlock guard adds a full round trip at statement 256.
2. **Statement attribution needs either the key value in the error, or pgJDBC's internal `QueryExecutor`.** The public
   API drops the index of the failing sub-statement.
3. **Canonicalise composites (array/`unnest` statements per document type).** With Marten's session ordering, a
   realistic workload produces hundreds of shapes, and then only 19% of statements reach server-side prepare and 14%
   get binary results.

---

## Q1: does a Marten-shaped commit go in one round trip? **Yes (pass), up to 255 statements**

The commit shape has 4 statements and 13 parameters: upserts to two tables, a quick append with `uuid[]`, `text[]`,
`jsonb[]` (sent as `text[]` with `::jsonb[]`) and `bigint[]` parameters, and a version-check select.

```sql
insert into mt_doc_target (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do update set ...;
insert into mt_doc_user (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do update set ...;
select mt_quick_append_events(?,?,?,?::jsonb[],?,?);
select version from mt_streams where id = ?
```

- TRACE wire count for `execute()`: **Sync=1**, with Parse=4, Bind=4 and Execute=4. `commit()` adds one more Sync.
  That is two round trips per unit of work, the same as Marten on Npgsql: the batch and then `CommitAsync`.
  `BEGIN` piggybacks on the composite.
- Under injected latency (Toxiproxy, downstream; mean of 5 runs on a warm connection):

| latency | composite execute (4 statements) | 4 separate executes | commit | Sync per composite |
|---|---|---|---|---|
| 0 ms | 0.5 ms | 1.2 ms | 0.4 ms | 1 |
| 1 ms | 1.9 ms | 6.5 ms | 1.7 ms | 1 |
| 20 ms | **22.8 ms** | 88.7 ms | 24.7 ms | 1 |

- **pgJDBC's deadlock guard breaks "one round trip" at 256 statements.** `QueryExecutorImpl.MAX_BUFFERED_RECV_BYTES =
  64000` is a hard-coded constant, and every undescribed statement is estimated at 250 bytes. At 20 ms latency:

| statements in the composite | Syncs | execute at 20 ms |
|---|---|---|
| 100 | 1 | 47 ms (first run, includes parse) |
| 255 | 1 | 33 ms |
| 256 | **2** | 59 ms |
| 300 | 2 | 58 ms |
| 500 (Marten's `UpdateBatchSize`) | 2 | 58 ms |
| 1000 | 2 | 62 ms |

  **Reshape:** page at 255 statements, which means a 500-operation Marten page costs two round trips. Alternatively,
  get the constant made configurable upstream.
- **The parameter cap applies to the whole composite.** A composite of 300 statements × 250 parameters fails in
  `prepareStatement` with `22023 PreparedStatement can have at most 65,535 parameters… Given query has 75,000`,
  although no single statement comes close. The page builder pages on the composite total (60,000), on 500
  operations and on a request-byte cap (4 MiB), and the test proves the split (240 + 60 operations).
- **Batched reads:** three handlers (four statements) go in one composite and one `execute()`. The counter showed 2
  Syncs for the read. One is the composite. The other is *(inferred)* Hikari's `isValid` probe on checking out an
  idle connection.

## Q2: can a mid-composite failure be attributed to its statement? **Not from the public API alone. Yes with reshape (pass)**

pgJDBC throws out of `execute()` before any result is assigned. It neither says which sub-statement failed nor
exposes the results before it. Measured for a unique violation, a check violation and a function `RAISE`, each in the
first, middle and last position. Every unit of work had a sibling on the same table or function, which is normal
Marten shape (N upserts of one document type):

| failing statement | failure | SQLSTATE | table | constraint | routine / where | public API: table/constraint/routine | + key value in DETAIL/message | internal API (counting `ResultHandler`) |
|---|---|---|---|---|---|---|---|---|
| first (0) | unique violation | 23505 | mt_doc_user | mt_doc_user_pkey | `_bt_check_unique` / – | ambiguous ✗ | 0 ✓ | 0 ✓ |
| middle (1) | unique violation | 23505 | mt_doc_user | mt_doc_user_pkey | `_bt_check_unique` / – | ambiguous ✗ | 1 ✓ | 1 ✓ |
| last (3) | unique violation | 23505 | mt_doc_user | mt_doc_user_pkey | `_bt_check_unique` / – | ambiguous ✗ | 3 ✓ | 3 ✓ |
| first (0) | check violation | 23514 | mt_doc_user | mt_doc_user_age_check | `ExecConstraints` / – | ambiguous ✗ | 0 ✓ | 0 ✓ |
| middle (1) | check violation | 23514 | mt_doc_user | mt_doc_user_age_check | `ExecConstraints` / – | ambiguous ✗ | 1 ✓ | 1 ✓ |
| last (3) | check violation | 23514 | mt_doc_user | mt_doc_user_age_check | `ExecConstraints` / – | ambiguous ✗ | 3 ✓ | 3 ✓ |
| first (0) | `RAISE … MT003` | MT003 | mt_streams | – | `exec_stmt_raise` / PL/pgSQL function mt_quick_append_events(…) line 11 at RAISE | ambiguous ✗ | 0 ✓ | 0 ✓ |
| middle (1) | `RAISE … MT003` | MT003 | mt_streams | – | same | ambiguous ✗ | 1 ✓ | 1 ✓ |
| last (3) | `RAISE … MT003` | MT003 | mt_streams | – | same | ambiguous ✗ | 3 ✓ | 3 ✓ |

`ServerErrorMessage.position` is 0 for all of them, because these are execution errors, not parse errors.

- **Table and constraint name: 0/9** whenever a sibling shares the table.
- **Adding the key value: 9/9.** PostgreSQL echoes the key in DETAIL (`Key (id)=(…) already exists`, or `Failing row
  contains (…)`), and Marten's MT003 message carries the stream id. This is what the executor ships:
  `StorageOperation.identifies(sem)` narrows an ambiguous table match. It does not cover errors that carry no row:
  40P01, 55P03 and 57014 name processes or relations, not keys. Those errors are retried or surfaced as-is and are
  never translated per operation, so the gap is cosmetic (the `CommandException` has no `statementIndex`). When no
  single operation is identified, nothing is offered to any operation, which is Marten's #5914 rule (tested).
- **Exact for every failure: 9/9** through pgJDBC's public-but-internal `org.postgresql.core.QueryExecutor.execute(Query,
  ParameterList, ResultHandler, …)` with our own handler (`InternalApiAttribution.kt`). The server sends
  CommandComplete for every statement before the ErrorResponse, so the number of completions is the failing
  statement's index. pgJDBC's own `StatementResultHandler` has the same count and throws it away. This is the cleanest
  pgJDBC contribution in the spike (see below).

## Q3: the error matrix (pgJDBC 42.7.15 + HikariCP 7.1.0, PostgreSQL 18)

The last data column gives the write classification under parity, then under the default (beyond-Marten) rules,
and then whether a read is retried. With the default rules every row at `Phase.Acquire` is NotStarted, including
"pool cannot connect".

| failure | exception chain | SQLSTATE | SEM | connection afterwards | fresh conn. works | write parity / beyond · read | notes |
|---|---|---|---|---|---|---|---|
| socket timeout, server responsive (`pg_sleep` > `socketTimeout`=1s) | PSQLException(08006) → SocketTimeoutException | 08006 | no | closed; isValid=false; next stmt 08003 | yes | Unknown / DiedUncommitted · no | thrown at 1004 ms; **the backend is still running the statement afterwards** |
| socket timeout, server frozen (Toxiproxy `timeout`) | PSQLException(08006) → SocketTimeoutException | 08006 | no | closed; next stmt 08003 | yes | Unknown / DiedUncommitted · no | |
| pool exhaustion (Hikari max=1, `connectionTimeout`=500ms) | SQLTransientConnectionException | **null** | no | held conn unaffected | yes | Unknown / **NotStarted** · no | thrown by `getConnection()` at 512 ms, before anything is sent |
| pool cannot connect (proxy disabled) | SQLTransientConnectionException(**08001**) → PSQLException(08001) → SocketException | 08001 | no | – | yes | Unknown / **NotStarted** · no | **the trap**: Hikari copies the last connect failure's SQLSTATE onto its own timeout |
| backend killed while idle in transaction (`pg_terminate_backend`) | PSQLException(57P01, SEM) + nextException PSQLException(08006) | 57P01 | yes | closed | yes | Unknown / DiedUncommitted · retry | |
| backend killed mid-statement | PSQLException(57P01, SEM) + next 08006 | 57P01 | yes | closed | yes | Unknown / DiedUncommitted · retry | |
| server restarted (`docker restart`) | PSQLException(57P01, SEM) + next 08006 | 57P01 | yes | closed | yes | Unknown / DiedUncommitted · retry | indistinguishable from a kill |
| server `statement_timeout` (300 ms) | PSQLException(57014, SEM) | 57014 | yes | **open**, transaction FAILED (next stmt 25P02) | yes | Deterministic / Deterministic · no | |
| client `setQueryTimeout(1)` | PSQLException(57014, SEM) | 57014 | yes | open, FAILED | yes | Deterministic / Deterministic · no | same SQLSTATE as above; the message alone differs ("user request" vs "statement timeout") |
| deadlock | PSQLException(40P01, SEM) | 40P01 | yes | open, FAILED | yes | RolledBack / RolledBack · retry | |
| lock timeout (`lock_timeout`=200ms) | PSQLException(55P03, SEM) | 55P03 | yes | open, FAILED | yes | RolledBack / RolledBack · retry | |
| serialization failure (Serializable) | PSQLException(40001, SEM) | 40001 | yes | open, FAILED | yes | StaleSnapshot / StaleSnapshot · retry | never replayed as a write |
| connection cut mid-batch (`limit_data` 50 KB of ~200 KB) | (our CommandException →) PSQLException(08006) → EOFException | 08006 | no | closed | yes | Unknown / DiedUncommitted · retry | **0 rows committed** |
| cut during `commit()`, COMMIT lost (`reset_peer` upstream) | PSQLException(08006) → EOFException | 08006 | no | closed | yes | Unknown / Unknown · retry | 0 rows committed, but unknowable to the client |
| cut during `commit()`, **response** lost (`timeout` downstream) | PSQLException(08006) → SocketTimeoutException | 08006 | no | closed | yes | Unknown / Unknown · no | **3 rows committed although the client saw a failure** |
| statement after a failure in the transaction | PSQLException(25P02, SEM) → cause PSQLException(23505, SEM) | 25P02 | yes | open, FAILED | yes | Deterministic / Deterministic · retry | `e.cause` **is** the first error (same object) |
| failure after the deadlock guard's intermediate Sync, autocommit **off** (300 statements) | PSQLException(42P01, SEM) | 42P01 | yes | open | yes | Deterministic | 4 Syncs; **0 rows left after rollback** |
| same, autocommit **on** | PSQLException(42P01, SEM) | 42P01 | yes | open | yes | Deterministic | **255 rows committed by the guard's Sync**. Always run composites with autocommit off |

Facts the classifier relies on, all measured:

- A connection that broke is **known** to be broken (`isClosed()` is true, and the next statement gets 08003). pgJDBC
  never reopens it onto another backend, so Marten's #5577 hazard (Npgsql's `FullState.Broken`, a stale transaction
  accepted on a new backend) does not exist on JDBC.
- A pool refusal is a `SQLTransientConnectionException`, not a `PSQLException`, and it comes from `getConnection()`.
  Its SQLSTATE is null while the database is healthy and 08001 while the database is down. Classify by type and call
  site.
- A killed or restarted backend arrives as a **server** error (57P01, with a `ServerErrorMessage`) and has the 08006
  in `nextException`, not in `cause`. A walker that follows only `cause` misses the wire failure.

## Q4: classifiers and the retry loop. **Pass: every safety guarantee kept, plus retries Marten cannot make**

- `ClassificationTests` (64 tests): Marten's `write_retry_classification` and `read_retry_classification` tables,
  ported to the measured JVM graph shapes. The allowlist is unchanged (40P01, 40000, 53000, 53100, 53200, 53300,
  53400, 55000, 55006, 55P03, 57P03, 58000, 58030). The tests cover:
  - 40001 is never retried, and it poisons an aggregate;
  - every unknown outcome is refused: 08xxx, 57P01, 57P02, 57P05, client timeouts and IO;
  - 22023, 23505, 42P01, 57014 and 25P02 are deterministic;
  - the wrapper walk goes through our `CommandException`, through `cause`, through `nextException`, through
    `BatchUpdateException` and through aggregate members;
  - an empty aggregate is not retried;
  - reads make up to 4 attempts at 50, 100 and 200 ms, but only one when a timeout (SocketTimeout, 57014,
    `TimeoutException`, Hikari refusal) is anywhere in the graph.
- `RetryTests` (16 tests): fault injection on real failures.
  - A 55P03 is replayed on a fresh pool checkout and a new transaction, with the same built batch, a new failure list
    (#5585) and the rentals still alive. All 4 events are written, and the rentals are released exactly once after the
    unit of work (#5262/#5731).
  - The negative case: releasing the rentals between attempts silently writes **0** events.
  - A batch timeout leaves nothing behind (#5262). It runs once under parity, and gets one replay under the default.
  - At RepeatableRead and above a write gets one attempt (#5528).
  - `beforeCommit` runs on every attempt and `afterCommit` runs once, after the durable COMMIT (#5603).
  - The inline loop is `RetryPolicy.runWrite` / `runRead`. The public inline bodies are only the loop. Every decision
    is in a `@PublishedApi internal` helper. The Java-facing `Retries.executeWrite(policy, ctx, state, fn)` takes a
    non-capturing `Attempt<S, R>` with a primitive `int` attempt, so nothing is boxed.

### Better than Marten on .NET (the default since 2026-12-21)

**Decision, 2026-12-21 (Jeremy):** go beyond Marten's .NET retry rules wherever the JVM can prove that an attempt
left nothing behind ("that's a hard 'yes', and worth bragging about later"). `WriteRetryRules.Default` is
`BeyondMarten`, and `RetryPolicy()` uses it. These rules apply only to transactions the library owns:

- A caller-owned transaction is never retried (below).
- Under a Spring-managed transaction the library knows neither the call site nor the phase, so those sessions must be
  configured with `WriteRetryRules.MartenParity` *(inferred, jvm_options §3; no Spring in this spike)*.
- `MartenParity` stays available for anyone who wants Marten's exact behaviour.

Each row is backed by a fault-injection test in `RetryTests` and shows parity and the default side by side. Every
Marten guarantee still holds: 40001 is never retried, an unknown outcome poisons the batch, and 25P02 and wrappers are
walked to the real cause. None of these new retries applies once `commit()` has been called.

| improvement | Marten on .NET | JVM default | evidence (measured) |
|---|---|---|---|
| **Pool exhaustion** (`NotStarted`) | refused: Npgsql reports it exactly like a mid-flight read timeout | retried: Hikari throws `SQLTransientConnectionException` from `getConnection()`, before anything is sent | max=1, `connectionTimeout`=300ms, connection held 450 ms. Parity fails after ~305 ms with 0 rows. Default commits on attempt 2 after ~460 ms, **exactly 1 row** |
| **Pool cannot connect** (database unreachable; `NotStarted`) | refused (the same `NpgsqlException` shape) | retried: every failure at `Phase.Acquire` came from `getConnection()`, whatever its chain says. Hikari's timeout carries 08001 and chains the connect failure. A deterministic answer to the connect itself (28P01, 3D000) stays Deterministic | proxy disabled for attempt 1, `connectionTimeout`=400ms. Parity fails with 0 rows. Default commits on attempt 2, **1 row** |
| **Connection cut mid-batch** (`DiedUncommitted`) | refused ("any unknown outcome poisons the batch") | retried when the library owns the transaction, autocommit is off, the phase is Begin/Execute and the text has no COMMIT/END/PREPARE/ROLLBACK | `limit_data` 30 KB of a ~125 KB composite. Parity fails, 0/60 rows. Default commits on attempt 2, **60/60, none twice** |
| **Backend killed or server restarted before commit** (57P01, with 08006 in `nextException`; `DiedUncommitted`) | refused (not on the allowlist) | retried, with the whole attempt budget | backend terminated on attempts 1 and 2. Default commits on attempt 3, **1 row** |
| **Socket timeout before commit** (`DiedUncommitted`) | refused (Unknown) | **one** replay, never more (`maxTimeoutReplays = 1`): each replay holds the caller for another `socketTimeout`, Marten's #5566 reason, and against a responsive server the original statement is still running (Q3) | slow batch (`pg_sleep` 2 s, `socketTimeout` 1 s). Parity fails after 1.0 s. Default fails after 2.0 s, 2 attempts, 0 rows. Partitioned server with a bound: commits on attempt 2 (table below) |
| failure **during** `commit()` | refused | **refused** | a lost COMMIT response leaves the rows committed (Q3), so a replay would write twice |
| **Caller-owned transaction** with a retryable error | *(inferred)* 4 attempts, each ending in "transaction unusable" (baseline §4.7) | 1 attempt; the next use reports the first cause | below |

**Required with the default: bound the zombie server-side.** A partition after the composite has run leaves the old
backend idle in transaction, holding its row locks, until the server ends the session. The replay can only fail on
those locks. This was measured with a true partition: `docker network disconnect` of the proxy container. A Toxiproxy
toxic cannot model a partition, because it closes the upstream when the client goes away, which ends the zombie at
once. The replay takes the direct route with `lock_timeout`=300ms, and the client's `socketTimeout` is 3 s.

| server-side bound on the partitioned session | zombie seen idle in transaction | replay outcome | attempts | time to commit | rows (expect 1) |
|---|---|---|---|---|---|
| none | yes | failed 55P03 | 4 | 6.8 s | 0 |
| `idle_in_transaction_session_timeout=1500ms` | yes | **committed** | 2 | 4.6 s | **1** |
| `tcp_keepalives_idle=1 interval=1 count=2` | yes | failed 55P03 | 4 | 6.8 s | 0 |
| `tcp_user_timeout=1500ms` | yes | **committed** | 2 | 4.6 s | **1** |

Keepalives **do not help**. The backend has unacknowledged data (its results) in its send buffer, so the kernel uses
retransmission timing and never sends keepalive probes. `tcp_user_timeout` governs that case. Nothing was ever
written twice, and without a bound the replay fails safe.

**Documented requirements for the default rules** (also in the `WriteRetryRules` KDoc):

1. `idle_in_transaction_session_timeout` or `tcp_user_timeout` on the application's role, so a zombie releases its
   locks.
2. `lock_timeout` on the application's connections, so a replay that meets a zombie's lock fails and backs off instead
   of waiting.
3. A short Hikari `connectionTimeout`, because every NotStarted attempt waits it out again (#5566's concern, applied
   to acquisition).
4. *(inferred, not measured)* `client_connection_check_interval` (PostgreSQL 14+) to end an *active* zombie, which is
   what a socket timeout against a responsive server leaves behind (Q3 row 1).

### The caller-owned transaction case (baseline §4.7's suspected Marten bug)

A caller-owned transaction hit by a retryable error (55P03 measured here, which takes the same path as 40P01) gets
**exactly one attempt**. The library never rolls it back: the caller's next `select 1` gets 25P02. The next unit of
work on it raises `SessionTransactionUnusableException`, whose `cause` is the *first* failure (#5578/#5583). If a
port ignored the lifetime and retried anyway, it would still stop at attempt 2 on the JVM: pgJDBC chains 25P02 → 55P03
and 25P02 is not allowlisted, so the result is Deterministic. Marten on .NET wraps the first cause directly in
`SessionTransactionUnusableException`, which its walker classifies as RolledBack again. *(inferred)* That gives the 4
wasted attempts the baseline suspected.

## Q5: allocations. **Retry 0 B/op (pass). The library adds ≈0 B/op over the raw-JDBC floor (pass)**

All numbers are JMH `gc.alloc.rate.norm` on JDK 25 with G1. The success path is shown.

**Retry overhead, no-op body**

| | default JIT: ns/op | default JIT: B/op | `-XX:-DoEscapeAnalysis`: ns/op | `-XX:-DoEscapeAnalysis`: B/op |
|---|---|---|---|---|
| no retry | 0.31 | 0 | 0.31 | 0 |
| inline write loop (`runWrite`) | 0.39 | **0** | 0.39 | **0** |
| inline read loop (`runRead`) | 0.31 | **0** | 0.30 | **0** |
| Java-facing, non-capturing `Retries.executeWrite` | 0.47 | **0** | 0.70 | **0** |
| Resilience4j 2.4.0, capturing lambda | 4.48 | 0 | 23.9 | **120** |
| Resilience4j, decorated once | 4.40 | 0 | 15.5 | **80** |
| Spring Framework 7.1.1 `RetryTemplate` | 16.5 | **16** | 31.7 | **128** |

In this monomorphic microbenchmark C2's escape analysis removes all of Resilience4j's per-call objects. Turn escape
analysis off and you get what the research counted from source: 80–128 B, which is about 5 objects. The inline loop
allocates nothing either way because it has nothing to allocate. That is the reason not to rely on EA
(jvm_options §4).

**Builder only, no database** (a reused builder or unit of work; the operations are the caller's objects)

| operations | compose, shape-cached: ns/op | B/op | compose, uncached: ns/op | B/op | whole `UnitOfWork` build (add, page, compose cached, reset): ns/op | B/op |
|---|---|---|---|---|---|---|
| 1 | 16.7 | **0** | 138 | 224 | 30.3 | **0** |
| 10 | 147 | **0** | 1,434 | 1,912 | 232 | **0** |
| 100 | 1,433 | **0** | 13,855 | 18,472 | 1,905 | **0** |

The cached path allocates nothing at any size. The uncached path is one `StringBuilder.toString()` per unit of
work, plus the per-shape COMMIT scan. The first version of the shape cache hashed every character through
`CharSequence.charAt`, which took 18 µs at 100 operations. The builder now keeps an incremental hash fed by the
cached `String.hashCode()` of each template, and the cache verifies hits with `String.contentEquals(StringBuilder)`,
which is a vectorised array compare.

**End to end** (local PostgreSQL, the Q1 shape, each iteration rolled back so inputs replay identically)

2 forks × 5 iterations, on a quieter run (load ≈5). Each library variant is compared with the raw-JDBC floor that
uses the **same** connection source, so every byte above the floor is attributed.

**Writes** (the Q1 commit shape)

| variant | round trips | µs/op | B/op | above its floor | whose bytes |
|---|---|---|---|---|---|
| `rawJdbcComposite`: **floor**, raw connection | 2 (composite + rollback) | 273 ± 11 | **3,061 ± 12** | — | pgJDBC |
| `libraryOnConnection`: build + execute + dispatch + reset | 2 | 262 ± 12 | **3,061 ± 12** | **0** | — |
| `rawJdbcThroughHikari`: **floor**, through the pool | 2 | 265 ± 16 | **3,196 ± 11** | — | pgJDBC + HikariCP (+135) |
| `libraryThroughHikari`: full `execute` (pool, retry loop, phases) | 2 | 268 ± 3 | **3,197 ± 12** | **0** | — |
| `rawJdbcNaiveArrays` (`createArrayOf`, `getArray()`) | 2 | 270 ± 2 | 5,741 ± 12 | +2,680 vs floor | what pooled binary arrays save |
| `separateExecutes` (4 statements, 4 executes) | 5 | 633 ± 112 | 4,539 ± 29 | +1,478 | pgJDBC (per-execute objects) |
| `executeBatchLiterals` (`addBatch(String)` + a separate select) | 3 | 450 ± 96 | 14,112 ± 21 | +11,051 | SQL string building |

**Reads** (three queries in one composite)

| variant | µs/op | B/op | above its floor | whose bytes |
|---|---|---|---|---|
| `readRawJdbc`: **floor**, raw connection | 108 ± 10 | **2,450 ± 5** | — | pgJDBC |
| `readLibraryOnConnection` (`enlist`, handlers keep their results) | 107 ± 2 | **2,450 ± 5** | **0** | — |
| `readLibraryFutures` (`add`, one `CompletableFuture` per item) | 109 ± 4 | 2,522 ± 5 | **+72** | ours, justified: 3 × 24 B `CompletableFuture`, the caller's handle. `enlist` is the zero-allocation form |
| `readRawJdbcThroughHikari`: **floor**, through the pool | 110 ± 3 | **2,610 ± 5** | — | pgJDBC + HikariCP (+160) |
| `readLibraryThroughHikari`: full read path with the retry loop | 104 ± 10 | **2,610 ± 5** | **0** | — |

**Every byte above the raw-JDBC floor is accounted for.** The library's own code adds 0 B on writes and reads,
through the pool or not. HikariCP adds 135–160 B per checkout. The only allocation of ours is the optional
`CompletableFuture` per batched-read item (24 B each), and it disappears with `enlist`.

Two allocations of ours were found and removed along the way:

- `UnitOfWork.pages` returned a `subList` view (32 B per execute). Replaced by `pageCount` and `page(i)`.
- `BatchedQuery` allocated a builder, a `Pair` and an `IndexedValue` iterator per execute. It is now reusable through
  `reset()`.

- **Floor vs library: identical.** Every byte is pgJDBC's or HikariCP's. The
  async-profiler `event=alloc` flame graphs (`profiles/`, attributed by `tools/alloc_attribution.py`) put
  **99.3% / 96.4%** of the sampled bytes in pgJDBC, 0.7% / 3.6% in HikariCP, and **0% in the spike library**. The top
  driver sites are:
  - `setPGobject` / `setUuid` → `byte[]`: the encoded parameter. One per parameter, even for an 8-byte long.
  - `SimpleParameterList.<init>` → `Object[]`, `byte[][]`, `int[]`: one set per sub-statement, per execute.
  - `createResultSet` → `PgResultSet`, `ResultWrapper`, `ExecuteRequest`, `Tuple`/`byte[][]`.
  - `Encoding.decode` → a `String` for every CommandComplete tag ("INSERT 0 1").
  - `ResourceLock.<init>`: a new `ReentrantLock` for every `PgStatement`.
- **HikariCP adds ~135 B/op**, the same with or without the library: its `ProxyConnection` and
  `ProxyPreparedStatement` wrappers *(inferred from the profile's HikariCP frames)*.
- **Pooled binary arrays save ~2.7 KB/op** compared with plain JDBC arrays (`createArrayOf` plus `getArray()` boxing):
  5,741 vs 3,061 B. `PooledArray` is a `PGBinaryObject`, so the driver allocates the one `byte[]` it would allocate
  for its own `long[]` encoding and nothing else. It also binds exactly `count` elements of a larger rental, with
  unassigned slots sent as NULL (#5569, tested).
- `getBytes()` hands back the row buffer itself, so the `bigint[]` result of the quick append is decoded with no boxing.

### Kept current: sessions and the store's own append (#33, 2026-12-23)

Measured again after #33 moved the operations onto the store's schema objects and the command pipeline onto
sessions. `EndToEndBenchmark`, 2 forks × 5 iterations, `gc.alloc.rate.norm`, PostgreSQL latest. The tables above are
the spike's and are not re-measured; the write shape differs from theirs in one way: the append is now Marten 10's
`mt_quick_append_events`, which takes the tenant id as one more bound parameter.

| variant | µs/op | B/op | above its floor | whose bytes |
|---|---|---|---|---|
| `rawJdbcComposite`: **floor**, raw connection | 417 ± 7 | **3,095 ± 19** | — | pgJDBC. +34 on the spike's floor: the tenant parameter |
| `libraryOnConnection` | 432 ± 6 | **3,096 ± 19** | **0** | — |
| `rawJdbcThroughHikari`: **floor**, through the pool | 414 ± 4 | **3,231 ± 18** | — | pgJDBC + HikariCP (+136) |
| `libraryThroughHikari` | 419 ± 7 | **3,231 ± 19** | **0** | — |
| `readRawJdbc` / `readLibraryOnConnection` | 180 ± 2 / 180 ± 1 | 2,451 ± 8 / 2,451 ± 8 | **0** | — |
| `readRawJdbcThroughHikari` / `readLibraryThroughHikari` | 181 ± 2 / 181 ± 1 | 2,611 ± 8 / 2,611 ± 8 | **0** | — |
| `readLibraryFutures` | 183 ± 5 | 2,523 ± 8 | +72 | ours, as before: 3 × 24 B `CompletableFuture` |

**The write variants are no longer in the benchmark (#43).** `rawJdbcComposite`, `rawJdbcThroughHikari`,
`rawJdbcNaiveArrays`, `libraryOnConnection`, `libraryThroughHikari`, `separateExecutes` and `executeBatchLiterals`
measured the Q1 commit shape on the spike's append operation, and the hand-written floors bound that operation's
rented arrays by position. The operation went with the spike, and the variants with it, not measured again. What
they produced is the two tables of writes in this section: the spike's (the floor at 3,061 B/op, the library 0 B
above it on a connection and through the pool, 4,539 B/op for separate executes, 14,112 B/op for literal batches)
and the one above on the store's own function (the floor at 3,095 B/op, the library 0 B above it both ways).
`EndToEndBenchmark` keeps the reads, the command pipeline and the session, on the store of the pipeline's tests.

**One allocation of ours was found and removed.** The first run after the move showed the library **88 B/op above
the floor** on writes (3,183 vs 3,095; 3,319 vs 3,231 through the pool). `DbObjectName.sql` built the quoted
`schema.name` text on every read, and the operations append a schema-qualified name per command since #33: two names
in this unit of work, a `byte[]` each (40 B and 48 B; the `String` headers are scalar-replaced). The text is now
built once per name, and the library is back on the floor.

**One command through the pipeline** (`pipelineThroughHikari`: load, decide, append and snapshot, three round trips):

| | µs/op | B/op |
|---|---|---|
| before #33's move (commit `615546a`): the pipeline on a `DataSource`, the spike's schema and function | 608 ± 58 | **8,428 ± 27** |
| after: every attempt on a session, the store's own schema and function | 592 ± 31 | **9,340 ± 26** |
| after, with the store's 5 s command timeout on both round trips (`pipelineWithTimeoutThroughHikari`) | 608 ± 43 | **9,460 ± 30** |
| a session opened and closed, untouched (`sessionOpenClose`) | 0.024 | **296** |

A session per command costs **+912 B per command**, and no measurable time. Of that:

- **296 B** is the session itself (measured: the session, its core, its lifetime, its identity map and its listener
  list);
- **34 B** is the tenant parameter of Marten's function (measured on the floor);
- **about 580 B** is the rest *(inferred, not profiled: async-profiler is not installed on the machine that ran
  this)*: the session's batched query for the load (the query object, its two lists, the capturing handler and the
  two-statement load handler, where the old pipeline wrote into one builder), and the longer text of Marten's
  function in the builder each command allocates.
- **The command timeout costs 121 B per command**, about 60 B per round trip: pgJDBC's cancel task for each execute.
  Its time is inside the noise.

## Q6: how much does composite-as-cache-key hurt? **Badly under session order. Canonicalisation fixes it (pass, reshape)**

The workload is 1,500 units of work with a seeded random mix. The pgJDBC defaults are `prepareThreshold=5` and
`preparedStatementCacheQueries=256`. Syncs per unit of work include the rollback.

**Workload 1, operations grouped by type** (0–5 upserts per document type, 0–2 appends, a version check)

| variant | distinct texts | Parse / statement | bound to a server-prepared statement | version check in binary | ms/UoW local | ms/UoW at 1 ms |
|---|---|---|---|---|---|---|
| A. composite per UoW, fresh String | 86 | 0.33 | 78% | 78% | 0.33 | 3.10 |
| B. composite per UoW, shape-cached String | 86 | 0.33 | 78% | 78% | 0.30 | 3.10 |
| C. canonical composite (`unnest` per document type) | **3** | 0.01 | **99%** | **99%** | 0.29 | 3.08 |
| D. split, one execute per statement (4.81 Syncs/UoW) | 4 | 0.00 | 100% | 100% | 0.57 | 7.23 |

**Workload 2, session order**: 1–10 upserts across two document types in random order (Marten keeps session order),
0–2 appends, a version check.

| variant | distinct texts | Parse / statement | bound to a server-prepared statement | version check in binary | ms/UoW local | ms/UoW at 1 ms |
|---|---|---|---|---|---|---|
| A. composite per UoW, fresh String | **807** | 0.93 | **19%** | **14%** | 0.41 | 3.25 |
| B. composite per UoW, shape-cached String | 807 | 0.93 | 19% | 14% | 0.40 | 3.27 |
| C. canonical composite (`unnest` per document type) | **3** | 0.01 | **99%** | **99%** | 0.34 | 3.32 |
| D. split, one execute per statement (8.46 Syncs/UoW) | 4 | 0.00 | 100% | 100% | 0.97 | 13.09 |

- Once the shape count passes the 256-entry LRU, the cache churns. The parse rate is then almost one parse per
  statement, and results are mostly text.
- **B and A behave the same on the driver.** pgJDBC keys its cache by String *equality*, so a fresh String with the
  same content also hits. The shape cache's value is on our side: no `toString()` allocation, and no per-unit-of-work
  COMMIT scan.
- **C is the reshape.** Bind each document type's upserts as arrays in **one** `insert … select … from unnest(?, ?,
  ?)` statement (`BulkUpsert` in the experiment), so the text does not depend on how many documents there are.
  Writing the operations as columns also makes ordering a non-issue within a type. The shape count is then the number
  of distinct (document-type set, stream count) combinations, and it is bounded by the model rather than the workload.
- D, splitting into stable single statements, gets everything prepared, but it costs 2.4–4.2× the round trips. Reject.
- **The real-world cost at 1 ms latency is small here.** These statements are cheap to plan, so re-parsing costs ~0.1
  ms/UoW locally. The big wins of C would come from heavier statements and from binary results on large rows
  *(inferred)*.

---

## Reshape items for the port

1. **Page limits:** ≤ 255 statements per composite (pgJDBC's guard), ≤ 60,000 parameters in total, a request-byte cap,
   and autocommit always off (measured: with autocommit on, the guard's Sync commits a partial batch).
2. **Attribution:** have operations identify themselves by key value (`identifies(sem)`). Use the internal
   `QueryExecutor` path, or an upstream change, where exact statement attribution matters (the DCB and append error
   translation).
3. **Canonical composites:** array-bound statements per document type and operation kind (`unnest`), so the shape
   count stays bounded. Optionally add the shape-keyed `CompositeCache` to remove our own per-unit-of-work allocation.
4. **uuid[] needs `binaryTransferEnable=UUID_ARRAY`.** It is not in pgJDBC's default binary set. jsonb[] is sent as
   binary `text[]` with `::jsonb[]` in the SQL.
5. **Server settings for deployments:** `idle_in_transaction_session_timeout` or `tcp_user_timeout`. This applies to
   Marten on .NET too (below).

## pgJDBC contributions worth making (none filed; each needs your go-ahead)

1. **Report the failing sub-statement of a composite.** Add an index on `PSQLException`, or keep the partial results.
   This is a small change: the count already exists in `StatementResultHandler` (Q2: 9/9 with a counting handler).
2. **Make the deadlock guard configurable, or estimate better.** `MAX_BUFFERED_RECV_BYTES = 64000` is hard-coded, and
   the guard adds a round trip at statement 256 (Q1). It could be derived from `SO_RCVBUF` and the send-buffer size,
   or exposed as a property. Issue #194 is the long-standing context.
3. **Bind an array with an explicit length** (`setObject(i, array, length)`), plus `UUID_ARRAY` in the default binary
   OIDs. Today this needs a `PGBinaryObject` and a connection property.
4. **Fewer driver allocations per parameter** *(inferred)*. Encode primitives (`setLong`, `setUuid`) straight into the
   send buffer instead of a `byte[]` each. Reuse `ResourceLock` and the parameter lists across executes of a cached
   statement.
5. **Binary jsonb send from `byte[]`** *(not measured in this spike)*. The research idea (a `PGBinaryObject` with
   version byte 1, and `binaryTransferEnable=jsonb`) was not tested, and neither was its effect on reading jsonb
   results.
6. Pipeline mode (#2325) is **lower priority than expected**. The composite already gives one round trip for the
   commit, and pipelining would matter mainly for streaming or for independent executes.

## Possibly wrong in Marten itself (for the Marten session)

1. **Caller-owned transaction plus a retryable error retries into a dead transaction** (baseline §4.7). This was not
   reproduced in Marten. The JVM evidence is the shape of the fix: gate retries on owning the transaction, or keep the
   25P02 itself in the graph (the JVM does, so the walk says Deterministic).
2. **Zombie backends hold stream locks after a client-side timeout.** Marten never replays a wire failure, so it does
   not double-write. But the next `FetchForExclusiveWriting` or append on the same stream, from a fresh connection, can
   block or raise `StreamLockedException` until the server ends the old session. Measured here: TCP keepalives do not
   end it, `idle_in_transaction_session_timeout` and `tcp_user_timeout` do. Worth a docs note.
3. **Reads retry deterministic errors.** The read policy retries any driver failure: the measured #6034 test spent 4
   attempts and 350 ms of backoff on a `42P01`. SQLSTATE classes 22, 23 and 42 are never transient. Consider excluding
   them (a behaviour change, so low priority).
4. Carried forward from the plan, not reproducible from the JVM: `AutoClosingLifetime.ExecuteReaderAsync(NpgsqlBatch)`
   skips exception translation (`AutoClosingLifetime.cs:130-134`).

## Not done, and caveats

- **Optional BenchmarkDotNet apples-to-apples in Marten:** not run. It belongs to the Marten session.
- Statements not covered here: 16 (Java-facing zero-closure invocation is benchmarked, but no `suspend` wrapper) and
  18 (holds trivially on JDBC: a closed pgJDBC connection cannot be reopened). Also 25 and 26 (Include temp tables,
  FetchForWriting, follow-up commands after the cursor closes): the batched-read machinery here is minimal (handlers,
  in-order reads, a missing result set, #6034), and the rest is the next spike's query layer.
- Wall-clock times in the end-to-end table are local and noisy (Docker on macOS). The B/op figures are stable to ±35 B.
**PostgreSQL 15.19** (`./gradlew :weasel:test :marten:test :spikes:test -Dspike.pg=15`): 116/116 green before the default flip. After the flip,
`RetryTests`, `ClassificationTests` and `ExecutionTests` were re-run on PG15: 93/93 green. PostgreSQL 18.7: 121/121
green. The error-matrix shapes, SQLSTATEs,
classifications and zombie results are identical to PostgreSQL 18.7. The deadlock guard also fires at statement 256.
At 20 ms latency, a composite took 22.9 ms and four separate executes took 95.8 ms.

## Repository map

| path | what |
|---|---|
| `weasel/src/main/kotlin/net/jasperfx/weasel/CommandBuilder.kt` | builder, typed and unboxed parameters, marks, incremental shape hash, `CompositeCache` |
| `weasel/src/main/kotlin/net/jasperfx/weasel/PooledArrays.kt` | `PooledLongArray`, `PooledStringArray`, `PooledUuidArray` (`PGBinaryObject`, exact count), `ArrayRentals` |
| `marten/src/main/kotlin/net/jasperfx/marten/Operations.kt` | storage operations (upsert, optimistic update, quick append, version check), `bigint[]` decoding |
| `weasel/src/main/kotlin/net/jasperfx/weasel/Execution.kt` | `UnitOfWork` paging, `BatchExecutor` (phases, per-statement dispatch, owned vs caller-owned), translation, attribution |
| `weasel/src/main/kotlin/net/jasperfx/weasel/Classification.kt` | `WriteRetryClassifier`, `ReadRetryClassifier`, `Outcome`, `Phase`, `WriteRetryRules` |
| `weasel/src/main/kotlin/net/jasperfx/weasel/Retry.kt` | inline `runWrite` / `runRead`, `RetryPolicy`, Java-facing `Retries` |
| `weasel/src/main/kotlin/net/jasperfx/weasel/BatchedQuery.kt` | batched reads |
| `spikes/src/main/kotlin/net/jasperfx/spikes/InternalApiAttribution.kt` | the Q2 internal-API experiment |
| `marten/src/test/kotlin/net/jasperfx/marten/*` and `spikes/src/test/kotlin/net/jasperfx/spikes/*` | steps 1–4 tests and the step-6 experiment |
| `weasel/src/testFixtures/kotlin/net/jasperfx/weasel/testing/*` and `marten/src/testFixtures/kotlin/net/jasperfx/marten/testing/*` | shared fixtures: `Db`, `Toxi`, `WireCounter`, `Results`, `Fixtures`, `Matrix`, `Accounts` (also used by `critterstack-spring/`) |
| `spikes/src/jmh/kotlin/net/jasperfx/spikes/*` | builder, retry and end-to-end benchmarks |
| `tools/alloc_attribution.py`, `profiles/` | async-profiler attribution (flame graphs are gitignored) |
