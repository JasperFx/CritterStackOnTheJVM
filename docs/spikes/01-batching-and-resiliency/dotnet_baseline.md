# .NET baseline: how Marten + Weasel batch SQL and retry today

Read-only survey for the Kotlin/JVM spike. Every claim has a `path:line`. Paths are relative to the
checkout named below unless they start with a repo name.

## Checkouts used

| Repo | Checkout | Commit | Versus remote |
| --- | --- | --- | --- |
| Marten | `marten` | `ffcca7669` "Merge PR #6357 release-10.5.0" (2026-12-20) | = `origin/master`. Its only local change is one untracked file under `src/PatchingTests` that nothing here touches. The primary checkout `marten` is at `7421cba17`, 60 commits behind, so I did not use it. |
| Weasel | `weasel` | `5e58f00` (2026-12-10) | 26 behind `origin/master` `000f199` (Weasel 10.3.0, the version Marten pins, `Directory.Packages.props:1373`). No worktree is closer. Between the two commits, the only cited file that changed is `src/Weasel.Postgresql/CommandBuilder.cs`. 10.3.0 inserts 14 lines at line 22: an explicit `ICommandBuilder.AddParameters(object)` that carries the trim attribute (weasel#944). Line numbers below 22 in that file are unchanged, and line numbers from 22 on are 14 higher in 10.3.0. Every other Weasel line number is exact for 10.3.0. |
| JasperFx | `jasperfx` | `7bd811ad` = tag `v3.33.0` = `origin/main` | Marten pins 3.33.0 (`Directory.Packages.props:989`). |
| Polly | NuGet cache `~/.nuget/packages/polly.core/8.6.5` | Polly.Core 8.6.5, transitive through JasperFx (`jasperfx/Directory.Packages.props:73`, `jasperfx/src/JasperFx/JasperFx.csproj:27`) | Marten has no direct Polly reference. |

Npgsql is 11.0.0 (`Directory.Packages.props:1055`).

---

## 0. Call-path diagram (one `SaveChangesAsync` on a default lightweight session)

```
DocumentSessionBase.SaveChangesAsync                         DocumentSessionBase.SaveChanges.cs:22
 ├─ processChangeTrackers / HasOutstandingWork()             :26-38   (nothing to do -> return, no SQL)
 ├─ _workTracker.AssertVersionsPinnedForCommitAreUnchanged   :43
 ├─ EventGraph.ProcessEventsAsync  ──► QuickEventAppender.registerOperationsForStreams
 │       queues QuickAppendEventsOperation (+ AssertStreamVersion / InsertStream / tag ops)
 │       into the SAME _workTracker as the document ops           Events/QuickEventAppender.cs:25-170
 ├─ _workTracker.Sort(Options)   (only when >1 doc type with FK deps)  Internal/UnitOfWork.cs:135-145, 331+
 ├─ EnsureStorageExistsAsync per doc type                    :66-72
 ├─ listeners.BeforeSaveChangesAsync                         :74-77
 ├─ new UpdateBatch(_workTracker.AllOperations)              :86
 └─ ExecuteBatchAsync(batch)                                 :299
     ├─ batch.BuildPages(session)  ──► OperationPage(ctor) per <=UpdateBatchSize ops
     │       for each op: builder.StartNewCommand(); op.ConfigureCommand(builder, session)
     │       (ConfigureCommand runs ONCE per SaveChanges, never per attempt)   OperationPage.cs:41-52
     ├─ PagesExecution(pages, _connection, participants)     :343
     ├─ RepeatableRead+?  ──► lifetime.ExecuteBatchPagesAsync directly (NO retry)     :367-372
     │  else
     │  Options.WriteResiliencePipeline.ExecuteAsync(
     │      static (e,t) => e.Connection.ExecuteBatchPagesAsync(e.Pages, e.BeginAttempt(), t, e.Participants),
     │      execution, token)                                 :375-376
     │   ═══ retry boundary: everything below runs again per attempt ═══
     │   AutoClosingLifetime.ExecuteBatchPagesAsync           AutoClosingLifetime.cs:137
     │     ├─ NEW connection from pool, OpenAsync, AfterOpenedAsync (RLS set_config)   :140-142
     │     ├─ BeginTransactionAsync (server default isolation)                       :146
     │     ├─ per page: batch = page.Compile()  (same NpgsqlBatch object every attempt) :152
     │     │     batch.Timeout/Connection/Transaction                                 :154-156
     │     │     reader = batch.ExecuteReaderAsync  ── failure ─► page.TryTransformExecuteFailure :164-175
     │     │     page.ApplyCallbacksAsync(reader, exceptions)                         :179
     │     │        op[i].PostprocessAsync(reader, exceptions); reader.NextResultAsync  OperationPage.cs:114-150
     │     │        then drain + per-statement RecordsAffected pass (logs only)       OperationPage.cs:340-409
     │     ├─ catch: RollbackAfterFailureAsync (CancellationToken.None) ; transformAndThrow(pages,e) :197-205
     │     ├─ exceptions.Count==1 -> rollback, rethrow it; >1 -> rollback, AggregateException      :207-220
     │     ├─ participants.BeforeCommitAsync(conn, tx)   (runs on EVERY attempt)                  :222-228
     │     ├─ tx.CommitAsync                                                                       :230
     │     ├─ participants.AfterCommitAsync              (runs once, after durable commit)         :236-242
     │     └─ finally conn.CloseAsync                                                              :244-247
     │   ═══ WriteRetryClassifier.IsSafeToRetry decides on the exception that escaped ═══
     ├─ executeAfterCommitListeners                                         :379
     ├─ catch DcbConcurrencyException -> describe the lost boundary          :381-389
     ├─ catch e -> MartenExceptionTransformer.InOrder(app transforms, OperationPage.TransformsFor(pages,e)).TransformAndThrow(e)  :390-395
     ├─ the exceptions list from the last attempt -> rethrow one / AggregateException  :397-406
     ├─ catch -> tryApplyTombstoneEventsAsync (enqueued, never awaited, #5688)          :408-412
     └─ finally: every op that is IDisposable -> Dispose()  (returns pooled column buffers) :413-425
```

For a read, `QuerySession.ExecuteReaderAsync(NpgsqlBatch)` calls `Options.ResiliencePipeline.ExecuteAsync(static (e,t) => e.Lifetime.ExecuteReaderAsync(e.Batch,t), new BatchExecution(batch,_connection))`
(`Internal/Sessions/QuerySession.Execution.cs:51-59`). The retry boundary covers opening the reader and nothing
else. `IQueryHandler.HandleAsync` reads the reader outside the pipeline (`:137-150`), so a failure partway
through reading results is never retried.

---

## 1. Command building (Weasel)

### 1.1 Interfaces, verbatim member lists

`Weasel.Core.ICommandBuilder` is the dialect-neutral interface (`weasel/src/Weasel.Core/ICommandBuilder.cs:19-155`):

```csharp
public interface ICommandBuilder
{
    string TenantId { get; set; }
    string? LastParameterName { get; }
    int ParameterCount => UnknownParameterCount;        // DIM, :71 ; -1 from builders compiled < 9.40
    public const int UnknownParameterCount = -1;        // :79
    void Append(string sql);
    void Append(char character);
    void AppendParameters(params object[] parameters);
    DbParameter AppendParameter(object value);
    IGroupedParameterBuilder CreateGroupedParameterBuilder(char? separator = null);
    DbParameter[] AppendWithDbParameters(string text);
    DbParameter[] AppendWithDbParameters(string text, char placeholder);
    void StartNewCommand();
    [RequiresUnreferencedCode(...)] void AddParameters(object parameters);
    void AddParameters(IDictionary<string, object?> parameters);
    void AddParameters<T>(IDictionary<string, T> parameters);
}
```

The `ParameterCount` remarks (`:37-70`) say the count is for the current command and resets at
`StartNewCommand`. They also say the DIM default exists because adding an interface member without
one is a runtime `TypeLoadException` for already-compiled implementers (weasel#682, weasel#616). A
negative answer means "no information", and the caller has to take its conservative path.

`Weasel.Postgresql.ICommandBuilder` adds the Npgsql-typed members (`weasel/src/Weasel.Postgresql/ICommandBuilder.cs:12-46`):

```csharp
public interface ICommandBuilder: Weasel.Core.ICommandBuilder
{
    NpgsqlParameter AppendParameter<T>(T value);
    NpgsqlParameter AppendParameter<T>(T value, NpgsqlDbType dbType);
    new NpgsqlParameter AppendParameter(object value);
    NpgsqlParameter AppendParameter(object? value, NpgsqlDbType? dbType);
    new IGroupedParameterBuilder CreateGroupedParameterBuilder(char? seperator = null);
    NpgsqlParameter[] AppendWithParameters(string text);
    NpgsqlParameter[] AppendWithParameters(string text, char placeholder);
}
```

`IGroupedParameterBuilder` (`weasel/src/Weasel.Postgresql/GroupedParameterBuilder.cs:12-16`) has
`AppendParameter<T>(T? value)` and `AppendParameter<T>(T? value, NpgsqlDbType)`. The implementation
writes the separator before every parameter except the first, then delegates
(`GroupedParameterBuilder.cs:30-46`). It is how one operation writes `fn($1,$2,...)`.

There are two implementations, and Marten uses `BatchBuilder` for everything it executes:

| | `BatchBuilder` (`Weasel.Postgresql/BatchBuilder.cs`) | `CommandBuilder` (`Weasel.Postgresql/CommandBuilder.cs`) |
| --- | --- | --- |
| Target | `NpgsqlBatch`, one `NpgsqlBatchCommand` per `StartNewCommand` | single `NpgsqlCommand` |
| Placeholder | positional `$N`, N = `_current.Parameters.Count` after the add (`:70-71`) | named `:p0`, `:p1`... (prefix `':'` at `:18`, names from `ParameterNames.ForPosition`, `Weasel.Core/CommandBuilderBase.cs:196`) |
| `StartNewCommand` | closes the current command's text and opens a new batch command (`:219-228`) | no-op: "Npgsql happily executes several statements from one command" (`:90-93`) |
| Typed `AppendParameter<T>` | `new NpgsqlParameter<T>{ TypedValue = value }`, no boxing (`:61-74`) | explicit impl forwards to `base.AppendParameter(object?)`, so it boxes (`:35-39`) |
| `ParameterCount` | `_current?.Parameters.Count ?? 0`, per batch command (`:47`) | `_command.Parameters.Count` (`CommandBuilderBase.cs:79`) |

### 1.2 `BatchBuilder` mechanics (`weasel/src/Weasel.Postgresql/BatchBuilder.cs`)

- State: one `NpgsqlBatch`, one shared `StringBuilder _builder`, and `NpgsqlBatchCommand? _current` (`:12-14`).
- Every `Append*` / `AppendParameter*` starts with `_current ??= appendCommand()`. That call creates a
  batch command and adds it to `_batch.BatchCommands` straight away (`:26-32`, `:49-59`).
- `AppendParameter<T>(T value[, NpgsqlDbType])` (`:61-90`) adds the parameter to the current batch
  command, then writes `'$'` and the count as an int, so no string is built for the number.
- The `object` overload (`:93-108`) creates a plain `NpgsqlParameter{Value=value}`. Its commented-out
  `ParameterName = "p" + ...` keeps a note: "This is still important for the Marten compiled query feature".
- `AppendWithParameters(text, '?')` (`:175-206`, net8+) splits the cached SQL text with
  `ReadOnlySpan.Split`, so no `string[]` is allocated. For each `?` it binds a placeholder
  `AppendParameter<object>(DBNull.Value, NpgsqlDbType.Text)` that the caller overwrites. Before
  anything is written it sets `_current ??= appendCommand()`. The comment there: "With zero
  placeholders AppendParameter never runs, and the SQL would be silently discarded by the next
  StartNewCommand(). See weasel#526."
- `StartNewCommand()` (`:219-228`) sets `_current.CommandText = _builder.ToString()`, calls `_builder.Clear()`,
  and then `_current = appendCommand()`. It therefore always opens a new, still-empty batch command.
- `Compile()` (`:291-304`) makes sure at least one command exists, writes the pending text into
  `_current.CommandText`, and returns the same `NpgsqlBatch`. It is idempotent: compiling again
  rewrites the same text into the same command.
- `AppendParameter(object?, NpgsqlDbType?)` (`:306-318`) carries `// TODO -- eliminate the lookup of this thing.`
- Named parameters (`AddParameters(...)`, `:239-289`) add `NpgsqlParameter{ParameterName=key}` to the current batch
  command and change no SQL text. Only user-supplied SQL uses them.

### 1.3 Choosing the parameter type

- `BatchBuilder` never infers anything. Either the caller passes an `NpgsqlDbType`, or the caller sets
  `param.NpgsqlDbType` on the parameter it gets back, or Npgsql infers the type from `T` / `Value`.
  Marten's operations set the type explicitly almost everywhere, for example:
  - `QuickAppendEventsOperationBase.cs:272-295`: `Array | Uuid`, `Array | Varchar`, `Array | Jsonb`, `Array | Bytea`
  - `StorageOperation.cs:69-98`: `Uuid` for versions, `Bigint` for revisions
- The named-parameter `CommandBuilderBase` path does infer. `AddNamedParameter` calls
  `_provider.TryGetDbTypeForValue(value)` when no type is given (`Weasel.Core/CommandBuilderBase.cs:220-248`,
  `Weasel.Postgresql/PostgresqlProvider.cs:130-144`), and an unmapped type defers to the driver (weasel#404).
- The closed-shape document ops bind through dialect-neutral `DbParameter[]` slots and call
  `_descriptor.Dialect.SetParameterType(...)` / `SetIdParameterType(...)` on them
  (`Weasel.Storage/ClosedShapeUpsertOperation.cs:72-100`). Those slots come from `AppendWithDbParameters`,
  so they are `NpgsqlParameter<object>`. **Setting `.Value` on them boxes value types such as a Guid id.**
  The typed, non-boxing path is used only where code calls `AppendParameter<T>` directly: the event
  column arrays, versions, and stream ids.

### 1.4 Allocation tricks in this area (with the comments that justify them)

| Trick | Where | Why (quoted or paraphrased from the comment) |
| --- | --- | --- |
| `NpgsqlParameter<T>.TypedValue` | `BatchBuilder.cs:64-66, 79-82` | Avoids boxing. Npgsql writes `T` through its generic converter. |
| `$N` written as `char` + `int` | `BatchBuilder.cs:70-71` | No string allocation for the placeholder. |
| Precomputed `"p0".."p511"` | `Weasel.Core/ParameterNames.cs:3-43` | "Naming by position is a per-parameter string allocation on every append path; the overwhelming majority of commands bind far fewer parameters than the table holds, so the common case allocates nothing (weasel#556)." `BatchBuilderBenchmarks.cs:3-22` notes PostgreSQL's `$N` "never named its parameters, so it never paid the allocation". |
| Span split of cached SQL | `BatchBuilder.cs:182-203` | `UpsertSql` etc. are built once per document type with `?` placeholders (`Weasel.Storage/DocumentStorageDescriptor.cs:234`), and each call splits by span. |
| One `StringBuilder` per builder, `Clear()` per command | `BatchBuilder.cs:13, 226` | Reused across the commands of one batch. **Not pooled across batches.** `CommandBuilderBase` says so: `// TEMP -- will shift this to being pooled later` (`Weasel.Core/CommandBuilderBase.cs:49-50`). |
| Pooled column arrays (`PooledList<T>` over `ArrayPool<T>.Shared`) | `src/Marten/Services/PooledList.cs:30-51` | "stage per-batch column arrays for Npgsql `Array \| …` parameters without allocating a fresh `T[]` per Save". `Count` reports the requested length, so Npgsql sends exactly `count` elements even though the rented array is longer. A struct enumerator avoids boxing (`:118-120`). |
| Zero the visible window on rent | `PooledList.cs:41-50` | #5569: "a rental can arrive holding another library's strings … Zero the visible window on rent so an unassigned slot always binds as NULL." |
| One pooled buffer for every binary event payload, bound as `ReadOnlyMemory<byte>` slices | `QuickAppendEventsOperationBase.cs:299-375` | #5731 / jasperfx#1187. "The slices are only taken once every event has been written, because a write that grows the buffer moves it to a new rented array and returns the old one to the pool." |
| Direct UTF-8 serialization | `QuickAppendEventsOperationBase.cs:382-387`, `Services/SystemTextJsonSerializer.cs:118-133` | Skips the UTF-16 string. Note that `WriteToParameter` still allocates one sized `byte[]` per document (`SerializeToUtf8Bytes`). |
| Cached serialized headers per session | `StorageOperation.cs:264-283` | "under load N storage ops in one batch reuse one serialization". |
| Indexed loops instead of LINQ | `OperationPage.cs:112-114`, `BatchedQuery.cs:191`, `UpdateBatch.cs:41-54` | 9.0 (#4375): "avoids the SkipIterator + List enumerator allocations"; single-page fast path in `BuildPages`. |
| No alloc in the sort check for one doc type | `Internal/UnitOfWork.cs:331+` | #5730. |
| Shared sentinel `Queue<long>` | `Events/QuickEventAppender.cs:16-23` | #4294: the per-save allocation was dead on the quick path. |

**Rental lifetime is the rule a JVM port must keep.** Rentals belong to the unit of work, not to one
attempt. `QuickAppendEventsOperationBase.cs:108-112`:

> NOT in PostprocessAsync: the resilience pipeline can re-execute the very same NpgsqlBatch (OperationPage calls ConfigureCommand once, in its constructor, and Compile() only hands back the already-built batch), and a released PooledList reports Count = 0, so the retry would send empty event_ids arrays. See #5262.

They are released in the `finally` of `ExecuteBatchAsync` (`DocumentSessionBase.SaveChanges.cs:413-425`) through `IDisposable` (`QuickAppendEventsOperationBase.cs:608-611`).

`PooledList`'s own doc comment (`PooledList.cs:20-24`) still says "Dispose … typically in Postprocess", which is stale. The operation code is what's actually enforced.

---

## 2. The write path

### 2.1 The operation contract

```csharp
// weasel/src/Weasel.Core/IStorageOperation.cs:5-10
public interface IStorageOperation {
    Type DocumentType { get; }
    OperationRole Role();
    Task PostprocessAsync(DbDataReader reader, IList<Exception> exceptions, CancellationToken token);
}
// weasel/src/Weasel.Storage/IStorageOperation.cs:15-18
public interface IStorageOperation: Core.IStorageOperation {
    void ConfigureCommand(ICommandBuilder builder, IStorageSession session);   // Weasel.Core builder
}
// src/Marten/Internal/Operations/IStorageOperation.cs:12-21
public interface IStorageOperation: Weasel.Storage.IStorageOperation {
    void ConfigureCommand(Weasel.Postgresql.ICommandBuilder builder, IStorageSession session);
    void Weasel.Storage.IStorageOperation.ConfigureCommand(Weasel.Core.ICommandBuilder b, IStorageSession s)
        => ConfigureCommand((ICommandBuilder)b, s);   // DIM bridge
}
```

The current signature is `ConfigureCommand(ICommandBuilder, IStorageSession)`, not `IMartenSession`.
Marker interfaces change how a page reads an operation's results:

- `NoDataReturnedCall` (moved to Weasel.Storage, #4821) means the statement has no result set, and the
  page neither calls its `PostprocessAsync` nor advances past it.
- `AssertsOnCallback` (`src/Marten/Services/NoDataReturnedCall.cs:8`), when combined with
  `NoDataReturnedCall` in position 0, is postprocessed anyway. This is used for the daemon's progression writes.
- `IAssertsRecordsAffected` (`:37-48`) means the operation is checked against its own statement's
  `NpgsqlBatchCommand.RecordsAffected` after the reader is drained.
- `IExceptionTransform` (JasperFx) means the operation can translate a failure of its own statement.

### 2.2 Paging (no parameter-count paging on the write path)

- `UpdateBatch.BuildPages` (`Internal/UpdateBatch.cs:39-78`) makes one page when `ops.Count < UpdateBatchSize`.
  Otherwise it slices into pages of `UpdateBatchSize` ops each.
- `UpdateBatchSize` defaults to **500 operations** (`StoreOptions.cs:900`, property `:767-771`).
- **The 65,535 cap is never checked on writes.** Each operation is its own `NpgsqlBatchCommand`
  (`OperationPage.cs:44-49`), and PostgreSQL's 65,535 limit applies per statement (per Bind message),
  not per batch. An operation passes a whole stream's events as about 7-12 array parameters, however
  many events there are, so the limit is never close.
- The only `MaxParametersPerCommand` in the stack is `Migrator.MaxParametersPerCommand => 60000`
  (`weasel/src/Weasel.Core/Migrator.cs:500-510`, "set below it to leave headroom"). It is used by
  schema introspection and by value-list fragments that read `ICommandBuilder.ParameterCount`
  (weasel#675 / marten#5573, `src/Marten/Internal/CompiledQueries/CompiledQueryPlan.cs:171-182`).
- Daemon batches page the same way. `ProjectionUpdateBatch.appendToPage` starts a new page when
  `_current.Count >= UpdateBatchSize` (`Events/Daemon/Internals/ProjectionUpdateBatch.cs:555-567`), and
  that path uses `OperationPage.Append`, which also writes a trailing `";"` (`OperationPage.cs:57-70`).
- All pages of one `SaveChanges` run in **one transaction on one connection**, sequentially
  (`AutoClosingLifetime.cs:146-196`). A failure in page 3 rolls back pages 1 and 2.

### 2.3 Executing one page (`OperationPage.cs`)

- `Compile()` (`:72-95`) returns the built batch. It also records `_completionIsReadable`, which is true
  only if every `StatementType` is still `Unknown`. The reason, from #5914: Npgsql never resets
  `StatementType`, so on a re-executed batch (a retry) completion can't be trusted. The same fact
  appears in Weasel at `NpgsqlStatementCompletion.cs:6-58`.
- `ApplyCallbacksAsync(reader, exceptions, token)` (`:102-163`):
  ```
  for i in ops:
     if op is NoDataReturnedCall:
         if i==0 && op is AssertsOnCallback: own-RecordsAffected check (#6003) then PostprocessAsync
         continue                      // no NextResult for statements without a result set
     window=(i,i); await op.PostprocessAsync(reader, exceptions)
     window=(i+1, nextResultSetOwner(i)); await reader.NextResultAsync()
  catch e: if tryTransform(e, window) throw transformed; throw
  assertRecordsAffectedAsync(reader)   // drains NextResult, reads BatchCommands[last].RecordsAffected, LOGS (#5502)
  ```
- Each operation records the index of its **last** statement (`_lastStatements`, `:28-31`), because an
  operation such as PatchOperation, DcbTagVersionAssertion or DeleteStreamOperation can call
  `StartNewCommand` itself.
- `DbDataReader.RecordsAffected` is **cumulative** across statements. Only
  `NpgsqlBatchCommand.RecordsAffected` is per statement, and Npgsql fills it lazily as the reader
  advances (`NoDataReturnedCall.cs:13-30`, `OperationPage.cs:317-339`).

### 2.4 Postprocessing: what results come back and how they are checked

Operations add domain failures to the shared `exceptions` list instead of throwing them. After all
pages run, before commit, the lifetime rolls back and rethrows one failure as itself or several as an
`AggregateException` (`AutoClosingLifetime.cs:207-220`, `TransactionalConnection.cs:417-428`).

- Document version check (optimistic, Guid version). The upsert SQL's `WHERE mt_version = ?`
  guard returns a row only when the write happened. No row means `ConcurrencyException`
  (`weasel/src/Weasel.Storage/OptimisticClosedShapeUpsertOperation.cs:42-81`). The new version Guid is
  created in the **operation constructor** (`:39`), so a retry sends the same version.
- Legacy `StorageOperation<T,TId>` checks a returned Guid version or a numeric revision
  (`src/Marten/Internal/Operations/StorageOperation.cs:100-229`). On update with no row it raises
  `NonExistentDocumentException` (`:178-193`).
- Unversioned upsert doesn't postprocess at all (`UnversionedClosedShapeUpsertOperation.cs:41-42`).
- Unique violation becomes `DocumentAlreadyExistsException` when the `PostgresException.TableName` is
  this operation's table (`StorageOperation.cs:231-248`; closed shape delegates to
  `_descriptor.ExceptionTransform`, `ClosedShapeUpsertOperation.cs:129-138`).
- Events: `mt_quick_append_events` returns `long[]`. Element 0 is the stream's final version, and
  elements 1..n are the events' sequences. Postprocess assigns versions counting down from the final
  version, and assigns sequences, which tombstones depend on (`QuickAppendEventsOperationBase.cs:548-602`).
  An empty stream returns early, after `ReadAsync` has consumed the row so the reader stays aligned (#5062).

### 2.5 How event appends land in the same batch

`EventGraph.ProcessEventsAsync` calls `QuickEventAppender.registerOperationsForStreams`
(`Events/QuickEventAppender.cs:25-170`), which queues ops into the session's work tracker. They then
share the document ops' pages, transaction and retry:

- With several streams, `LockStreamsForAppend.QueueIfManyStreams` runs first to take stream row locks
  in a stable order (#6083, `:29-30`).
- `AssertStreamVersion` for `AlwaysEnforceConsistency` streams with no events (`:32-41`).
- Usually one `QuickAppendEventsOperation` per stream (`:107-160`). Its `ConfigureCommand`
  (`EventStorage/Quick/QuickAppendEventsOperation.cs:48-97`) produces:
  `select {schema}.mt_quick_append_events(` (`EventStorage/Dialects/PostgresEventStoreDialect.cs:770`), then
  through a `','` grouped builder: stream id or key, aggregate type, tenant, then the array columns
  `uuid[]` ids, `varchar[]` types, `varchar[]` dotnet types, `jsonb[]` bodies, `bytea[]` bdata, then
  optional causation, correlation, headers and user names, one `varchar[]` per tag type or an `hstore[]`,
  then `expected_version` (NULL when the append is not optimistic), then `)`. **The parameter order must
  match the generated function signature** (`:69-72`).
- The bulk function checks the version server-side **before** any `nextval` (MT003). That closes the
  sequence-gap hazard (#4749 / #4765, `:109-128`).
- `StartStream` still uses `InsertStream` + one `QuickAppendEventWithVersion` per event when
  `AppendMode.Quick`, archived-stream partitioning or strict identity is on (`:76-106`).
- Surplus tags beyond the first of each type become their own tag ops (#5265, `:150-160`).
- SQLSTATE translation on the append op (`QuickAppendEventsOperationBase.cs:38-81`):
  - `MT001` becomes `ArchivedStreamException`.
  - `MT003`, or `23505` on `mt_streams` for a Start, becomes `EventStreamUnexpectedMaxEventIdException`
    (or `ExistingStreamIdCollisionException` for a non-partitioned Start).
  - `23505` on `mt_streams_identity` becomes `ExistingStreamIdCollisionException`.

---

## 3. Batched reads

### 3.1 Handler contract (`src/Marten/Linq/QueryHandlers/IQueryHandler.cs:11-29`)

```csharp
public interface IQueryHandler { void ConfigureCommand(ICommandBuilder builder, IStorageSession session); }
public interface IQueryHandler<T>: IQueryHandler {
    Task<T> HandleAsync(DbDataReader reader, IStorageSession session, CancellationToken token);
    Task<int> StreamJson(Stream stream, DbDataReader reader, CancellationToken token);
}
```

A handler writes SQL into the builder. It may call `StartNewCommand()` itself to add more statements,
and it reads its own result sets in order. **The caller** advances between handlers. A handler with
several statements advances inside its own `HandleAsync`.

### 3.2 Building one batch (`src/Marten/Util/CommandExtensions.cs:14-43`)

`session.BuildCommand(IEnumerable<IQueryHandler>)` uses one `BatchBuilder`, and for each handler calls
`StartNewCommand(); handler.ConfigureCommand(builder, session)`, then `Compile()`.

### 3.3 `IBatchedQuery` (`src/Marten/Services/BatchQuerying/BatchedQuery.cs`)

- Each `Load`, `Query` etc. adds a `BatchQueryItem<T>` that wraps a handler and a
  `TaskCompletionSource<T>(RunContinuationsAsynchronously)` (`BatchQueryItem.cs:12-24`).
- `Execute()` (`:117-139`) calls `executeAsync`:
  1. Await the pending transaction start, which exists if an exclusive fetch is enlisted (`:145-156`).
  2. `EnsureStorageExistsAsync` per document type.
  3. `Parent.BuildCommand(handlers)` and `Parent.ExecuteReaderAsync(batch)`. **This is the only call
     inside the read pipeline** (`:161-171`).
  4. `readItemsAsync` (`:187-211`): item 0 reads, then for each next item `reader.NextResultAsync()`.
     False means `InvalidOperationException("There is no next result to read over.")`.
  5. After the reader closes, `CompleteAsync` runs per item (marten#6133). A handler that needs its
     own follow-up commands runs them then, because a transaction has one connection and a second
     command while a reader is open fails (`:178-184`).
- On any failure, every unread item is completed with the failure, or cancelled when the token was
  cancelled, and the fault is marked observed (#6034, `:128-138`, `BatchQueryItem.cs:55-67`).
- For an exclusive fetch's item, 25P02 or a read timeout becomes `StreamLockedException` (`:213-235`).

### 3.4 Reads with several statements

- **Include** (`Linq/Includes/TemporaryTableStatement.cs:59-70`). The handler emits
  `drop table if exists tmp; StartNewCommand(); create temp table tmp as (<main query>);`, then one
  select per include, then the main select from the temp table. `IncludeQueryHandler.HandleAsync`
  (`IncludeQueryHandler.cs:44-53`) does `foreach includeReader: ReadAsync; NextResultAsync`, then
  `Inner.HandleAsync`. Temp tables work because the whole batch runs on one connection.
- **FetchForWriting** (`Events/Fetching/FetchLivePlan.ForUpdate.cs:52-109`):
  1. `forUpdate` calls `session.BeginTransactionAsync`, which swaps the auto-closing lifetime for a
     sticky `TransactionalConnection` (`QuerySession.Execution.cs:152-171`).
  2. In one `BatchBuilder`: `select version[, is_archived] from mt_streams where id = $1 [and tenant_id = $2] [for update]`
     (`:116-133`), then `StartNewCommand()`, then the events query handler.
  3. `ReadIntoStream` (`:145+`) reads the version row, `NextResultAsync`, then `handler.HandleAsync` for the events.
  4. An inner exception with 25P02, or a message containing `MaybeLockedRowsMessage`, becomes
     `StreamLockedException` (`:95-108`).

---

## 4. Resiliency

### 4.1 The three pipelines and how they are configured (`src/Marten/StoreOptions.cs`)

| Pipeline | Default (`:290-293`) | Used by | Replace / extend |
| --- | --- | --- | --- |
| `ResiliencePipeline` (`:462`) | `AddMartenDefaults()` | every `QuerySession` command and reader (`QuerySession.cs:158`, `QuerySession.Execution.cs:31-59`), `MartenDatabase.Query` (`Storage/MartenDatabase.Execution.cs:44-48`) | `ConfigurePolly` replaces (`:340-346`). `ExtendPolly` puts user strategies first, then Marten's defaults (`:402-408`): "user supplied policies will take precedence". |
| `WriteResiliencePipeline` (`:470`) | `AddMartenWriteDefaults()` | `ExecuteBatchAsync` only (`DocumentSessionBase.SaveChanges.cs:375`) | `ConfigureWritePolly` (`:356-362`) / `ExtendWritePolly` (`:414-420`). **`ConfigurePolly` deliberately does not touch writes** (`:333-337`). |
| `DaemonResiliencePipeline` (`:487`) | `AddMartenDaemonBatchDefaults()` | JasperFx daemon rebuilding a projection batch (`DocumentStore.EventStore.cs:670-671`) | `ConfigureDaemonPolly` (`:384-392`) |

The daemon's event loader gets `ResiliencePipeline.Empty` on purpose
(`DocumentStore.EventStore.cs:642-667`, #5587). It used to get the session pipeline, which nested two
3-retry pipelines, so "one handled failure was executed up to **sixteen** times".

### 4.2 Read default (`src/Marten/Util/ResilientPipelineBuilderExtensions.cs:19-38`)

```csharp
.AddRetry(new() {
    ShouldHandle = new PredicateBuilder()
        .Handle<NpgsqlException>(e => !IsTimeout(e))
        .Handle<MartenCommandException>(e => !IsTimeout(e))
        .Handle<EventLoaderException>(e => !IsTimeout(e)),
    MaxRetryAttempts = 3, Delay = TimeSpan.FromMilliseconds(50), BackoffType = DelayBackoffType.Exponential });
```

- Up to 4 attempts. Delays are 50, 100 and 200 ms, exponential with no jitter (Polly's `UseJitter`
  defaults to false, `Polly.Core.xml` around line 2546).
- `Handle<T>` matches the **outermost** exception type only. `ConcurrentUpdateException`,
  `SessionTransactionUnusableException` and the domain exceptions are therefore never retried on reads.
- Everything else from Npgsql is retried. That includes deterministic SQL errors (42P01 and so on)
  and the whole 08xxx/57Pxx connection class. `read_retry_classification.other_class_57_failures_are_still_retried`
  pins the latter: "a retry gets a fresh connection from AutoClosingLifetime and may well succeed".
- `IsTimeout` (`:69-83`) walks the graph with `WriteRetryClassifier.Flatten`. It is true for
  `PostgresException{SqlState: 57014}` (server `statement_timeout`, or a cancel) and for any
  `TimeoutException` (client `CommandTimeout`, and also pool exhaustion). Timeouts are **not**
  retried, from #5566: a retry "would hold the caller for that long again".

### 4.3 Write default (`ResilientPipelineBuilderExtensions.cs:89-107`)

```csharp
.AddRetry(new RetryStrategyOptions {
    ShouldHandle = args => new ValueTask<bool>(args.Outcome.Exception is { } e && WriteRetryClassifier.IsSafeToRetry(e)),
    MaxRetryAttempts = 3, Delay = TimeSpan.FromMilliseconds(50), BackoffType = DelayBackoffType.Exponential });
```

The attempt count and backoff match the read default. The predicate is `IsSafeToRetry(e) => Classify(e) == Outcome.RolledBack` (`:229`).

### 4.4 `WriteRetryClassifier` (`ResilientPipelineBuilderExtensions.cs:164-332`)

The principle (`:113-126`): "the bar for retrying a write is not 'was this error transient' but 'do we
*know* the previous attempt left nothing behind'".

It is not `NpgsqlException.IsTransient` (`:128-134`). That includes 08xxx, `admin_shutdown`,
`crash_shutdown`, `idle_session_timeout` and `transaction_resolution_unknown`, and "every one of
which means the connection died, possibly with a COMMIT in flight."

Pool exhaustion can't be distinguished from a mid-batch read timeout (`:136-141`). Both are
`NpgsqlException(inner: TimeoutException)`, and the only way to tell them apart would be the message
text, so both are refused.

**Allowlist `s_retryable`** (`:170-198`):

| Class | SQLSTATEs |
| --- | --- |
| 40 | `40P01` deadlock_detected, `40000` transaction_rollback (**not** `40001`) |
| 53 | `53000`, `53100` disk_full, `53200` out_of_memory, `53300` too_many_connections, `53400` configuration_limit_exceeded |
| 55 | `55000` object_not_in_prerequisite_state, `55006` object_in_use, `55P03` lock_not_available |
| 57 | **only** `57P03` cannot_connect_now. The rest of class 57 is excluded because it arrives "as the connection is being torn down, which is exactly when a COMMIT can be in flight". |
| 58 | `58000` system_error, `58030` io_error |

**`s_staleSnapshot`** = { `40001` } (`:205-208`).

**`Classify`** (`:231-297`) walks `Flatten(e)` depth-first: the node itself, then every inner of an
`AggregateException`, otherwise `InnerException` (`:304-326`). For each node:

- A `PostgresException` (this case must come before `NpgsqlException`) sets `sawPostgresError`. A
  `40001` sets `sawStaleSnapshot`. Any SQLSTATE not in the allowlist sets `everyPostgresErrorIsRetryable = false`.
- An `NpgsqlException`, `TimeoutException`, `IOException`, `SocketException` or
  `OperationCanceledException` sets `sawWireFailure`.
- A `MartenCommandException` or `EventLoaderException` sets `sawRetryableMartenFailure`. These arrive
  "when the batch got to the server and came back, and Marten's own result handling then threw …
  ExecuteBatchPagesAsync rolls the transaction back itself there, so the outcome is known".

Then, in priority order:

1. `sawWireFailure` gives **Unknown**: "Any single unknown outcome poisons the batch".
2. `sawStaleSnapshot` gives **StaleSnapshot**: "the whole unit of work was computed from that snapshot".
3. `sawPostgresError` gives **RolledBack** if every PG error is on the allowlist, else **Deterministic**.
4. `sawRetryableMartenFailure` gives **RolledBack**, else **Deterministic**. Deterministic covers the
   domain exceptions Marten raised itself: `ConcurrencyException`, `DocumentAlreadyExistsException`,
   `EventStreamUnexpectedMaxEventIdException`. An empty `AggregateException` is Deterministic as well.

There is a subtlety in how a wrapped error is classified. `MartenCommandException` wrapping a
`PostgresException 40P01` sets both flags and comes out RolledBack. `MartenCommandException` wrapping
`NpgsqlException(TimeoutException)` comes out Unknown
(`write_retry_classification.the_real_cause_is_found_through_martens_own_wrapper`). The classifier has
to look through the wrapper because "The lifetimes call TransformAndThrow before Polly sees anything".

**Why `40001` is not retried but `40P01` is** (`:143-161`, #5528). Marten replays the
**already-computed operations**, not the application code that produced them. A serialization failure
means the snapshot they were computed from is invalid. The replay runs in a new transaction with a new
snapshot, so it **succeeds**, and that "convert[s] a caught conflict into a silent lost update". It was
observed as two Serializable sessions that each loaded a document at 100, then committed 100→500 and
100→350 respectively, and both reported success. 40001 is surfaced as `ConcurrentUpdateException`. A
deadlock aborts because of lock ordering, not because of a rejected snapshot, so replaying it at
ReadCommitted is the textbook fix. A deadlock under Serializable has the same structural flaw as
40001, which the comment calls "left as a known gap". The isolation check in 4.5 closes that gap.

### 4.5 Isolation gate (#5528, `DocumentSessionBase.SaveChanges.cs:283-297, 352-377`)

`retriesAreUnsoundForThisSession()` is true when the isolation level is `RepeatableRead`,
`Serializable` or `Snapshot`. In that case the write pipeline is **skipped entirely**, not just
narrowed: "53xxx/55xxx/57P03/58xxx abort a transaction that already held a snapshot too, so singling
out class 40 would leave the same hole open one error code over." Default ReadCommitted sessions and
the daemon keep their retries.

### 4.6 What one retry attempt re-executes (the delegate boundary)

- **Write attempts.** The delegate is `lifetime.ExecuteBatchPagesAsync(pages, freshList, token, participants)`. Per attempt:
  - Same `OperationPage` objects and **same compiled `NpgsqlBatch`**. `ConfigureCommand` isn't
    called again, so ids, versions, event ids, timestamps and serialized bodies are byte-identical.
  - **New exceptions list** from `PagesExecution.BeginAttempt()` (#5585, `:257-280`). With a shared
    list, attempt 2 of a single repeating failure turned into an `AggregateException`, and the
    classifier saw attempt 1's failure.
  - `AutoClosingLifetime` (the default session) takes a **fresh pooled connection and a fresh
    transaction** each attempt (`AutoClosingLifetime.cs:140-146`).
  - `TransactionalConnection` (sticky, after `BeginTransactionAsync` or `FetchForExclusiveWriting`):
    on failure `rollbackAfterFailureAsync` disposes the transaction and the connection and sets
    `_connection = null` (`TransactionalConnection.cs:170-222`). The next attempt's
    `BeginTransactionAsync`, then `EnsureConnectedAsync`, gets a new connection and transaction
    (`:130-135, 225-258`). Anything the session had already read in the old transaction is gone,
    which is acceptable only at ReadCommitted, hence 4.5.
  - `ITransactionParticipant.BeforeCommitAsync` runs every attempt. `AfterCommitAsync` runs exactly
    once, after the real COMMIT (#5603, `AutoClosingLifetime.cs:232-242`).
  - Postprocess state on operations is re-run. For example, `OptimisticClosedShapeUpsertOperation`
    writes `_versions[_id]` only on success.
- **Read attempts.** The delegate is `lifetime.ExecuteReaderAsync(cmd|batch)`, which opens the reader
  and nothing more. `AutoClosingLifetime` opens a new connection per attempt with
  `CommandBehavior.CloseConnection` (`AutoClosingLifetime.cs:113-135`). Reading results is outside the boundary.

### 4.7 Connection lifetimes and retries

`SessionOptions.buildConnectionLifetime` (`Services/SessionOptions.cs:204-239`):

- **Default** (Marten owns both the connection and the transaction): `AutoClosingLifetime`. It opens
  and closes a connection per operation. `HasSurvivingTransaction = false`, so it has no poisoned state
  (`IConnectionLifetime.cs:92`).
- **Serializable sessions** are only built asynchronously (#5861, `:149-155`). `InitializeAsync` gives
  them a `TransactionalConnection` and begins the transaction immediately (#5586, `:303-327`).
- `SessionOptions.ForTransaction(tx)` gives `ExternalTransaction`. An ambient `TransactionScope` gives
  `AmbientTransactionLifetime`. A caller-supplied connection gives `TransactionalConnection`.
- RLS variants of each run `set_config` in `AfterOpenedAsync` on every open (`:241-267`), so every
  fresh connection a retry takes is configured again.
- **Failure state (#5578/#5583)** (`IConnectionLifetime.cs:94-136`). A lifetime whose transaction
  outlives the call records the first failure. A later 25P02 then becomes
  `SessionTransactionUnusableException(inner = first cause)` instead of a bare 25P02. Marten does not
  roll back a transaction the caller owns.
- **Broken connection (#5577)** (`TransactionalConnection.cs:272-313`). Npgsql reports a broken
  connection as `State == Closed`, and only `FullState` has the `Broken` flag. A plain reopen gets a
  *different* backend, and Npgsql accepts the stale `NpgsqlTransaction` "without complaint": the
  command runs outside any transaction, "and a Serializable session quietly starts answering from a
  newer snapshot". So:
  - Broken with no transaction: replace the connection.
  - Broken with a transaction open: `SessionTransactionUnusableException`.
  - Broken caller-supplied connection: refuse to substitute one.
- **Rollback must not replace the cause (#5688 / #6074)** (`LifetimeCleanup.cs:11-41`). Rollback uses
  `CancellationToken.None`, because "Npgsql answers an already-cancelled token by throwing without
  sending ROLLBACK", which left the transaction idle in transaction and holding the stream row lock.
  A failed rollback, for example `ObjectDisposedException` after a broken connection, is logged and swallowed.
- **Commit with a cancelled token** (`TransactionalConnection.cs:137-162, 430-449`). It cleans up with
  `CancellationToken.None` once the work is committed, so the caller isn't sent off to write
  tombstones over sequences that are already taken.
- **Unverified edge, worth a spike test.** With `ExternalTransaction` when Marten does *not* own the
  transaction (`ExternalTransaction.cs:179-205`), a retryable 40P01 is not rolled back. The write
  pipeline retries, attempt 2 hits 25P02, and `noteTransactionFailure` throws
  `SessionTransactionUnusableException` whose `InnerException` is the original 40P01.
  `WriteRetryClassifier.Flatten` walks into that inner and classifies RolledBack again. I expect three
  wasted fast attempts that end in `SessionTransactionUnusableException`. This is inferred from the
  code; I did not see a test that pins it.

### 4.8 Calling Polly without a closure per call

- Every call uses `ResiliencePipeline.ExecuteAsync<TResult, TState>(Func<TState, CancellationToken, ValueTask<TResult>>, TState, CancellationToken)`
  (or the non-generic `ValueTask` version for writes) with a **`static` lambda**. The compiler caches
  the delegate in a static field, so no closure and no delegate are allocated per call:
  - `QuerySession.Execution.cs:34`: `static (e, t) => new ValueTask<int>(e.Lifetime.ExecuteAsync(e.Command, t))` with state `new CommandExecution(command, _connection)`
  - `:40`, `:56-58`: reader and batch variants with `CommandExecution` / `BatchExecution` (`record` classes, `:29, :49`)
  - `DocumentSessionBase.SaveChanges.cs:375-376`: `static (e, t) => new ValueTask(e.Connection.ExecuteBatchPagesAsync(e.Pages, e.BeginAttempt(), t, e.Participants))` with state `PagesExecution`
  - `MartenDatabase.Execution.cs:46-47`: `ExecuteAsync<T, SingleQuery<T>>(static (query, t) => new ValueTask<T>(query.ExecuteAsync(t)), new SingleQuery<T>(handler, this), ...)`
- What is still allocated per call: one small state record, and `.AsTask()` on the returned `ValueTask`
  (`QuerySession.Execution.cs:34, 40, 58`).
- **Marten doesn't pool `ResilienceContext` itself, and it doesn't use `Outcome<T>` or `ExecuteOutcomeAsync`.**
  The state overloads take the context from Polly's `ResilienceContextPool.Shared` internally.
  `Polly.Core.xml` (8.6.5) says a context is "created manually or automatically when the user calls the
  various extensions … After every execution the context should be discarded and returned to the pool."
  The only place Marten touches `Outcome` is `args.Outcome.Exception` in the write predicate.
- The write `ShouldHandle` returns `new ValueTask<bool>(bool)`, a struct, so it doesn't allocate (`:99-100`).

### 4.9 Daemon batch policy (for completeness)

`MartenResiliencePipelineBuilderExtensions.AddMartenDaemonBatchDefaults` (`src/Marten/MartenResiliencePipelineBuilderExtensions.cs:40-61`):

- Retries when `TransientFailures.IsTransient(e) && !ProjectionExceptions.IsSystemicDatabaseFailure(e)`.
- 3 retries, 250 ms exponential, **with jitter**. It retries timeouts. Retrying here is safe because
  "nothing has been written when the build fails, and the batch is sliced again from the same events"
  (`StoreOptions.cs:378-381`).
- `TransientFailures` (`jasperfx/src/JasperFx.Events/Daemon/TransientFailures.cs:47-138`) treats all
  of these as transient: `DbException.IsTransient`, SQLSTATE 57014, `TimeoutException`,
  `SocketException`, non-filesystem `IOException`, and `ObjectDisposedException` for
  `System.Net.Sockets.*` / `System.Net.Security.*`. It walks the graph to a depth of 32.

---

## 5. Exception translation

- **Registry.** JasperFx `ExceptionTransforms` / `IExceptionTransform.TryTransform(original, out transformed)`
  (`jasperfx/src/JasperFx/Core/Exceptions/IExceptionTransform.cs:11-86`). `TransformAndThrow` throws
  the first transform's result, otherwise `ExceptionDispatchInfo.Capture(ex).Throw()` (`:164-175`).
- **Marten built-ins**, in registration order (`src/Marten/Exceptions/MartenExceptionTransformer.cs:19-41`):
  `EventStreamUnexpectedMaxEventIdExceptionTransform`, `MartenCommandNotSupportedExceptionTransform`,
  `UtcDateTimeUsageExceptionTransform`, `DateTimeUsageExceptionTransform`, `InvalidConnectionStreamExceptionTransform`,
  then `PostgresException 40001` to `ConcurrentUpdateException`, `PostgresException ErrorCode 42704` to
  `MissingGinExtensionException`, and finally **any `NpgsqlException` to `MartenCommandException(command, e)`**.
- **Order (#5682, `:45-61`).** The failing operation's own transforms come first, then the
  application's (`StoreOptions.Advanced.ExceptionTransforms`), then Marten's built-ins. The built-ins
  go last because the catch-all `NpgsqlException` wrap "would swallow anything the application wanted to see".
- **Attribution (#5914, `OperationPage.cs:165-315`).** Npgsql 10.0.3+ leaves `BatchCommand` null for
  a statement other than the first (measured), so Marten works out which statement failed from the
  reader's position:
  - An error while opening the reader belongs to ops `0..first op with a result set`.
  - An error in `PostprocessAsync(i)` belongs to op i.
  - An error in `NextResultAsync` after op i belongs to ops `i+1..next result-set owner`.
  - Within a run of `NoDataReturnedCall` ops, on a first execution, the first statement whose
    `StatementType == Unknown` (and whose text isn't empty) is the one that failed.
  The exception is marked in `e.Data["Marten.OperationPage.Attributed"]`. After that,
  `TransformsFor` offers it to **no other** operation (`:310-315`).
- **The SQL rides along on the exception.** `RecordNpgsqlBatch` puts the batch in
  `ex.Data["NpgsqlBatch"]`, and the first writer wins (`MartenExceptionTransformer.cs:106-118`).
  `MartenCommandException` renders at most 5 statements when it can't tell which one failed
  (`MartenCommandException.cs:18-23`).
- **Where this happens relative to retry.** Translation happens **inside** the Polly delegate:
  - On the write path, `transformAndThrow(pages, e)` runs in every lifetime's `ExecuteBatchPagesAsync`
    catch (`AutoClosingLifetime.cs:204`, `TransactionalConnection.cs:414`, `ExternalTransaction.cs:204`).
  - On reads, `handleCommandException` runs in the lifetimes (`IConnectionLifetime.cs:138-150`).
  So both predicates see **Marten's** exceptions (`MartenCommandException`, `ConcurrentUpdateException`,
  `DocumentAlreadyExistsException`...). The write classifier is graph-walking for that reason, and the
  read predicate lists `MartenCommandException` alongside `NpgsqlException` for the same reason.
  `ExecuteBatchAsync` then runs `InOrder(...)` once more, outside the pipeline
  (`DocumentSessionBase.SaveChanges.cs:390-395`), but anything already translated passes through it.
- **Asymmetry I noticed.** `AutoClosingLifetime.ExecuteReaderAsync(NpgsqlBatch)` closes the connection
  and rethrows **without** `handleCommandException` (`AutoClosingLifetime.cs:130-134`).
  `TransactionalConnection` does translate (`TransactionalConnection.cs:386-391`). So on the default
  lifetime, batched reads hand raw `NpgsqlException` / `PostgresException` to the read predicate and
  to the caller.

---

## 6. Hard-won comments, by issue

| Issue | What it says | Where |
| --- | --- | --- |
| #5262 | A batch timeout used to be replayed in full, appends included, and it left `mt_streams.version` ahead of the event count ("on the worst one by 216"). The fix split the read and write pipelines and made pooled rentals live as long as the unit of work. | `ResilientPipelineBuilderExtensions.cs:110-163`; `QuickAppendEventsOperationBase.cs:108-112`; `SaveChanges.cs:352-355, 413-417`; `CoreTests/Bugs/Bug_5262_*.cs` |
| #5528 | Retrying 40001 turned conflicts into silent lost updates. Retries are skipped from RepeatableRead up. | `ResilientPipelineBuilderExtensions.cs:143-161`; `SaveChanges.cs:283-297, 356-366` |
| #5566 | Timeouts are not retried ("four-timeouts-instead-of-one"). 57014 counts as a timeout too. | `ResilientPipelineBuilderExtensions.cs:23-24, 40-68` |
| #5585 | The exceptions list must be fresh per attempt. | `SaveChanges.cs:257-280` |
| #5587 | Nested pipelines gave up to 16 executions. The daemon loader gets `Empty`. | `DocumentStore.EventStore.cs:642-667`; `MartenResiliencePipelineBuilderExtensions.cs:35-37` |
| #5577 | `FullState == Broken`: a reopen lands on a new backend, and the stale transaction is silently accepted. | `TransactionalConnection.cs:272-313` |
| #5578 / #5583 | Report the first failure, not the bare 25P02 after it. Never roll back a caller-owned transaction. | `IConnectionLifetime.cs:94-136`; `Exceptions/SessionTransactionUnusableException.cs` |
| #5586 | A serializable session begins its transaction eagerly. | `SessionOptions.cs:309-314` |
| #5603 | `BeforeCommitAsync` runs inside the retried block, possibly more than once. `AfterCommitAsync` runs only after the durable commit. | `AutoClosingLifetime.cs:232-234`; `TransactionalConnection.cs:451-453` |
| #5688 / #6074 | Roll back with `CancellationToken.None`. A failed rollback must not replace the cause. Tombstones are never awaited. | `TransactionalConnection.cs:164-222`; `LifetimeCleanup.cs:11-41`; `SaveChanges.cs:452-463` |
| #5881 | Give the connection back if setup or `BeginTransaction` fails before ownership transfers. | `AutoClosingLifetime.cs:250-290`; `TransactionalConnection.cs:249-256` |
| #5914 | Attribute a batch error to the operation whose statement raised it. Npgsql gives no `BatchCommand`. `StatementType` is stale on re-execution. | `OperationPage.cs:74-92, 165-315`; `weasel/src/Weasel.Postgresql/NpgsqlStatementCompletion.cs` |
| #5502 / #6003 | `RecordsAffected` is cumulative. Check each statement's own count after draining. It is logged, not thrown, until a major release. | `NoDataReturnedCall.cs:10-48`; `OperationPage.cs:125-134, 317-409` |
| #5569 | `ArrayPool` hands back dirty slots. Zero them on rent, or stale tag strings reach the server. | `PooledList.cs:41-50`; `QuickAppendEventsOperationBase.cs:491-498` |
| #5731 | One pooled buffer for binary payloads. Slice only after every write finishes, and release only after the unit of work. | `QuickAppendEventsOperationBase.cs:299-311` |
| #4749 / #4765 | `nextval` isn't transactional. Checking the version server-side before `nextval` avoids permanent sequence gaps that stall the daemon's high-water mark. | `QuickEventAppender.cs:109-128` |
| #5062 | An empty append still has to consume its row to keep the reader aligned. | `QuickAppendEventsOperationBase.cs:552-561` |
| #6034 / #6133 | Every batch item finishes on failure. Follow-up commands wait until the reader is closed, because there is one connection per transaction. | `BatchedQuery.cs:128-138, 178-184` |
| #5269 | Command-timeout resolution: session, then explicit store, then the tenant database's connection string, then the default of 5 s. | `SessionOptions.cs:59-66`; `StoreOptions.cs:52, 909-929` |
| #6083 | Lock stream rows in a stable order before a multi-stream append. | `QuickEventAppender.cs:29-30` |
| weasel#526 | Pin the batch command before writing parameterless SQL, or `StartNewCommand` drops it. | `BatchBuilder.cs:177-180` |
| weasel#556 / #558 | Precomputed parameter names. | `ParameterNames.cs`; `Weasel.Benchmarks/BatchBuilderBenchmarks.cs` |
| weasel#675 / marten#5573 | Per-command `ParameterCount` against a 60000 budget. | `ICommandBuilder.cs:32-79`; `CompiledQueryPlan.cs:171-182` |
| weasel#682 / #616 | A new interface member needs a DIM, or already-compiled implementers fail with `TypeLoadException`. | `ICommandBuilder.cs:58-70` |

Weasel also ships `Weasel.Storage.OperationBatchExecutor` (`weasel/src/Weasel.Storage/OperationBatchExecutor.cs`),
a dialect-neutral version of `OperationPage` with a surplus-result-set guard and a listener. **Marten
doesn't use it.** A grep of `src/Marten` finds no reference, while Polecat does. Its remarks on draining
the reader are useful background for a JVM driver: SQL Server and SQLite swallow later-statement errors
unless the reader is drained, and Npgsql throws them on dispose.

---

## 7. Tests to port first

All are under `marten/src/` unless they start with `weasel/`.

**Classification (pure, no database: port these first):**
- `CoreTests/write_retry_classification.cs` (`write_retry_classification`): the theory tables for
  retryable, Npgsql-transient-but-unknown, deterministic and stale-snapshot states, plus aggregate
  poisoning, the wrapper walk, pool exhaustion vs read timeout, and raw IO.
- `CoreTests/read_retry_classification.cs` (`read_retry_classification`): attempts are 1 for timeouts
  (client, server 57014, wrapped, inside an aggregate) and 4 otherwise.
- `CoreTests/Bug_5585_write_retry_exception_list.cs`: a fresh list per attempt.

**Write path and retry, integration:**
- `CoreTests/retry_mechanism.cs`: an op that throws `MartenCommandException` in `PostprocessAsync` once is
  replayed. `ConfigureCommand` runs once and postprocess twice.
- `CoreTests/Bugs/Bug_5262_partial_commit_on_batch_timeout.cs`: a batch timeout rolls everything back and runs once.
- `CoreTests/Bugs/Bug_5262_retry_loses_events.cs`: a retried batch still writes its events, so the pooled
  buffers are still alive.
- `weasel/src/Weasel.Postgresql.Tests/Storage/pooled_event_bdata_survives_a_retry.cs`:
  `a_retried_batch_still_writes_every_binary_payload` and
  `returning_the_buffers_before_the_retry_writes_another_payload_s_bytes`.
- `CoreTests/odds_and_ends_5528_5535_5536.cs` (`write_retries_are_skipped_at_high_isolation`).
- `DocumentDbTests/SessionMechanics/serializable_transactions.cs`, `CoreTests/Bug_5586_async_serializable_sessions.cs`.
- `CoreTests/Bug_5603_after_commit_transaction_participant_hook.cs`.
- `CoreTests/Bug_5587_daemon_loader_retry_budget.cs`.

**Lifetimes and failure state:**
- `CoreTests/Bugs/Bug_5577_sticky_lifetime_has_no_failure_state.cs`: `pg_terminate_backend` mid-session, and a
  timeout must not leave bare 25P02 answers.
- `CoreTests/Bug_5583_caller_owned_transaction_failure_state.cs`.
- `CoreTests/Bugs/Bug_6074_a_broken_connection_is_not_reported_as_a_disposed_transaction.cs`.
- `EventSourcingTests/Bugs/Bug_5688_cancelled_save_leaves_transaction_open.cs`.
- `CoreTests/Bug_5881_begin_transaction_cancellation_leak.cs`.

**Exception attribution:**
- `CoreTests/Bugs/Bug_5914_each_operation_translates_its_own_statement.cs`. This includes
  `a_re_executed_batch_does_not_trust_completion_left_over_from_its_last_run`.
- `EventSourcingTests/Bugs/Bug_5914_batch_exception_attribution.cs`.
- `weasel/src/Weasel.Postgresql.Tests/Storage/operation_batch_executor_against_postgresql.cs`.
- `CoreTests/application_exception_transforms.cs`: the order is operation, then application, then Marten.
- `DocumentDbTests/Concurrency/optimistic_concurrency.cs`, `numeric_revisioning.cs`, `EventSourcingTests/Bugs/concurrent_start_stream_collision.cs`.

**Per-statement results:**
- `DaemonTests/Internals/Bug_5502_per_statement_progression_check.cs`.
- `EventSourcingTests/Dcb/Bug_5569_quick_append_sends_stale_pooled_tag_values.cs`, `TenantPartitionedEventsTests/Regressions/Bug_5062_empty_quick_append.cs`,
  `EventSourcingTests/Bugs/Bug_5539_quick_append_with_zero_events.cs`, `EventSourcingTests/QuickAppend/quick_append_end_to_end.cs`.

**Batch builder and batched reads:**
- `weasel/src/Weasel.Postgresql.Tests/BatchBuilderTests.cs` (`can_use_the_batcher`, `parameterless_sql_is_not_discarded_by_the_next_command`).
- `DocumentDbTests/Reading/BatchedQuerying/batched_querying_acceptance_Tests.cs`, `DocumentDbTests/Bugs/Bug_6034_batch_items_after_a_failed_execute.cs`.
- `EventSourcingTests/FetchForWriting/batched_exclusive_fetch_holds_the_stream_lock.cs`, `…_reports_a_locked_stream.cs`, `…_followups.cs`, `batched_natural_key_fetch_inside_a_transaction.cs`.
- `LinqTests/Includes/end_to_end_query_with_include.cs`.

---

## What a JVM spike must reproduce (each one a testable statement)

**Building commands**
1. A builder writes positional `$N` placeholders, where N is the parameter's 1-based index **within
   its own statement**. `startNewCommand()` resets N to 1.
2. Every operation in a unit of work is its own statement in one pipelined batch (JDBC batch or
   pgjdbc pipelining). Parameterless SQL written before any parameter is not lost when the next
   statement starts (weasel#526).
3. Binding a typed value (UUID, long, `IList<T>` arrays) doesn't box or copy into an intermediate
   `Object[]` on the hot path. Parameter types are explicit. The spike should measure allocations per
   `saveChanges` against a baseline.
4. Array parameters bind exactly `count` elements from a pooled, larger backing array, and every
   unassigned slot reaches the server as NULL, never as a leftover value (#5569).

**Write path**
5. `saveChanges` with fewer than `updateBatchSize` (500) operations sends one batch. With more, it
   sends pages of 500, and every page runs in one transaction on one connection. A failure in a later
   page rolls back the earlier ones.
6. An event append for a stream is one `select mt_quick_append_events(...)` statement with array
   parameters, in the same batch and transaction as the document writes. Its `long[]` result sets
   each event's version (counting down from element 0) and sequence (elements 1..n).
7. Postprocessing reads result sets strictly in statement order, skips statements that return no
   rows without advancing, and collects domain failures (version mismatch, not found) into a list.
   When the list is non-empty: one entry means roll back and throw it, more than one means roll back
   and throw an aggregate. Either way the transaction never commits.
8. Each operation's affected-row check uses its own statement's count, never a cumulative one (#5502).

**Retry semantics**
9. A write retry re-executes the **same built batch**, with no rebuild, so ids, versions and payloads
   are identical. It runs on a **new connection and a new transaction**, and gets a **new failure
   list** each attempt (#5585).
10. Pooled parameter buffers survive every attempt, and are released exactly once after the unit of
    work ends, whether it succeeded or failed (#5262/#5731).
11. Write classifier, given the exception graph walked through causes and aggregate members:
    - Retry only when every server error in the graph is one of 40P01, 40000, 53000, 53100, 53200,
      53300, 53400, 55000, 55006, 55P03, 57P03, 58000, 58030, and no wire-level failure is present.
    - Also retry a Marten-side postprocess failure (`MartenCommandException` or `EventLoaderException`)
      with no server or wire error in the graph.
    - Never retry 40001. Never retry a timeout, IO or socket error, pool exhaustion, cancellation, or
      a bare driver exception. Never retry 08xxx, 57P01, 57P02 or 57014, or any SQLSTATE outside the list.
    - Never retry domain exceptions.
    - One unknown or one stale-snapshot member poisons a whole aggregate. An empty aggregate is not retried.
12. At RepeatableRead, Serializable or Snapshot, a write is attempted exactly once.
13. Read classifier: retry any driver failure up to 3 times (4 attempts) at 50/100/200 ms, unless
    anything in the graph is a `TimeoutException` or SQLSTATE 57014. Never retry a Marten domain exception.
14. A read retry covers only opening the cursor. A failure while reading rows is not retried.
15. Before-commit participants may run once per attempt. After-commit participants run exactly once,
    after the durable COMMIT (#5603).
16. Invoking the pipeline allocates no closure. State is passed explicitly, for example a `suspend fun`
    taking a state object, or a static function reference.

**Lifetimes and failure state**
17. After a failure inside a session-held transaction, the next command that gets 25P02 surfaces
    `SessionTransactionUnusableException` with the first failure as its cause (#5578/#5583).
18. A broken connection is never silently reopened while a transaction is open. A JDBC
    `isValid`/closed check is not enough to decide that; the equivalent of `FullState.Broken` must be
    detected (#5577).
19. Rollback after a failure ignores the caller's cancellation, and a failed rollback never replaces
    the original exception (#5688/#6074).
20. A caller-owned transaction is never rolled back by the library.

**Exception translation**
21. Translation runs inside the retried block. The order is: the failing operation's own transform,
    then the application's transforms, then the built-ins. The catch-all "driver exception becomes
    command exception" is last.
22. An error is offered only to the operation(s) whose statement could have raised it, found from the
    cursor's position and, on a first execution, the first incomplete statement. Once attributed it is
    offered to no other operation (#5914). On a re-executed batch, completion state left over from the
    last run is not trusted.
23. The failing SQL travels with the exception, first writer wins, and at most 5 statements are rendered.

**Batched reads**
24. N batched queries produce one round trip. Results are read in order, one `nextResult` between
    items. A missing result set is an error. On failure every unread item completes exceptionally, or
    as cancelled when the token was cancelled (#6034).
25. Include uses a temp table created and read in the same batch on one connection. FetchForWriting
    sends `select version … [for update]` and the events query as one batch, and a lock wait surfaces
    as `StreamLockedException`.
26. A batched item that needs more commands runs them only after the batch's cursor is closed (#6133).
