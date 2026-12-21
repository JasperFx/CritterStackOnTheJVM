# JVM options: Marten-style batching and write-safe retries on PostgreSQL (Kotlin/JVM)

Research date: 2026-12-21. This is the JVM half of the spike. The .NET side is in `dotnet_baseline.md`
in this folder, and its section numbers are cited below as "baseline §n".

How to read these notes:

- **Evidence** means I read it in source or a primary document. Source line numbers are for the tag
  named.
- **Inference** means my reading of the code, not something I ran.
- **Unconfirmed** means I looked and could not settle it.
- I ran no JVM code for these notes. Every claim about wire behaviour comes from reading source, not
  from a packet capture.

Versions read:

| Library | Version | Date | Where it was read |
| --- | --- | --- | --- |
| pgJDBC | 42.7.15 (tag `REL42.7.15`) | GitHub release 2026-11-23 | Source fetched from `raw.githubusercontent.com/pgjdbc/pgjdbc/REL42.7.15/...` |
| HikariCP | 7.1.0 | Maven Central `lastUpdated` 2026-06-14 | `dev` branch |
| Spring Framework | `main` branch | — | |
| vertx-sql-client | 5.2.5 | 2026-12-17 | |
| r2dbc-postgresql | 1.1.4.RELEASE | 2026-12-18 | |
| Resilience4j | 2.4.0 | 2026-03-14 | |
| Failsafe | 3.3.2 | 2023-06-24 | |

Two notes on pgJDBC's release metadata:
- Maven `maven-metadata.xml` shows `latest`/`release` = `42.7.15`, with `lastUpdated` 2026-12-14. That date is when the
  42.5.7 and 42.2.30 backport releases went out.
- 42.7.15 carries a large batch of security fixes (GHSA-4743-5rfh-f7mp, GHSA-6rxc-3r4p-gpff, GHSA-cww3-qmc2-mjmr and others).
  Its `CHANGELOG.md` at the tag still lists them under `[Unreleased]`.

PG = `https://github.com/pgjdbc/pgjdbc/blob/REL42.7.15/pgjdbc/src/main/java/org/postgresql`. All
pgJDBC file paths below are relative to that.

---

## 0. Short answer

**Writes: pgJDBC can do the NpgsqlBatch shape today, through one `PreparedStatement` whose SQL holds
several `;`-separated statements.**
- The driver splits the string client-side into a `CompositeQuery`.
- It sends Parse/Bind/(Describe)/Execute for each sub-statement, then **one Sync** and one flush.
- It reads every result before `execute()` returns. You walk the results with
  `getResultSet()`/`getUpdateCount()`/`getMoreResults()`.
- Parameters are JDBC `?`, numbered 1..N across the whole string. Each sub-statement gets its own `$1..$k` on the wire.

**Where it is weaker than Npgsql:**
1. The composite SQL string is the cache key for the per-connection statement cache, the prepare
   threshold and binary result transfer. A unit of work whose statement mix varies therefore:
   - re-parses every time,
   - churns the cache,
   - always gets text-format results (inference).
2. The 65,535 bind-parameter cap is checked against the **whole composite**, not per statement.
3. When any statement fails you lose access to the earlier statements' results.
4. Only a heuristic stands between a large batch and a client/server TCP deadlock.

**Pipelining across separate `execute()` calls does not exist in any released pgJDBC.** Every
`execute` sends Sync and blocks for ReadyForQuery. Pipeline mode is open issue #2325, with two
unmerged PRs (#4010, draft #4066).

**The reactive drivers do not help.** None can share a transaction with Spring's JDBC
`PlatformTransactionManager`, so none can put Spring Modulith's event registry write in the same
transaction:
- Vert.x pipelines for real, but needs prepared-statement caching to avoid a describe round trip per new SQL.
- r2dbc-postgresql does not pipeline parameterised statements.
- jasync-sql is single-query-per-connection and in maintenance mode.
- pgjdbc-ng is abandoned.

**Error classification is easier on the JVM than in Npgsql in one important way:**
- HikariCP pool exhaustion is a `SQLTransientConnectionException` thrown by `getConnection()` before anything is sent.
- A read timeout is a `PSQLException` with SQLSTATE 08006 and a `java.net.SocketTimeoutException` cause, and pgJDBC kills that connection.
- The trap: Hikari copies the SQLSTATE of the last connection failure (often `08001`) onto its timeout exception. A predicate keyed only on `08*` conflates the two again.

**Retry:**
- No JVM library matches Polly v8's zero-allocation success path as shipped. Source-counted per call:
  - Resilience4j: about 5 objects.
  - Spring Framework 7 `RetryTemplate`: about 5.
  - Failsafe: about 13–15.
  - Nobody has published `-prof gc` numbers for any of them.
- A Kotlin `inline` retry loop, or a `static final` non-capturing function with state passed explicitly, gets to zero allocations from the retry machinery.
- **Don't rely on C2 escape analysis for this.**

---

## 1. pgJDBC (42.7.15)

### 1(a) One `PreparedStatement` containing several statements: yes, one Sync

**Parsing and splitting (evidence)**
- `Connection.prepareStatement(sql)` borrows a `CachedQuery` from the per-connection LRU statement cache.
  The key is the SQL `String` itself when the statement is parameterised and `standard_conforming_strings` is on
  (`core/QueryExecutorBase.java:366-383`).
- On a miss, `CachedQueryCreateAction` parses with `splitStatements = true` for parameterised statements
  (`core/CachedQueryCreateAction.java:57-68`).
- `Parser.parseJdbcSql` (`core/Parser.java:47`) walks the SQL. It skips quotes, comments and dollar quotes,
  and splits at top-level `;` (`:147-199`).
  - It does not split inside parentheses or after `BEGIN ATOMIC` (`:148-149`).
  - Each piece becomes a `NativeQuery`.
- More than one piece becomes a `CompositeQuery(SimpleQuery[] subqueries, int[] offsets)`
  (`core/v3/QueryExecutorImpl.java:372-383`). The offsets are the running count of bind positions.

**Placeholder numbering**
- Each `?` becomes `$<n>` (`Parser.java:127-145`).
- `bindPositions` is cleared at every `;` (`:186-191`), so **each sub-statement is renumbered from `$1`
  on the wire**.
- The JDBC indices stay global, 1..N across the whole string.
  `CompositeParameterList.findSubParam(index)` maps a global index to (sub-statement, local index) by
  scanning the offsets (`core/v3/CompositeParameterList.java:28-50, 86-100`).
- For example, `insert into a values (?, ?); select f(?, ?)` takes `setX(1..4)`. The wire carries
  `$1,$2` and `$1,$2`.

**Literal `$1` in the SQL text: not supported as a placeholder**
- The parser treats `$` only as a possible dollar-quote start (`Parser.java:112-114`). Dollar-quote tags cannot start with a digit (`isDollarQuoteStartChar`, `:1034`).
- So `$1` passes through as text, the parameter count is 0, and `setX(1, …)` fails.
- I found no pgJDBC property for native `$n` placeholders. An issue search for "native placeholders $1" in pgjdbc/pgjdbc returned nothing.
- **Consequence for a port:** Weasel's `$1..$n` command builder has to emit `?` and track global ordinals.
- Also: a literal `?` operator must be written `??` (`:129-131`). That covers jsonb's `?`, `?|` and `?&`.
- Inference: this is an escaping obligation, so the SQLi-hardening rules for Marten's LINQ carry over to `?`.

**Wire shape**
- `PgPreparedStatement.execute()` goes through `PgStatement.executeInternal` (`jdbc/PgStatement.java:464-551`) and then
  `QueryExecutorImpl.execute(Query, ParameterList, …)` (`QueryExecutorImpl.java:427-512`). That method:
  1. `sendQueryPreamble` (`:755-805`): if autocommit is off and the transaction is IDLE, it **piggybacks
     `BEGIN`** in the same write, so no extra round trip;
  2. `sendQuery` (`:1738-1783`) calls `sendOneQuery` for each sub-statement: Parse (skipped if this
     sub-statement is already server-prepared), optional Describe statement, Bind, Describe portal if
     the row description isn't cached, and Execute (`:2170-2268`);
  3. sends **one `sendSync()`** (`:464`), then `pgStream.flush()` (`:466`);
  4. `processResults` until ReadyForQuery (`:467`).
- So the whole composite costs **one round trip**, plus a forced mid-batch Sync if the deadlock
  heuristic fires (§1(g)).
- `COMMIT` is a separate round trip via `Connection.commit()`. That matches Marten on Npgsql
  (baseline §4.6).

**Walking results (evidence)**
- `StatementResultHandler` collects a linked list of `ResultWrapper`s, one per sub-statement.
- `getMoreResults()` just advances that in-memory list (`PgStatement.java:1268-1291`).
- `getUpdateCount()` returns -1 when the current result is a ResultSet or when the list is exhausted (`:565-575`).
- **All rows of all statements are already in memory when `execute()` returns.** There is no streaming across statements.
- A cursor (`fetchSize`) is not allowed for multi-statement SQL: the query docs require it be "not multiple statements strung together with semicolons" (https://jdbc.postgresql.org/documentation/query/).

```kotlin
// one round trip (plus COMMIT); conn.autoCommit = false (Spring-managed or explicit)
conn.prepareStatement(compositeSql).use { ps ->
    // bind 1..N in global order
    var isResultSet = ps.execute()
    var i = 0
    while (true) {
        if (isResultSet) {
            ps.resultSet.use { rs -> readers[i](rs) }           // e.g. select mt_quick_append_events(...)
        } else {
            val count = ps.updateCount
            if (count == -1) break                               // no more results
            checkAffected(i, count)                              // e.g. optimistic version assertion
        }
        i++
        isResultSet = ps.moreResults                             // getMoreResults()
    }
}
```

`executeQuery()` on a composite whose first statement is an insert fails with "No results were
returned by the query." (`PgPreparedStatement.java:138-146`). Use `execute()`.

### 1(b) `Statement.addBatch(String)` / `executeBatch()`

- Each entry is parsed separately, with `isParameterized=false` and no parameters
  (`PgStatement.java:799-839`).
- **Multi-statement SQL in one `addBatch(String)` is rejected** with 0A000: "Multi-statement SQL is not
  supported in Statement.addBatch(); call addBatch() once per statement instead."
  (`:822-836`, added by PR #4014 in 42.7.13).
- `executeBatch` → `internalExecuteBatch` (`:858-953`) → `QueryExecutorImpl.execute(Query[], ParameterList[], BatchResultHandler, …)`
  (`QueryExecutorImpl.java:671-753`). That sends every entry and **one Sync**, with the same deadlock guard.
  Under the default `preferQueryMode=extended` it uses the extended protocol with the unnamed statement.
- **Results are discarded.** Flags are `QUERY_NO_RESULTS` unless generated keys are requested
  (`PgStatement.java:872-887`), and `BatchResultHandler.handleResultRows` ignores rows
  (`jdbc/BatchResultHandler.java:61-81`). A `select` in a batch yields only a count.
- This is useless for Marten's reads, and for the quick-append call whose return value is needed.

### 1(c) `PreparedStatement.addBatch()` (one statement repeated) and `reWriteBatchedInserts`

- `addBatch()` copies the parameter list for each row (`PgPreparedStatement.java:1183-1199`, `preparedParameters.copy()`).
- `executeBatch` pipelines Bind/Execute pairs with **one Sync** (same code path as 1(b)).
- If the statement has `RETURNING`/generated keys and isn't described yet, the driver does a
  **describe-only round trip first** so the deadlock estimate knows the row size (`PgStatement.java:916-932`).
- `reWriteBatchedInserts=true` rewrites a batch of `insert … values (…)` into multi-row VALUES
  (`core/v3/BatchedQuery.java`).
  - Since 42.7.13 it merges up to 32,768 rows, bounded by `65535 / paramsPerRow`, and `reWriteBatchedInsertsSize` lowers the cap
    (PR #4207; `PGProperty.java:678-705`).
  - The statement qualifies only if (`Parser.java:238-247, 290-296`):
    - it starts with `INSERT`;
    - it is the first statement in the string;
    - it has a top-level `VALUES (`;
    - no `?` comes after the VALUES closing parenthesis.

    So `on conflict (id) do update set data = excluded.data` is still rewritable (inference), but
    `… do update set x = ?` is not.
  - Per-row update counts become `SUCCESS_NO_INFO` (`BatchResultHandler.java:218-257`).
  - Relevance to the port: bulk document inserts. Not the heterogeneous unit of work.

### 1(d) Pipelining across separate `execute` calls: no

- Every `execute(...)` path ends in `sendSync(); pgStream.flush(); processResults(...)` while holding the
  connection's `ResourceLock` (`QueryExecutorImpl.java:430-512, 674-753`). Nothing returns to the
  caller with responses outstanding.
- The JDBC API has no async or pipeline surface.
- Open and unreleased work (state on 2026-12-21):
  - **#2325** "Support pipelining queries" (opened 2021-10-27, updated 2026-06-19): https://github.com/pgjdbc/pgjdbc/issues/2325
  - **PR #4010** (beikov): pipelining across threads. The last comment (2026-06-19) adds a platform-thread test and asks what is left. vlsi has raised concerns about a second synchronisation regime and a "we don't need a pool" misuse.
  - **PR #4066** (davecramer, draft): a `pipelineMode` property with a reader thread. Its own numbers at about 20 ms RTT:
    - 500-row batch insert: 1.23×
    - 10k-row fetch: 1.80×
    - 200 sequential queries: 0.66× (a regression)
  - #4070 and #4071 were closed unmerged on 2026-05-14 (per the sub-agent's survey).
  - **#2511** "Support batching select statement executions" (open since 2022). vlsi: "It might be worth
    noting that `executePGQueryBatch` would cause the client to send all the queries before processing
    them." https://github.com/pgjdbc/pgjdbc/issues/2511
- **Conclusion: the composite `PreparedStatement` is the only released way to get Marten's heterogeneous one-round-trip shape on pgJDBC.**

### 1(e) Server-side prepare and the statement cache, as they apply to composites

Defaults (`PGProperty.java:552-578`):
- `prepareThreshold=5`
- `preparedStatementCacheQueries=256`
- `preparedStatementCacheSizeMiB=5`

https://jdbc.postgresql.org/documentation/server-prepare/

How the threshold works:
- The execute count lives on the `CachedQuery`, i.e. **per composite SQL string**
  (`PgStatement.isOneShotQuery`, `:435-442`; `PgPreparedStatement.java:207-213`).
- Below the threshold the flags include `QUERY_ONESHOT`, so every sub-statement uses the unnamed statement and is
  re-parsed.
- At the threshold, each sub-statement gets its own `S_n` name in `sendParse` (`QueryExecutorImpl.java:1800-1880`).

Binary results:
- Binary result format is chosen in `sendBind` only when the query's `fields` are already known
  (`QueryExecutorImpl.java:1905-1940`).
- `sendParse` clears `fields` whenever it re-parses (`:1817`).
- The comment at `PgStatement.java:493-494` says "Only use named statements after we hit the threshold. Note that only named statements can be transferred in binary format."
- **Inference:** a composite that never reaches the threshold always gets text-format results.

**Consequences for a Marten-shaped unit of work (inference):**
- The composite string changes whenever the mix of operations changes: N upserts of type A plus an append of k events to stream S, and so on.
- Each new shape is:
  - a cache miss, which costs `toCharArray`, a `StringBuilder`, `NativeQuery` objects and per-sub-statement `SimpleQuery`s;
  - an LRU insert that can **evict hot single statements** from a 256-entry / 5 MiB cache;
  - unnamed Parse for every sub-statement;
  - text results.
- Npgsql without auto-prepare also re-parses unnamed statements each time, so the parse cost is parity.
  The cache churn and text results are not parity.
- Mitigation for the spike: **canonicalise and cache the composite SQL string per batch shape** in the
  library. The same `String` instance has its hash cached, gets a pgJDBC cache hit, and reaches the
  prepare threshold.
  - The win depends on how many shapes repeat. Measure it: count distinct shapes over a realistic workload.
- **Composite statements are excluded from pgJDBC's built-in "heal and re-execute"** for
  `cached plan must not change result type`: "Don't retry composite queries as it might get partially
  executed" (`PgStatement.java:450-458`).
  - `flushCacheOnDdl=true` (default since 42.7.13, PR #4067) invalidates the cache on DDL the driver sees.
  - Leave `autosave=never` (default, `PGProperty.java:101-109`). `conservative`/`always` add a `SAVEPOINT` per execute.

### 1(f) Arrays, jsonb, binary transfer

**Primitive and string arrays**
- `setObject(i, LongArray/long[])` goes to `setObjectArray` (`PgPreparedStatement.java:783-807`). It uses
  `ArrayEncoding` and **binary-encodes** primitive and boxed arrays and `String[]` when binary send is on for that OID.
- Supported element types: `long`, `Long`, `int`, `Integer`, `short`, `Short`, `double`, `Double`, `float`, `Float`, `boolean`, `Boolean`, `byte[]`, `String`
  (`jdbc/ArrayEncoding.java:1008-1021`).
- Default binary-send OIDs include INT8, INT8_ARRAY, TEXT_ARRAY and VARCHAR_ARRAY (`jdbc/PgConnection.java:445-469`).
- `createArrayOf(typeName, Object[])` plus `setArray` takes the `PgArray` path. It sends `toBytes()` when available, otherwise the text literal (`:1231-1260`).
- **Use `setObject(i, long[])` / `setObject(i, Array<String>)` for `bigint[]`/`text[]`.**
  Use the `long[]` form rather than `Long[]`: the boxed form costs one `Long` per element before the driver sees it.

**jsonb**
- jsonb (OID 3802) is **not** in the binary set. Options:
  - `PGobject` with `type="jsonb"` and a `String` value. `setPGobject` resolves the OID and sends text (`:531-552`).
  - `setString` with `stringtype=unspecified`.
  - `setObject(i, json, Types.OTHER)`.
  - `?::jsonb` in SQL with `setString`.
- Every path goes **through a `String`**, and the driver then does `String.getBytes(UTF_8)` at send time (`core/v3/SimpleParameterList.java:575`). That is two copies of every document.
- **Idea to test (unconfirmed):** a `PGBinaryObject` that writes jsonb's binary format (version byte `1` plus UTF-8 JSON) straight from a serializer's `byte[]`, with `binaryTransferEnable=jsonb`.
  - Risk: that also switches jsonb *results* to binary, and I did not check whether `PgResultSet.getString` decodes binary jsonb.

**jsonb[] for `mt_quick_append_events`**
- `createArrayOf("jsonb", strings)` builds an escaped text array literal. That is allocation-heavy.
- **Alternative (inference, verify in PG):** bind `String[]` as binary `text[]` and cast in SQL with `?::jsonb[]`. PostgreSQL's array coercion applies the element cast.

**Settings**
- `binaryTransfer=true` is the default (`PGProperty.java:114-119`).
- `binaryTransferEnable` / `binaryTransferDisable` adjust the OID set.
- Binary *send* of parameters works on unnamed statements.
- Binary *receive* needs known fields (§1(e)).

### 1(g) Pitfalls

**Parameter limit**
- `PgPreparedStatement` constructor (`:104-121`): `maximumNumberOfParameters()` = **65,535** under
  the extended protocol, unlimited in `preferQueryMode=simple`. It throws "PreparedStatement can have at most
  65535 parameters…" (22023).
- Changelog 42.4.0 (2022-06-09): "queries with up to 65535 (inclusive) parameters are supported now
  (previous limit was 32767)".
- **The check is on `preparedParameters.getParameterCount()`, i.e. the composite's total**, even though
  the wire limit is per Bind.
- This differs from Marten/Npgsql: baseline §2.2 notes that Npgsql's limit applies per statement and the write path never checks it.
- So a JVM port must page composites by total parameter count as well as by operation count (Marten's default is 500 operations).

**Deadlock avoidance** (`QueryExecutorImpl.java:614-662`)
- `MAX_BUFFERED_RECV_BYTES = 64000`, `NODATA_QUERY_RESPONSE_SIZE_BYTES = 250`.
- `estimateQueryResponseBytes` (`:1667-1705`):
  - A described statement counts 250 bytes plus its max row size, assuming one row.
  - An unbounded row size counts the full 64000, which forces a Sync before it.
  - An **undescribed statement counts 250 bytes**. That includes every one-shot select in a composite.
- `flushIfDeadlockRisk` (`:1713-1733`) sends Sync, flushes and drains results when the running estimate would pass 64000.
  - It runs between sub-statements of a composite (`:1757-1765`) and between batch entries (`:703-709`).
  - The comment admits: "This is not 100% reliable".
- Open issue **#194** (since 2014) describes the residual risk, which `NOTIFY`s and `RAISE NOTICE` can defeat.
- **Inference for Marten:**
  - The risk is a select that returns many rows early in a composite whose request body is still large (big JSON documents). Undescribed selects are estimated at 250 bytes.
  - Put row-returning statements last, cap composite byte size, and set `socketTimeout` so a deadlock ends in a timeout rather than a hang. That timeout then surfaces as an ambiguous 08006 (§3).
- Send buffering: `maxSendBufferSize` defaults to 8192 (`PGProperty.java:479-482`).

**One sub-statement fails**
- PostgreSQL skips every extended-query message until Sync: "the backend issues ErrorResponse, then reads and discards messages until a Sync is reached".
  https://www.postgresql.org/docs/current/protocol-flow.html#PROTOCOL-FLOW-EXT-QUERY
- With autocommit off, the transaction becomes FAILED. Later statements on it get 25P02.
- pgJDBC records the first error and chains later ones (`receiveErrorResponse`, `:3034-3057`, with
  `initCause(transactionFailCause)` on errors after the first). `execute()` throws.
- Inference: results of the statements *before* the failure are dropped. `executeInternal` throws out of
  `execute(...)` before `result` is assigned (`PgStatement.java:529-541`).
- With autocommit **on**, everything before the Sync is one implicit transaction and rolls back.
  - **But** a deadlock-guard intermediate Sync commits the earlier segment.
  - `BatchResultHandler.secureProgress` records that (`BatchResultHandler.java:122-128`).
  - **Always run composites with autocommit off.**
- For `executeBatch`:
  - A `BatchUpdateException` carries the original SQLSTATE and cause (`:147-174`).
  - Update counts are `EXECUTE_FAILED` from the last secured point on.
  - In autocommit the exception is re-created at completion, "since rows after exception might indeed succeed" (`:177-199`).
- PostgreSQL pipelining semantics: "each Sync ordinarily causes an implicit COMMIT if the preceding step(s) succeeded".
  https://www.postgresql.org/docs/current/protocol-flow.html#PROTOCOL-FLOW-PIPELINING

### 1(h) A route not recommended: the internal multi-query API

- `org.postgresql.core.QueryExecutor.execute(Query[] queries, ParameterList[] params, BatchResultHandler, …)`
  (`core/QueryExecutor.java:187-210`) is exactly NpgsqlBatch: different `Query` objects, each with its own
  parameter list, and one Sync.
- But `BatchResultHandler`'s constructor is package-private (`BatchResultHandler.java:50`) and it discards rows.
- Using it would need a class in the `org.postgresql.jdbc` package. That is a split package and breaks under JPMS, on a non-public API.
- Only worth it if the composite's cache problem (§1(e)) proves fatal.

---

## 2. Alternatives with real pipelining

All of this section comes from a sub-agent's survey of current source. I spot-checked nothing in it
myself, so treat its line numbers as second-hand.

### Vert.x reactive PostgreSQL client (`io.vertx:vertx-pg-client` 5.2.5, 2026-12-17)

**Status:** very active.

**Pipelining**
- `PgConnectOptions.DEFAULT_PIPELINING_LIMIT = 256` (`PgConnectOptions.java:113`). A limit of 1 disables pipelining.
- `SocketConnectionBase.checkPending()` writes queued commands while `inflight < pipeliningLimit` and then does one `flush()` (`:231-288`).
- `PgEncoder` renders the buffered messages into one `ByteBuf` (`:135-150, 512-518`).
- **Different statements in one flush:** `SqlClientInternal.group(Handler<SqlClient>)` defers the flush. Its javadoc calls it "Experimental API not yet exposed", and it lives in an `impl` package.
- Without `group`, several queries issued without awaiting cost several TCP writes but still one round trip (inference).

**Syncs**
- **One Sync per command** (`ExtendedQueryPgCommandMessage.encode`, `:43-73`).
- `executeBatch(List<Tuple>)` sends Bind/Execute per tuple and **one Sync for the batch**.
- Under `conn.begin()`, a failure makes later pipelined commands fail with 25P02. Without a transaction, each command commits on its own.

**Prepare costs (main catch)**
- A statement not yet prepared triggers a separate Parse+Describe+Sync and **pauses the pipeline** until the answer arrives (`SocketConnectionBase.java:262-266, 318-347`).
- `cachePreparedStatements` **defaults to false** (`SqlConnectOptions.java:63`).
- So every new SQL text costs an extra round trip per connection, even with caching on.
- Npgsql instead sends Parse/Bind/Execute with client-inferred types and no prior Describe.

**Pool vs connection**
- `PgBuilder.pool()` doesn't pipeline. You need a `SqlConnection`.
- `PgBuilder.client()` pipelines, but `getConnection()` throws "Cannot acquire a connection on a pipelined pool". So it has no transactions.

**Integration and data**
- Kotlin: `vertx-lang-kotlin-coroutines` 5.2.5 provides `coAwait()`.
- Vert.x 5 has `ThreadingModel.VIRTUAL_THREAD`. `Future.await()` blocks a plain virtual thread.
- **No Spring `PlatformTransactionManager` integration.** It has its own socket and session.
- Allocation data: none found. TechEmpower uses it with cache on and limit 256.
- Docs: https://vertx.io/docs/vertx-pg-client/java/

### r2dbc-postgresql (1.1.4.RELEASE, GitHub release 2026-12-18)

- Maintained, effectively by one person (mp911de).
- `Connection.createBatch()` rejects SQL with parameters (`PostgresqlBatch.java:40-49`). It joins statements with `"; "` and runs them over the simple-query protocol.
- `Statement.bind().add()` runs bindings **sequentially**: the next binding is emitted only on the previous response's completion (`PostgresqlStatement.java:224-240`).
  - Open issue #527 confirms this with Wireshark: https://github.com/pgjdbc/r2dbc-postgresql/issues/527
- Separate `Statement`s run one conversation at a time (`ReactorNettyClient.java:119, 197-206`; `ExtendedFlowDelegate.java:300-306, 339-359`). Inference: no cross-statement pipelining.
- One Sync per statement.
- Spring's `R2dbcTransactionManager` is a `ReactiveTransactionManager`. It cannot join a JDBC transaction.

### pgjdbc-ng

- Last release 0.8.9 (2021-05-25). Last commit 2024-06.
- Effectively abandoned: https://github.com/impossibl/pgjdbc-ng

### jasync-sql (2.3.0, 2026-11-14)

- Its README, since 2026-11-20, says "Feature-Complete / Maintenance Mode" and points new projects at JDBC on virtual threads or R2DBC.
- **No pipelining.** A second query while one is pending throws `ConnectionStillRunningQueryException` (`PostgreSQLConnection.kt:406-438`).
- No Spring transaction manager. https://github.com/jasync-sql/jasync-sql

### Other

- **bpdbi** (github.com/bpdbi/bpdbi): a blocking, virtual-thread port of the Vert.x client with `enqueue()`/`flush()`.
  - Its author reports JMH numbers of 6.5–17× over pgJDBC at 1 ms latency (https://dev.to/cies/postgres-pipelines-from-the-jvm-with-bpdbi-14cd).
  - Not viable: one contributor, no license, no releases, last push 2026-03.

### Spring Modulith event publication registry (2.2.0, 2026-11-19)

- Implementations: JPA, JDBC, MongoDB, Neo4j. **No R2DBC/reactive registry.**
- Issue #174 "Reactive Spring Modulith" has been open since 2023-03-29.
- Sources: https://github.com/spring-projects/spring-modulith/blob/main/src/docs/antora/modules/ROOT/pages/events.adoc ; https://github.com/spring-projects/spring-modulith/issues/174

### Comparison

| Driver | Different parameterised statements, one round trip | Syncs | Shares a Spring/JDBC transaction | Status, Dec 2026 | Allocation data |
| --- | --- | --- | --- | --- | --- |
| pgJDBC 42.7.15 | **Yes**, through a composite `PreparedStatement` | 1 per execute (more only if the deadlock guard fires) | **Native** | Very active; pipeline PRs unmerged | None published (PR #4066 timings only) |
| Vert.x pg 5.2.5 | Yes, on one `SqlConnection` (needs `cachePreparedStatements=true`; a new SQL text pauses the pipeline) | 1 per command / per `executeBatch` | No | Very active | None found |
| r2dbc-postgresql 1.1.4 | No (parameterised statements are sequential) | 1 per statement | Reactive transaction manager only | Maintained, one maintainer | Qualitative only (#527) |
| jasync-sql 2.3.0 | No | 1 per statement | No | Maintenance mode | None |
| pgjdbc-ng 0.8.9 | Not assessed | — | It is JDBC | Abandoned | None |

---

## 3. Error classification on the JVM

### What pgJDBC throws

**Exception types (evidence)**
- `PSQLException extends SQLException` **directly** (`util/PSQLException.java:13`).
- `getServerErrorMessage()` (`:38`) is non-null **only for server ErrorResponses**.
- `ServerErrorMessage` exposes:
  - `getSQLState`, `getMessage`, `getSeverity`, `getDetail`, `getHint`, `getPosition`, `getWhere`
  - `getSchema`, `getTable`, `getColumn`, `getDatatype`, `getConstraint`
  - `getFile`, `getLine`, `getRoutine`, `getInternalQuery`
  - (`util/ServerErrorMessage.java:71-135`)
- pgJDBC does **not** use `SQLTransientException`, `SQLRecoverableException` or `SQLNonTransient*`.
  - A GitHub code search of pgjdbc/pgjdbc for `SQLTransientException`, `SQLRecoverableException` and `SQLNonTransient` returned 0 hits.
  - Caveat: GitHub code search can miss files. The class hierarchy above is the stronger evidence.
- Spring's `SQLExceptionSubclassTranslator` therefore never fires for pgJDBC errors. Spring falls back to SQLSTATE codes (§3, Spring).

**Client-side SQLSTATEs**
- `PSQLState` (`util/PSQLState.java`) defines 08001, 08003, 08004, **08006** `CONNECTION_FAILURE`, **08007** `CONNECTION_FAILURE_DURING_TRANSACTION`, 08P01, 08S01, 57014 `QUERY_CANCELED`, **58030** `IO_ERROR`, and others.
- **08007 is defined but never thrown.** A code search found it only in `PSQLState.java`.
- `PSQLState.isConnectionError(state)` covers 08001/08003/08004/08006/08007 (`:121-128`).

**Broken connection mid-call**
- Any `IOException` while sending or reading results calls `abort()` and becomes
  `PSQLException("An I/O error occurred while sending to the backend.", 08006, cause=IOException)`
  (`QueryExecutorImpl.java:492-496, 733-737`).
- Any other `Throwable` also aborts the connection (`:497-500`). That was hardened in 42.7.15, GHSA-cww3-qmc2-mjmr.
- After `abort()`, `PgConnection.isClosed()` returns the executor's closed flag. It does no network probe (`jdbc/PgConnection.java:1251-1253`).
- So a pgJDBC connection that broke is **known to be broken**. It is never silently re-opened onto a different backend, which is the Npgsql hazard in baseline §4.7 (#5577).
- HikariCP evicts it on the next `08*` it sees (`ProxyConnection.checkException`, `:151-185`; also 0A000, 57P01, 57P02, 57P03).

**`socketTimeout`** (seconds, default 0 = off; `PGProperty.java:752-755`)
- It is `SO_TIMEOUT` on reads. On a read during a query it throws `java.net.SocketTimeoutException`, an `IOException`.
- That becomes **08006 with `cause is SocketTimeoutException`**, and the connection is aborted. The outcome is unknown.
- `Connection.setNetworkTimeout` is the per-connection equivalent (`PgConnection.java:1789-1801`).

**`setQueryTimeout` / `queryTimeout`**
- `PgStatement.startTimer` schedules a `TimerTask` on the connection's shared `Timer`, one allocation per execute when a timeout is set (`PgStatement.java:1032-1047`).
- On expiry `cancel()` sends a CancelRequest on a **separate socket** (`cancelSignalTimeout`, default 10 s, `PGProperty.java:145-153`).
- The server answers the running statement with **57014** "canceling statement due to user request". The connection survives, and the transaction is FAILED.
- `statement_timeout` on the server also produces 57014, with message "canceling statement due to statement timeout".
- **The two can be told apart only by message text.**

**`Connection.isValid(t)`**
- Runs an empty simple query under a temporary network timeout (`PgConnection.java:1579-1620`).
- Returns `true` on 25P02, on the grounds that the connection is up, just in a failed transaction.

**Failed-transaction state (25P02 `in_failed_sql_transaction`)**
- After an error with autocommit off, `TransactionState.FAILED` is set from ReadyForQuery 'E'.
- Every later statement fails with 25P02, **chained** to the original cause via `initCause(transactionFailCause)` (`QueryExecutorImpl.java:3050-3055`).
- So a classifier that walks `cause` finds the original 40P01 or other code, which matches baseline §4.4's `Flatten`.
- A rollback is required. Spring's `DataSourceTransactionManager` does it on exception.

### HikariCP pool exhaustion vs mid-flight failure: distinguishable, with one trap

- `HikariPool.getConnection` throws `createTimeoutException`, a **`SQLTransientConnectionException`**:
  "Connection is not available, request timed out after …ms (total=…, active=…, idle=…, waiting=…)" (`HikariPool.java:184, 700-720`).
- It is thrown **before any SQL is sent**. Nothing can be in flight.
- **Trap:** the exception carries the SQLSTATE and error code of the pool's *last connection failure*, and chains it as `nextException` (`:705-718`).
  - With the database down that is typically `08001`.
  - So classify by **type and call site** (did `getConnection()` throw?), never by `sqlState.startsWith("08")`.
- **Read timeout:** `PSQLException` 08006 with `SocketTimeoutException` cause, from `execute`/`commit`. Something may be in flight.
- Contrast: in Npgsql both are `NpgsqlException(inner: TimeoutException)` (baseline §4.4).
- **Inference: on the JVM, a write can safely be retried after pool exhaustion**, because the attempt never started. Marten on .NET has to refuse it.
  - Caveat: under Spring-managed transactions the connection is taken at transaction begin, by `DataSourceTransactionManager`.
  - There the exception arrives as `CannotCreateTransactionException` wrapping the Hikari exception, outside the library's own retry boundary.

### Spring's translation (if anything goes through `JdbcTemplate`/`DataSourceUtils`)

- PostgreSQL SQLSTATE mapping in `spring-jdbc/.../sql-error-codes.xml:243-268` (main):
  - `cannotAcquireLockCodes` = 55P03
  - `cannotSerializeTransactionCodes` = **40001**
  - `deadlockLoserCodes` = 40P01
  - `dataAccessResourceFailureCodes` = 53000, 53100, 53200, 53300
  - `duplicateKeyCodes` = 21000, 23505
- 40001 maps to a `PessimisticLockingFailureException` subtype. That makes it a `TransientDataAccessException` (inference from the Spring hierarchy).
- So a policy of "retry on `TransientDataAccessException`" **would retry 40001**: the lost-update bug in baseline §4.4.
- Classify on the unwrapped `SQLException`. Walk `cause` and `nextException`.
- `SQLExceptionSubclassTranslator` maps `SQLTransientConnectionException` (Hikari) to a transient exception (`:70-72`).

### A JVM version of Marten's `WriteRetryClassifier` (inference; mirrors baseline §4.4)

```kotlin
enum class Outcome { NotStarted, RolledBack, StaleSnapshot, Deterministic, Unknown }

fun classify(e: Throwable): Outcome {
    var sawWire = false; var sawServer = false; var allRetryable = true; var stale = false
    walk(e) { t ->                                   // cause chain + SQLException.nextException, depth-capped
        when {
            t is java.sql.SQLTransientConnectionException && t !is PSQLException -> return Outcome.NotStarted // Hikari: nothing sent
            t is PSQLException && t.serverErrorMessage != null -> {
                sawServer = true
                val s = t.sqlState
                if (s == "40001") stale = true
                if (s !in RETRYABLE) allRetryable = false  // 40P01, 40000, 55P03, 55000, 55006, 53xxx, 57P03, 58xxx
            }
            t is PSQLException /* client-side */ || t is java.io.IOException -> sawWire = true // 08006 + SocketTimeoutException, 58030...
        }
    }
    return when {
        sawWire -> Outcome.Unknown               // a COMMIT may have been in flight
        stale -> Outcome.StaleSnapshot           // never replay
        sawServer -> if (allRetryable) Outcome.RolledBack else Outcome.Deterministic
        else -> Outcome.Deterministic
    }
}
// writes retry on NotStarted | RolledBack; reads retry on NotStarted | RolledBack | Unknown (fresh connection)
```

Two points need decisions:

1. **25P02 with a retryable cause.** `walk` sees the 40P01 through `initCause`. Treat 25P02 itself as
   neutral, so it neither poisons nor qualifies the outcome.
2. **Phase awareness.** With autocommit off and no `COMMIT` inside the composite, a wire failure that
   happens *before* `commit()` is called cannot have committed anything.
   - Inference: such a failure is safe to replay. But the old backend may still hold row locks until
     it notices the dead socket, and the replay could block on them.
   - Marten's .NET classifier does not make this distinction (baseline §4.4, "Any single unknown
     outcome poisons the batch").
   - Keep parity unless the spike shows it matters.
   - Under Spring-managed transactions the library doesn't own `commit()`, so it can't know the phase.

---

## 4. Retry/resilience libraries: per-call allocation

Sub-agent survey, from source. Byte sizes are arithmetic (compressed oops), not measurements.

| Library | Version / date | Status | Allocations per call on the success path (counted in source) | SQLSTATE hook |
| --- | --- | --- | --- | --- |
| Resilience4j Retry | 2.4.0, 2026-03-14 (Java 17) | Active (commits Dec 2026; virtual-thread PR #2335 merged 2026-04-20) | ≈5 objects, ≈104 B: decorated lambda + `ContextImpl` + `AtomicInteger` + 2×`AtomicReference`, plus the caller's capturing supplier; 2 shared `LongAdder` increments | `RetryConfig.retryOnException(Predicate<Throwable>)`, `retryExceptions`/`ignoreExceptions` (ignore wins), `retryOnResult`, `intervalBiFunction` |
| resilience4j-kotlin | Same train | Active; `Flow.retry` per-collection context fix PR #2621 merged 2026-12-13, unreleased | `executeSuspendFunction` is not `inline`: `AsyncContextImpl` + 2 atomics + suspend lambda + state machine | Same |
| Failsafe | 3.3.2, 2023-06-24 | **Dormant** (issue #396: maintainer's focus is Failsafe-go) | ≈13–15 objects, ≈350–450 B: several capturing lambdas, `SyncExecutionImpl`, `ArrayList`, atomics, a new `RetryPolicyExecutor` per policy per call, `Instant`, `ExecutionResult`; uses `synchronized` | `handleIf`, `abortOn(CheckedPredicate)` |
| Spring Framework 7 `RetryTemplate` | 7.0.0 GA 2025-11-13; current 7.1.1 / 7.0.12 (2026-12-17) | Active. **spring-retry is archived**: "no longer maintained … superseded by Spring Framework 7" | ≈5 objects, ≈110–130 B: `MutableRetryState` + `ArrayList(4)` + `Object[4]` + 2 capturing debug-log lambdas + the `Retryable` wrapper | `RetryPolicy.builder().predicate(Predicate<Throwable>)`; **no result predicate**; a non-retryable first failure is wrapped in `RetryException` (unwrap it) |
| Hand-written `inline fun`, or a `static final` non-capturing function plus explicit state | — | — | **0 from the retry machinery** | Your own |

Detail behind the table:

**Resilience4j** (`resilience4j-retry`)
- `Retry.decorateCheckedSupplier` is at `Retry.java:146-164`.
- `executeCheckedSupplier` builds a decorated lambda on every call (`:511-512`).
- `RetryImpl.context()` returns `new ContextImpl()` (`RetryImpl.java:109-110`), which allocates its atomics as field initialisers (`:147-151`).
- Events are published only when a consumer is attached and attempts > 0 (`:128-132`).
- Its `Retry.context()` and `Context.onResult/onComplete/onError` are public. An inline Kotlin loop
  could drive them and drop both lambdas, leaving 4 objects (inference).

**Published `-prof gc` numbers for any retry path: none found.** The nearest evidence:
- Resilience4j #1391 (CircuitBreaker, not Retry): 248 → 48 B/op after PR #1395. https://github.com/resilience4j/resilience4j/issues/1391
- #117 (2017): removing capturing suppliers cut CircuitBreaker allocation from 150 to 90 MB/s.
- Fusebox JMH, timing only: Resilience4j retry ≈48–59 ns serial, 71–93 ns at 8 threads, attributed to the shared adders. https://cljdoc.org/d/com.potetm/fusebox/1.0.11/doc/benchmarks

**The JVM equivalent of Polly's static lambda plus explicit state**

What the platform guarantees:
- JLS §15.27.4 only *permits* reuse of a lambda instance ("A new object need not be allocated on every evaluation"). https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.27.4
- HotSpot's `InnerClassLambdaMetafactory` binds a **non-capturing** lambda to a constant call site, so it is a singleton (`InnerClassLambdaMetafactory.java:219-235`).
- Capturing lambdas allocate on every evaluation.
- Kotlin 2.x compiles lambdas through `invokedynamic`/`LambdaMetafactory` by default (`-Xlambdas=indy`). Inference: the same singleton rule applies to non-capturing Kotlin lambdas.
- `inline` removes the function object entirely: https://kotlinlang.org/docs/inline-functions.html

C2 escape analysis is no substitute:
- Scalar replacement needs the whole chain inlined.
- It fails on allocation merges at control-flow joins: Shipilëv, *JVM Anatomy Quark #18*, `split()` allocated 16 B/op against ≈0 B/op for `single()`. https://shipilev.net/jvm/anatomy-quarks/18-scalar-replacement/
- Cesar Soares' C2 escape analysis report (https://cr.openjdk.org/~cslucas/escape-analysis/EscapeAnalysis.html):
  - the analysis is flow-insensitive;
  - callees over 150 bytecodes count as escaping;
  - about 80% of candidate methods on Renaissance/DaCapo are discarded;
  - only about 13% get any scalar replacement.
- JDK-8287061 `ReduceAllocationMerges`:
  - default **on from JDK 23** (`jdk-23+37`); it was in JDK 22 but disabled again in 22.0.1 (JDK-8325408);
  - an open silent-wrong-result bug (JDK-8400375) covers JDK 23–29.
- Inlining limits: `MaxInlineLevel` = 15 (JDK-8234863) and `FreqInlineSize` = 325.
- Megamorphic library call sites defeat inlining: Richard Startin, https://richardstartin.github.io/posts/does-inlined-mean-streamlined-part-1-escape-analysis
- Graal's partial escape analysis is flow-sensitive and stronger (Stadler et al., CGO 2014, doi:10.1145/2544137.2544157).
- **Conclusion (evidence and inference):** design for zero allocation with non-capturing or inline code. Verify with `-prof gc` on the target JDK. Never count on escape analysis.

**Kotlin specifics** (https://kotlinlang.org/docs/inline-classes.html; KEEP coroutines.md)
- A `@JvmInline value class` is **boxed** whenever it is used as a generic `T`, an interface or a nullable type. An `Outcome<T>` value class passed through a generic retry API will box (inference from that rule).
- A suspend function that has a non-tail suspend call allocates its state machine **on every invocation**, whether or not it actually suspends.
- A `suspend inline fun` retry adds no state machine of its own.
- **Binary-compatibility caveat (CLAUDE.md applies here too):** a public `inline` function's body is copied into callers. Keep it tiny and stable, and delegate to `@PublishedApi internal` non-inline helpers.

Sketch (inference):

```kotlin
class WriteRetry(val maxAttempts: Int, val baseDelayMs: Long) {
    @PublishedApi internal fun shouldRetry(e: Throwable, attempt: Int): Boolean =
        attempt < maxAttempts && classify(e).let { it == Outcome.NotStarted || it == Outcome.RolledBack }
    @PublishedApi internal fun pause(attempt: Int) =
        Thread.sleep(baseDelayMs shl (attempt - 1))       // a virtual thread unmounts here; add jitter
}

inline fun <R> WriteRetry.run(block: (attempt: Int) -> R): R {   // no lambda object, no context object
    var attempt = 1
    while (true) {
        try { return block(attempt) }
        catch (e: SQLException) { if (!shouldRetry(e, attempt)) throw e; pause(attempt++) }
    }
}
// Java-facing overload, Polly-style: a static final non-capturing BiFunction<S, Int, R> plus explicit state S
fun <S, R> WriteRetry.execute(state: S, fn: java.util.function.BiFunction<S, Int, R>): R = run { fn.apply(state, it) }
```

---

## 5. Minimal-allocation techniques for the command builder

### What pgJDBC itself allocates per execute (evidence; this is the floor the library cannot go below)

**Statement setup**
- `prepareStatement(sql)` allocates a new `PgPreparedStatement` (`PgConnection.java:1470-1474`).
- It looks up the cache with the SQL `String` as key. That is free when the same instance is reused and its hash is cached.
- On a **cache miss** it also allocates parse objects: `toCharArray`, `StringBuilder`, `NativeQuery`s, `SimpleQuery`s.
- `createParameterList()` allocates `new SimpleParameterList(n)`: `Object[n]`, `int[n]`, `byte[n][]`, `byte[n]` (`SimpleParameterList.java:49-53`).
  - A composite allocates one per sub-statement, plus a `SimpleParameterList[]` and a `CompositeParameterList` (`CompositeQuery.java:31-36`).

**Parameters**
- **`setLong` allocates a fresh `byte[8]`** when binary send is on, which is the default. Otherwise it allocates a `String` (`PgPreparedStatement.java:342-352`).
- `setInt` allocates a `byte[4]` (`:330-340`).
- So "avoid boxing" holds (no `Long`), but every primitive parameter still costs one small array.
- `setString` stores the `String`. The send encodes it with `getBytes(UTF_8)` (`SimpleParameterList.java:575`).
- `setObject(Long)` allocates the box at the call site; `setLong` does not.

**Execute and results**
- One `StatementResultHandler` (`PgStatement.java:529`), plus a `ResultWrapper` per result.
- Per row: one `Tuple` holding `byte[cols][]`, plus one `byte[]` per non-null column. There is a `PgResultSet` per result set.
- `ResourceLock.obtain()` returns `this`, so the lock costs nothing (`jdbc/ResourceLock.java`).
- Parse, only on a cache miss or unprepared statement: `nativeSql.getBytes(UTF_8)` (`QueryExecutorImpl.java:1854`).
- Inference: the driver allocates per parameter and per row whatever the library does. The library's job is not to *add* to that.

### Techniques (evidence where cited, otherwise standard JVM practice)

**SQL text**
- Reuse one `StringBuilder` per builder and call `setLength(0)`; the capacity is kept. `toString()` always copies.
- So the bigger win is **not producing a new SQL `String` at all** for a repeated shape. Cache the composite `String` per shape key (§1(e)).

**Parameters**
- Call the typed setters: `setLong`/`setInt`/`setBoolean`, and `setObject(i, LongArray)` for arrays.
- Never call `setObject(i, value: Any?)` on primitives: boxing plus a type switch.
- Store the builder's pending parameters in parallel primitive arrays (`LongArray`, `IntArray`) plus an `Array<Any?>` for references, with a type tag. Avoid a `List<Any>`.

**Varargs**
- Every Kotlin/Java varargs call allocates an array.
- Kotlin's spread operator `*arr` copies the array. This is widely reported in bytecode; I didn't confirm it in the docs.
- Give the hot API fixed-arity overloads.

**Inline functions and value classes**
- Kotlin `inline` higher-order functions avoid lambda objects, as with the `use { }` and `forEach` style used throughout.
- `value class` wrappers (ids, versions) are free only when they are used as their concrete type: not generic, not nullable, not behind an interface.

**Pooling and ThreadLocal**
- **Don't use `ThreadLocal` to cache builders under virtual threads.** JEP 444, "Thread-local variables": "do not use thread locals to pool costly resources among multiple tasks sharing the same thread in a thread pool. Virtual threads should never be pooled".
  - `-Djdk.traceVirtualThreadLocals` prints a stack trace when a virtual thread sets a thread local.
  - https://openjdk.org/jeps/444
- Prefer state owned by the unit of work: one builder per session, reused across `saveChanges` calls. Or use an explicit bounded pool, which is rarely worth it.
- HikariCP 7.1.0 still keeps a `ThreadLocal` list of recently used connections in `ConcurrentBag` (`ConcurrentBag.java:45-48, 147-148`). It has virtual-thread-specific yield changes (7.1.0 merged #2402, "avoid virtual-thread yield spin").
  - Inference: the thread-local fast path is wasted on one-shot virtual threads. That is harmless, but worth a JFR look under load.

### Measuring

**JMH with `-prof gc`**
- Read **`gc.alloc.rate.norm`** in B/op. It is exact per operation and independent of throughput.
- Use three benchmark families:
  - **builder-only**: no database; build an N-operation unit of work into a reusable builder;
  - **retry overhead**: no-op body; hand-written inline loop vs Resilience4j vs `RetryTemplate` vs Failsafe;
  - **end-to-end**: local PostgreSQL; composite vs `executeBatch` vs N separate `execute`s.
- Run the JMH forks with the target JDK and GC, because escape analysis results vary by JDK (§4).

**async-profiler `-e alloc`**
- Gives allocation flame graphs from TLAB-driven sampling (`--alloc <bytes>` sets the interval).
- It "does not affect Escape Analysis or allocation elimination".
- https://github.com/async-profiler/async-profiler/blob/master/docs/ProfilingModes.md

**JFR `jdk.ObjectAllocationSample`**
- Throttled and weighted, on by default. Introduced by JDK-8257602, integrated December 2020 (JDK 16).
- Use it for soak or end-to-end runs. Its sampling is coarser than async-profiler's (async-profiler #826 criticises the throttle).
- https://bugs.openjdk.org/browse/JDK-8257602

**Round trips**
- Localhost hides them. Inject latency with a Toxiproxy container in docker-compose.
- Count Syncs with `loggerLevel=TRACE`: pgJDBC logs `" FE=> Sync"` (`QueryExecutorImpl.java:1791`). Or use tcpdump/Wireshark on 5432.

---

## 6. Coroutines vs virtual threads for the blocking JDBC path

**JDK state**
- JEP 444 (virtual threads) is final in JDK 21.
- **JEP 491, "Synchronize Virtual Threads without Pinning", shipped in JDK 24** (status Closed, release 24):
  - Virtual threads now acquire, hold and release monitors independently of their carriers. `Object.wait()` no longer pins.
  - **Remaining pins:**
    - native code / FFM upcalls;
    - blocking while resolving or loading a class;
    - blocking inside a class initializer;
    - waiting for another thread to initialise a class.
  - `jdk.VirtualThreadPinned` (JFR) is kept for those cases, now carrying the reason. `jdk.tracePinnedThreads` is no longer needed.
  - https://openjdk.org/jeps/491
- JDK 25 is the LTS that includes it (inference from the release cadence). Target JDK 25 for the spike.

**pgJDBC**
- 42.6.0 (2023-03-17): "replace the usages of synchronized with ReentrantLock" (PR #2635, changelog line under 42.6.0).
- Statement and connection paths take a `ResourceLock` (a `ReentrantLock`), so they are friendly to virtual threads even on JDK 21.
- Socket reads are blocking `java.net` I/O, which unmounts a virtual thread on JDK 21+.
- The query-timeout `Timer` thread is a platform thread. That is harmless.

**HikariCP 7.1.0**
- Detects virtual threads in `ConcurrentBag` (`:67-97, 220-225`).
- Size the pool for the database, not for the thread count. With virtual threads the pool is the real concurrency limiter, so `connectionTimeout` and the Hikari exception from §3 become the back-pressure signal.

**kotlinx.coroutines**
- 1.11.0 (2026-05-08); 1.12.0-rc01 (2026-12-18).
- There is still **no built-in Loom dispatcher**. Issue #3606 "Integration with JVM Virtual Thread (project LOOM)" has been open since 2023.
- Options for `suspend` wrappers over the blocking core:
  1. `withContext(Dispatchers.IO.limitedParallelism(n))`. `Dispatchers.IO` defaults to 64 threads, and each view gets its own `n`.
     `limitedParallelism` limits threads, not coroutines (https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/limited-parallelism.html).
     Set `n` ≈ the pool size so coroutines queue in the dispatcher rather than parking threads in Hikari.
  2. `Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()`: one virtual thread per dispatched block. The commonly cited caveat is that it costs a context switch per dispatch (per Roman Elizarov, second-hand in forum threads).

**What the library should expose (inference)**
- A **blocking core API**, so it composes with Spring `@Transactional`, `DataSourceUtils` and the Modulith JDBC registry in one transaction, and runs on virtual threads (Spring Boot `spring.threads.virtual.enabled=true`).
- Thin **`suspend` extension wrappers** in a separate artifact, using option 1 with a dispatcher the caller can configure. Name them as `suspend fun DocumentSession.saveChangesAwait()`-style extensions so that binary compatibility of the core is unaffected.
- Don't build a reactive core; §2 rules it out for the Modulith requirement.
- A suspend wrapper cannot carry a Spring `@Transactional` context across dispatcher hops unless the transaction is bound to the thread that runs the blocking block. Keep the whole transaction inside one `withContext` block.

---

## Recommended spike stack and the three things most likely to go wrong

### Stack

**Driver: pgJDBC ≥ 42.7.15, HikariCP 7.1.0, JDK 25, virtual threads, Spring `DataSourceTransactionManager`.**

- Write path: one composite `PreparedStatement` per page of operations.
  - Autocommit off. `BEGIN` piggybacks, then one Sync, then `commit()`.
  - Page by operation count **and** total `?` count (< 65,535) **and** a request-size cap.
- Bulk homogeneous inserts: `executeBatch`, optionally with `reWriteBatchedInserts`.
- Batched reads: a composite of selects, walked with `getMoreResults()`.
- Properties to set:
  - `autosave=never`
  - `binaryTransfer=true`
  - `socketTimeout` set above the server `statement_timeout`
  - `tcpKeepAlive=true`
- Prefer server `statement_timeout` (via `options=-c statement_timeout=…`) over `setQueryTimeout`. Inference: it avoids a `TimerTask` per execute and the cancel-on-a-second-socket race.
- Why this driver: it is the only one that does Marten's commit shape in one round trip *and* shares the Spring/Modulith JDBC transaction (§2).
- Keep Vert.x `vertx-pg-client` only as a benchmark comparator, to see what true pipelining buys at realistic RTT.

**Retry: a hand-written `inline` Kotlin loop**, plus a Java-facing overload taking a `static final` non-capturing `BiFunction<S, Int, R>` with explicit state, driven by the §3 classifier.
- Classifier outcomes: NotStarted / RolledBack / StaleSnapshot / Deterministic / Unknown.
- That gives zero allocations from the retry machinery, and the predicate stays a reviewed allowlist.
- Optional adapters:
  - Resilience4j, for users who want its metrics and events (≈5 objects per call; active project).
  - Spring Framework 7 `RetryTemplate`, for application-level `@Retryable`.
- Avoid Failsafe (dormant, heaviest) and spring-retry (archived).

**Measurement:**
- JMH `-prof gc` (`gc.alloc.rate.norm`, B/op) for builder, retry and end-to-end benchmarks on JDK 25 with the production GC.
- async-profiler `-e alloc` to attribute bytes.
- JFR `ObjectAllocationSample` on a soak test.
- Toxiproxy latency (1 ms and 20 ms) plus TRACE Sync counting, to prove the round-trip count rather than assume it.
- Run every A/B against the unchanged baseline in the same JMH session.

### The three things most likely to go wrong

**1. The composite string defeats pgJDBC's caches.**
- Because the cache key is the whole composite SQL, a varying operation mix means for every unit of work:
  - re-parse on the client and the server;
  - an LRU insert that evicts hot single statements;
  - no server-side prepare;
  - text-format results (inference);
  - no automatic heal on `cached plan must not change result type` (`PgStatement.java:450-458`).
- The parameter cap applies to the composite's total.
- What to check in the spike:
  - measure how many distinct shapes a realistic workload produces;
  - canonicalise and cache the SQL per shape;
  - compare with splitting the unit of work into a few stable composites (for example, one per document type plus the append), which costs one round trip each.

**2. Retry classification goes subtly wrong.**
- The usual JVM wrappers hide the cause:
  - `BatchUpdateException`;
  - 25P02 chained to the real error;
  - Spring `DataAccessException` (which treats 40001 as transient);
  - `CannotCreateTransactionException` around Hikari;
  - Hikari's timeout carrying an `08001` SQLSTATE.
- A socket timeout surfaces as 08006 with the connection aborted.
- Classify on the unwrapped chain by type, by whether a server ErrorResponse is present, and by SQLSTATE allowlist.
- Never classify by `08*` alone. Never by `TransientDataAccessException`.
- Port the .NET `write_retry_classification` tests as fault-injection tests: Toxiproxy cut mid-batch and mid-commit, a forced deadlock, `lock_timeout`, and pool exhaustion.

**3. The "minimal allocation" goal gets set by the driver and the JIT, not the library.**
- pgJDBC allocates per parameter (`byte[8]` per `setLong`, a UTF-8 copy per string), per result and per row.
- JSON goes through `String` twice.
- Capturing lambdas in any retry library are not reliably scalar-replaced by C2.
- If the spike measures only end-to-end B/op, library-side gains may vanish in the driver's noise, or regress silently when a call site turns megamorphic.
- Measure builder and retry overhead in isolation, and treat the driver's floor as a separate number.

**Also watch:** the pgJDBC batch deadlock heuristic (§1(g), #194). Undescribed selects are estimated at 250 bytes, so large JSON request bodies combined with early row-returning statements can hang until `socketTimeout`, which then becomes an Unknown write outcome. Order row-returning statements last and cap composite byte size.

---

## Sources

**pgJDBC**
- Repo: https://github.com/pgjdbc/pgjdbc
- Source at tag `REL42.7.15`, files under `pgjdbc/src/main/java/org/postgresql/`:
  - `core/v3/QueryExecutorImpl.java`
  - `core/Parser.java`
  - `core/v3/CompositeParameterList.java`
  - `core/v3/CompositeQuery.java`
  - `core/v3/SimpleParameterList.java`
  - `core/QueryExecutorBase.java`
  - `core/CachedQueryCreateAction.java`
  - `core/QueryExecutor.java`
  - `jdbc/PgStatement.java`
  - `jdbc/PgPreparedStatement.java`
  - `jdbc/BatchResultHandler.java`
  - `jdbc/PgConnection.java`
  - `jdbc/ArrayEncoding.java`
  - `jdbc/ResourceLock.java`
  - `util/PSQLState.java`
  - `util/PSQLException.java`
  - `util/ServerErrorMessage.java`
  - `PGProperty.java`
  - `CHANGELOG.md`
- Docs: https://jdbc.postgresql.org/documentation/query/ ; https://jdbc.postgresql.org/documentation/server-prepare/
- Issues and PRs:
  - https://github.com/pgjdbc/pgjdbc/issues/2325
  - https://github.com/pgjdbc/pgjdbc/pull/4010
  - https://github.com/pgjdbc/pgjdbc/pull/4066
  - https://github.com/pgjdbc/pgjdbc/issues/2511
  - https://github.com/pgjdbc/pgjdbc/issues/194
- Maven metadata: https://repo1.maven.org/maven2/org/postgresql/postgresql/maven-metadata.xml

**PostgreSQL**
- Protocol flow: https://www.postgresql.org/docs/current/protocol-flow.html (#PROTOCOL-FLOW-EXT-QUERY, #PROTOCOL-FLOW-PIPELINING)
- libpq pipeline mode: https://www.postgresql.org/docs/current/libpq-pipeline-mode.html ("If used in blocking mode it is possible for a client/server deadlock to occur.")

**HikariCP**
- Source (`dev` branch): `src/main/java/com/zaxxer/hikari/pool/HikariPool.java`, `pool/ProxyConnection.java`, `util/ConcurrentBag.java`, `CHANGES`
- Repo: https://github.com/brettwooldridge/HikariCP

**Spring**
- `spring-jdbc/src/main/resources/org/springframework/jdbc/support/sql-error-codes.xml`
- `SQLExceptionSubclassTranslator.java` (main): https://github.com/spring-projects/spring-framework
- Resilience features announcement: https://spring.io/blog/2025/09/09/core-spring-resilience-features
- Spring Modulith events docs and issue #174 (links in §2).

**Vert.x, r2dbc, jasync, pgjdbc-ng**
- https://github.com/eclipse-vertx/vertx-sql-client
- https://vertx.io/docs/vertx-pg-client/java/
- https://github.com/pgjdbc/r2dbc-postgresql (#527, #684, #733)
- https://github.com/jasync-sql/jasync-sql
- https://github.com/impossibl/pgjdbc-ng
- TechEmpower FrameworkBenchmarks #7019, #7381

**Resilience libraries**
- https://github.com/resilience4j/resilience4j (`resilience4j-retry/.../RetryImpl.java`, `Retry.java`, `RetryConfig.java`; issues #1391, #117, #140)
- https://github.com/failsafe-lib/failsafe (issue #396)
- https://github.com/spring-projects/spring-retry (archived)
- https://cljdoc.org/d/com.potetm/fusebox/1.0.11/doc/benchmarks

**JVM**
- JEPs: https://openjdk.org/jeps/444 ; https://openjdk.org/jeps/491
- https://shipilev.net/jvm/anatomy-quarks/18-scalar-replacement/
- https://cr.openjdk.org/~cslucas/escape-analysis/EscapeAnalysis.html
- JDK bugs: JDK-8287061, JDK-8325408, JDK-8400375, JDK-8234863, JDK-8257602
- https://richardstartin.github.io/posts/does-inlined-mean-streamlined-part-1-escape-analysis
- JLS §15.27.4: https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.27.4

**Kotlin**
- https://kotlinlang.org/docs/inline-functions.html
- https://kotlinlang.org/docs/inline-classes.html
- https://github.com/Kotlin/KEEP/blob/master/proposals/coroutines.md
- https://github.com/Kotlin/kotlinx.coroutines/issues/3606
- https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/limited-parallelism.html
- Forum threads on Loom dispatchers: https://discuss.kotlinlang.org/t/can-coroutines-leverage-the-new-loom-compatible-jdbc-drivers/27473 ; https://chanhi2000.github.io/bookshelf/kt.academy/dispatcher-loom.html

**Profiling**
- https://github.com/async-profiler/async-profiler/blob/master/docs/ProfilingModes.md
- https://bugs.openjdk.org/browse/JDK-8257602
- https://github.com/async-profiler/async-profiler/issues/826

**Other**
- bpdbi: https://dev.to/cies/postgres-pipelines-from-the-jvm-with-bpdbi-14cd
