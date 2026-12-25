# Marten port, issues #33 and #34: notes for the next reader

What [SESSIONS.md](SESSIONS.md) and [DOCUMENTS.md](DOCUMENTS.md) do not say: where the next document work plugs
in, and what cost time. The Marten paths are relative to Marten's `src/Marten`.

## Where things are

| Kotlin (`marten/src/main/kotlin/net/jasperfx/marten`) | Marten |
| --- | --- |
| `DocumentMapping.kt` (`DocumentMapping`, its builder, `InvalidDocumentException`) | `Schema/DocumentMapping.cs` |
| `storage/DocumentIdentity.kt` (`resolve`, `idOf`, `columnValue`) | JasperFx `DocumentIdentity.FindIdMember`, `ValueTypeIdGeneration` |
| `storage/DocumentTables.kt` (`tableFor(mapping)`, the column names) | `Storage/DocumentTable.cs` |
| `storage/MappedDocumentStorage.kt` (`DocumentFeature`, `loadSql`, `loadManySql`, `upsertSql`, the inner `Upsert`) | `Schema/DocumentSchema.cs`, `Internal/ClosedShape/DocumentStorageDescriptorBuilder.cs` |
| `storage/DocumentStorage.kt` (the seam, `DocumentStorageRegistry`) | `Internal/Storage/IDocumentStorage.cs`, `Internal/ProviderGraph.cs` |
| `storage/MartenDatabase.kt` (`addDocument`, `buildFeatureSchemas`) | `Storage/MartenDatabase.cs`, `StorageFeatures.cs` |
| `sessions/SessionImpl.kt` (`storeDocument(document, revision)`, internal) | `Internal/Sessions/DocumentSessionBase.cs` |
| `sessions/SessionLifetimes.kt` | `Internal/Sessions/*Lifetime.cs` |

## For the public `store`, `insert`, `update` and `delete`

- Marten 10's other writes are statements too (`BuildInsertSql`, `BuildUpdateSql`, `BuildOverwriteSql`):
  - insert: `insert … on conflict (<key>) do nothing returning …`; no row back means the document exists;
  - update: `update … set … where id = ? [and tenant_id = ?] [guard] returning …`; no row means missing or stale;
  - overwrite: the upsert without the trailing revision filter.
- **The upsert's bind order** is `[tenant_id,] id, data, mt_dotnet_type`, then `mt_version`: one UUID, or the
  revision six times under numeric revisions (two in VALUES, two in SET, two in the guard). A new metadata column
  goes into the column list, the VALUES and the SET in `buildUpsert()` and gets its bind at the same place in
  `Upsert.configureCommand`.
- **No statement returns rows today;** the affected-row count decides. Writing a revision back onto a document
  needs `returning mt_version`: the operation then answers `returnsRows = true` and reads the row in `postprocess`.
- **`load` selects `d.data` only.** Marten's select order is id, data, the document type where there is one, the
  version, then the rest (`DocumentTable.SelectColumns`).
- **Assigning an id** does not exist: `DocumentIdentity.idOf` refuses a null. Records are immutable, so how a
  generated id reaches the document is the open design point.
- `DocumentOperation` already reports inserted, updated and deleted documents to the change set and puts the stored
  instance in the identity map before the save. `session.concurrencyChecks` is carried and read by nothing yet.
- Listener callbacks for a document being loaded or added are not there yet.
- A Kotlin `@JvmInline value class` id is erased to its underlying type in the document's field. If a session should
  take the boxed value class, normalize the id before the identity map is asked.
- The dead letter events' table is still `DocumentTables.guidIdTable`, not a mapping.
- Inline aggregation can pass the stream's version as the revision through `upsert(document, tenantId, revision)`
  until `UseVersionFromMatchingStream` exists.

## For the event append

- `QuickAppendEvents` (`Operations.kt`) called the store's own `mt_quick_append_events` with the session's tenant
  and metadata. It was the spike's: Guid stream ids only, no stream type, no .NET type name, no tags, one
  metadata value for the whole call, timestamps passed as epoch milliseconds and converted on the server. Deleted
  with #43; the store's append is `session.events`.
- MT003 and the two unique violations are mapped to `EventStreamUnexpectedMaxEventIdException`. Marten maps the
  streams' primary-key collision to `ExistingStreamIdCollisionException`: a choice left for the maintainer.
- `spike-schema.sql` served weasel's own tests only, and only by name: one class loaded it and used none of its
  tables. Deleted with #43.
- The aggregate identity map (`useIdentityMapForAggregates`) is on the session and tested there; fetch-for-writing
  should use it.

## The interop harness and documents

- `Shapes.Baseline` (.NET) registers `InteropUser`, `InteropLedger` (numeric revisions), `InteropNote` (conjoined,
  string id), `InteropTenantLedger` (both) and, since #36, `InteropCoupon` (a strong-typed id) and
  `InteropDailyTotal` (a day id) in every shape; `JvmStoreSchema.optionsFor` maps the same six types. A new
  document shape goes in both places, or schema parity fails on every shape.
- The console commands are `write-documents` and `read-documents` (#34), and `document-calls` and `read-calls`
  (#36: `Insert`, `Update`, `Delete` and `Store`, each call in a commit of its own, a refusal reported by its type).
- Marten 10.6.0's `MetadataForAsync` answered with another tenant's row for an id two conjoined tenants hold
  (JasperFx/marten#6417). The harness is on Marten 10.7.0 since #36, where it is fixed, and asserts the right row.

## Things that cost time

- **The SQL gate reads tests too.** It flags a quoted template in an SQL-looking string, a string concatenated next
  to one (a hand-built JSON literal beside an `insert`), and `.append(<non-literal>)`, including
  `.append(if (a) "x" else "y")`. Write the if/else as two statements with literal appends, and build JSON with the
  store's serializer.
- `queueSqlCommand(sql, null)` binds a null without a type: write `?::text` (or the right type) in the SQL.
- **Wire counts.** A wire-count test needs a DataSource that hands out one connection and does not ask the driver
  for the isolation level on close (that sends `SHOW TRANSACTION ISOLATION LEVEL`, one more Sync). A store's first
  command pays its startup and storage checks, so counts are taken after a warm-up command.
- **A store built in a test's initializer must not touch the database.** `store.documents.find(type)` reads the
  registry; `storageFor(type)` checks the schema.
- `PipelineStore.reset()` runs in `@BeforeAll` of any class on the store of the pipeline's and the executor's tests.
  Until #43 that store was `SpikeStore`, in `public`, where weasel's `Db.resetSchema()` put the spike's six-argument
  `mt_quick_append_events` back; the store is in the schema `command_pipeline` now, which nothing else writes.
- `DbObjectName.sql` is a field; `qualifiedName` concatenates on every read. Do not append it per command.
- Marten's test fixtures reach the module's internals through `associateWith` in `marten/build.gradle.kts`.
- JMH: `EndToEndBenchmark`'s hand-written write floors bound the spike append's parameters by position; they went
  with the spike (#43), and their numbers are in spike 1's findings.
- The allocation profile commands in `CLAUDE.md` need a path to async-profiler.

## Since this note: test support (#35)

The session and document-storage tests now run on `marten-test` (`TEST_SUPPORT.md`). `SessionTestStore` is gone:
each session test class extends `StoreContext<ItsFixture>`, and the fixtures (`SessionsFixture` in
`SessionTesting.kt`) drop and create their schema once per run, when the store is first used. `MartenExtension`
builds a fixture's store before the class's first test, so a test may look at the database before it touches the
store. `StoreTesting.dropSchema` is `TestSchemas.drop`, and the wire counter of these tests is
`net.jasperfx.marten.test.WireCounter` (`roundTrips()`, `messages()`), not weasel's.

## For a patch by a where clause, and element predicates (#39 left them for `query-where-order`)

- **Where the patch is.** `storage/DocumentPatch.kt`: `PatchActions` builds Marten's patch items (one JSON object
  per action, the `type` and keys of `Patching/PatchOperation.cs`) and knows nothing of the row; the inner `Patch` of
  `MappedDocumentStorage` is the statement. `buildPatch` writes Marten's `update … set data = mt_jsonb_patch(…)`
  with the metadata columns Marten marks `ShouldUpdatePartials`, then ` where d.id = ?` and the filters of Marten's
  `FilterDocuments` (tenant, `mt_deleted = False`, the sub-class aliases).
- **A where clause** replaces only `d.id = ?`: `PatchActions` and the SET list stay. Marten's `PatchExpression` has
  the same two constructors (an `ISqlFragment` or a filter expression).
- **An element predicate** is one more key on the patch item: Marten adds `"expression"`, a jsonpath built from the
  predicate (`PatchOperation` and `mt_jsonb_patch.sql`, the `append_if_not_exists`, `insert_if_not_exists` and
  `remove` branches).
- **Member paths** are `StoreSerializer.memberPath(type, path)`: declared names to stored names through Jackson's
  bean description, cached per type. The query model needs the same resolution; it is internal and returns the
  stored path, the kind of the member and its type name.
- **Duplicated fields.** Marten follows a patch with a second statement that refreshes them (marten#5295). It
  belongs with the duplicated fields themselves.
- **What cost time.** `jsonb_set` writes only the last part of a path (a `set` below a null parent is silent), and
  `mt_jsonb_move` / `mt_jsonb_copy` answer SQL null for an absent source, which fails the row on `data`'s not-null.
  A weasel `OperationPage` cannot hold an operation that writes no statement, so an empty patch is taken out of the
  unit of work in `saveChanges()`, after the before-save listeners.
