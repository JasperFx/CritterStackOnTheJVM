# Critter Stack on the JVM

Exploratory port of the Critter Stack's storage layer (Marten, with the parts of JasperFx.Events and Weasel it needs) to Kotlin on the JVM, on PostgreSQL. The modules take the .NET names (`jasperfx`, `weasel`, `marten`, later `wolverine`; issue #17). Today the code is a set of spikes; see `docs/`.

## Project direction (Jeremy, 2026-12-21)

These are the owner's initial thoughts. Treat them as the brief, and ask before working against one.

- **Name:** no strong opinion yet. Candidates considered: "Stoat" (reuses existing graphics), "JMarten" (disliked). This is the project's name; the module and package names are settled (next bullet).
- **Naming (decided, [#17](https://github.com/JasperFx/CritterStackOnTheJVM/issues/17), Jeremy 2026-12-21):** the
  JVM libraries take the .NET names: "Go with net.jasperfx and net.jasperfx.marten packages", "Name core "jasperfx"
  like .NET", and "Let's only use "marten" for the library that contains the event store and document db
  functionality". This replaced the provisional `CritterStack.*` naming that #2 introduced.
  - **Maven group id** `net.jasperfx`; every package sits under `net.jasperfx` (no `critterstack.*` packages remain).
  - **Modules:** the Gradle root project is `jasperfx-jvm`; `jasperfx` (`net.jasperfx.events`,
    `net.jasperfx.projections`) with `jasperfx-kotlin` and `jasperfx-ksp`; `weasel` (`net.jasperfx.weasel`); `marten`
    (`net.jasperfx.marten`), the event store and document database only; the framework integrations are
    `critterstack-*` (`critterstack-spring` and `critterstack-spring-modulith`, #11, `critterstack-spring-boot-autoconfigure` and `critterstack-spring-boot-starter`, #12, `critterstack-spring-boot-starter-modulith`, #13, and `critterstack-micrometer`, #15, today); the CritterWatch agent is `wolverine-critterwatch` and the
    minimal Wolverine `wolverine`. The full table is under "Layout" below.
  - **Kept:** Spring Boot properties stay `critterstack.*` ("Keep critterstack.*"), and metric names stay `marten.*`.
  - **Before the first publish:** verify the `net.jasperfx` namespace on Maven Central (a DNS TXT record on
    `jasperfx.net`).
  - The repository is still CritterStackOnTheJVM, and the Docker Compose project name still follows the checkout folder.
- **Language:** Kotlin. Concern: intended Wolverine-style capabilities could cut off usage from plain Java. Every public API needs a usable Java path. Kotlin-only mechanisms (`inline`/`reified`, `suspend`, compiler plugins, property-reference DSLs) must not be the only way in.
- **Projections:** shrink to `Evolve()` / `EvolveAsync()` signatures only. How far to go depends on what Kotlin's source generation (KSP) can actually do. No convention-discovered `Apply`/`Create`/`ShouldDelete` methods.
- **JSON serialization is not pluggable.**
- **No automatic dirty checking.**
- **Wire interoperability with CritterWatch is a big deal.** A JVM service must be monitorable and operable by CritterWatch like a .NET Critter Stack service.
- **Database naming and schema design are exactly Marten's**, for easier convergence later: same table, column, function and index names and layouts.
- **Outbox: not in the initial phase.** When it comes, design it completely on Wolverine's outbox, with a **single commit just like Wolverine**: outbox rows ride the same composite as the events and documents. *Also* support integration with namastack-outbox and Spring Modulith as options. Background: `docs/research/outbox-mechanics/`.
- **Port the tests and the implementation.** At every point, adapt Marten, Weasel, JasperFx and Wolverine tests, and whatever implementation makes sense, instead of designing from scratch. The C# tests are the specification; name ported tests so the original can be found (class and test name).
- **The shared compliance suites are the JVM's specification:** "we'll assume that everything in the jasperfx compliance tests are a candidate for the JVM work, except that we will NOT support the automatic dirty checking for documents in the JVM." That is JasperFx.Events.ComplianceTests: 118 suites and 1,638 facts at JasperFx 3.35.0. `docs/marten/COMPLIANCE_LEDGER.md` lists every fact with its state on the JVM and the build-plan node that ports it; `docs/marten/COMPLIANCE_PORTING.md` holds the porting conventions (where a suite lives, fact names, the shared fixture). No shared fact tests dirty tracking, so none is out of scope for it.

## Scope decisions (Jeremy, 2026-12-22)

The owner's decisions for the Marten port's build plan. The detail of each lives in the plan's node briefs
(critterstack plan `jvm-marten`); ask before working against one.

- **No rich append.** Quick append only; the application-timestamp mode is the default.
- **No dirty checking**, as above.
- **No compiled queries.** Query plans stay, as the reusable-query form.
- **Binary serialization** is in, in a later phase.
- **DCB on tag tables first;** `hstore` tag storage later.
- **Identity-map sessions** are in the first wave; lightweight sessions are the default.

## Packages (Jeremy, 2026-12-21; "for now")

1. **`jasperfx`** (was "Core"): abstractions, if any (the JasperFx / JasperFx.Events role).
2. **`weasel`**, the Weasel-like library: low-level JDBC (command building, batched execution, retries) and database migrations. Jeremy on #2: "Any low level jdbc code should go in the Weasel like library".
3. **`marten`** (was "Storage"): the Marten role, the event store and document database.
4. **TBD: minimal Wolverine** (`wolverine`): command handlers, an outbox, local queueing.
5. **RabbitMQ**.
6. **AWS SQS**.

Modules 1–3 exist as Gradle modules (issue #2, named in #17): `jasperfx` (`net.jasperfx.events`,
`net.jasperfx.projections`), `weasel` (`net.jasperfx.weasel`) and `marten` (`net.jasperfx.marten`). Package 2's module
is named `weasel`, not `migrations`, because it holds all low-level JDBC: the `CommandBuilder` and pooled binary array
parameters, batched execution with per-statement result dispatch (`UnitOfWork`, `BatchExecutor`, `BatchedQuery`),
connection and transaction phases, the SQLSTATE classifiers and the inline retry loop. Migrations will join it.
`marten` builds on it with the Marten-shaped operations and the aggregate handler pipeline.

**The `weasel` module's future** (Jeremy, 2026-12-21): "Let's plan on eliminating the `weasel` name inside of the JVM
work at some point. Maybe we pull the weasel work into the Core. We can sort that out later though. No matter what,
let's keep a separate test run for the migrations and low level database execution code".

- **Superseded by #17:** the plan to eliminate the `weasel` name. #17 keeps `weasel` as a module name, with the
  packages `net.jasperfx.weasel`.
- **Still open:** whether `weasel`'s code moves into `jasperfx`. The tension: `jasperfx` is pure Java with no
  dependencies today, so Java users get it without Kotlin or a driver, while this code needs pgJDBC and HikariCP.
  Nothing moves until that is sorted out.
- **Fixed, wherever the code ends up:** the migrations and the low-level database execution code (command building,
  batched execution, retries) keep their own separate test run: their own test task or module, and their own CI job.
  Its stable entry point is `./gradlew databaseLayerTest` (today `:weasel:test`), part of `./gradlew localGate` (CI's "Database layer" job while CI ran).

## Decisions made during the spikes (2026-12-21)

- **Driver:** pgJDBC with one composite `PreparedStatement` per unit of work: one Sync, autocommit off. Page at ≤ 255 statements and < 65,535 total parameters.
- **Allocations:** no fixed budget. Minimise them, and attribute every byte above the raw-JDBC floor (`docs/spikes/01-batching-and-resiliency/FINDINGS.md`).
- **Retries:** a hand-written Kotlin `inline` loop, 0 B/op. Go beyond Marten on .NET wherever the JVM can prove an attempt left nothing behind (`WriteRetryRules.BeyondMarten`, the default), and keep the "Better than Marten on .NET" list with evidence.
- **Transactions:** the store owns its transaction by default (mode A), in plain Java and under the Spring Boot starter alike. Joining a Spring-managed transaction is opt-in (spike 2, `docs/spikes/02-transaction-ownership/FINDINGS.md`; the starter's settings are under "Framework integration" below). The outbox, when built, commits in the store's own transaction; namastack-outbox and Spring Modulith work in the Spring-joined modes (B, C).
- **Concurrency model:** blocking core on JDK 25 virtual threads. No `ThreadLocal` pooling. The store's only work
  off the caller's thread is the HiLo prefetch (#38, below).
- **Event model (#7, `docs/core/EVENT_MODEL.md`):** `jasperfx` stays pure Java. `EventEnvelope<T>` is `IEvent<T>` (read-only) and `Event<T>` the mutable implementation with `Event.of(...)`; one type serves projections and storage. The `type` column's alias is the cross-runtime key: classic snake-cased name, decoupled with `@EventTypeName` or `EventRegistry.mapEventType`. Enums keep .NET's ordinal order (stored as integers).
- **Projections (spike 3, `docs/spikes/03-conventional-projections/FINDINGS.md`):** an explicit `evolve` / `evolveAsync` is the path everyone has and the only one Java needs (plain `javac`, no KSP, no Kotlin). Kotlin may also use conventional `create` / `apply` / `shouldDelete` through the KSP processor (`jasperfx-ksp`). An explicit `evolve`'s event set is declared (a sealed event type, or `@Handles`), never scanned from its body; no compiler plugin. An `evolve` / `evolveAsync` with an event base type `E`, and a type's own `evolve(e: E)`, is handed the events that are an `E`; any other leaves the aggregate as it was and counts for every version (#55).
- **Internal lookups (#27, `docs/core/INTERNAL_LOOKUPS.md`):** where .NET holds an `ImHashMap` in a field, use
  `net.jasperfx.internal.ClassLookup` (keyed by `Class`, owned by an instance) or `KeyLookup` (keyed by a string or
  another value): an immutable table swapped as a whole, read without a lock. A static cache derived from the class
  alone is a `ClassValue`. A map written on most operations, keyed by stored data without a bound, or holding values
  that must be built exactly once stays a `ConcurrentHashMap`, with a comment saying why. Measured with
  `./gradlew :spikes:jmh -Pjmh.includes=Lookup`.
- **Blocks (spike 4, #52, `docs/spikes/04-concurrency-primitives/FINDINGS.md`, `docs/jasperfx/BLOCKS.md`):** the JVM's
  form of JasperFx's Blocks and of `System.Threading.Channels` is `net.jasperfx.blocks` in `jasperfx`, plain Java on the
  JDK with no library: `Block`, `BlockSet` / `pushUpstream`, `BatchingChannel`, `RetryBlock`, `WatchedObservable` and
  `ConditionalWaiter`. Anything that works through items in the background uses it instead of a queue and threads of its
  own. A `Block` is a ring under one `ReentrantLock` with **workers on demand**: a post starts a virtual thread when fewer
  than `parallelCount` run, and one that finds nothing left ends, so an idle block has no thread, a post wakes at most one
  worker (wolverine#6183) and the publisher never runs the action (wolverine#4167). `waitForCompletion()` works off what
  is queued with all the workers, `close()` drops it, and only `cancel()` interrupts, because **the JDK closes the socket
  of a virtual thread interrupted while it reads** (measured), and with it a database connection. An action must not post
  to its own bounded block. No coroutine facade and no `StructuredTaskScope` (a preview API in JDK 25, and only the thread
  that opened a scope may fork in it). What still pins a virtual thread on JDK 25 is class initialization and native
  callbacks, not `synchronized` (measured).
- **JSON (#31, `docs/marten/JSON.md`):** Jackson 3 (`tools.jackson`, Spring Boot 4's line), one mapper per store,
  built and owned by the store (`DocumentStore.serializer`, a `StoreSerializer`); never the application's mapper,
  never modules found on the classpath. Two settings on `StoreOptions.serialization`, as in Marten: `EnumStorage`
  (integer by default) and `Casing` (default, camel, snake), plus `addModule` for types the application does not
  own. Names are the JVM's own (the owner's answer on the plan node, 2026-12-23: "Switch to JVM names", and
  idiomatic Java or Kotlin naming wins where it conflicts with Marten's): `Casing.DEFAULT` writes the member name
  as declared (`taskId`) and `AS_STRING` the constant as declared (`IN_PROGRESS`). A .NET store sharing the database
  sets `Casing.CamelCase`; against a .NET store on its default casing the JVM types take `@JsonProperty`; a string
  enum or an enum dictionary key matches .NET only when the constant carries the .NET name. Numbers, dates, times
  and durations are written in System.Text.Json's forms, so under settings that give the same names the `data`
  columns equal Marten's byte for byte (measured by the interop harness). Every Jackson feature the stored form
  depends on is pinned in `StoreMapper`, whatever its default.
- **Sessions (#33, `docs/marten/SESSIONS.md`):** `QuerySession` and `DocumentSession`, opened from the store by ten
  methods (`lightweightSession`, `identitySession`, `querySession`, each with nothing, a tenant id or
  `SessionOptions`, and `openSession(options)`); lightweight is the default and isolation is an option. A session is
  not thread-safe, exposes no connection, and at read committed holds nothing between calls; at repeatable read or
  serializable it holds one transaction from its first read until `saveChanges()` or `close()`, and its save is
  attempted once. `saveChanges()` is one composite in one round trip, and `queueOperation(StorageOperation)` is the
  outbox seam. The identity map is per session and tenant, and one for
  every tenant of a session for a type that has no tenant (#49). The command timeout (`StoreOptions.commandTimeout`,
  `SessionOptions.timeout`) is the driver's query timer in milliseconds (`CommandTimeouts` in `weasel`), not a server
  `statement_timeout`. Listeners are `DocumentSessionListener` (Java, default methods) and JasperFx's commit
  listeners (`net.jasperfx.documents`); a new session asks the store's `CorrelationSource` for its starting ids.
  Document `load` / `loadMany` run on the internal `DocumentStorage` seam, which document mapping implements.
- **Document storage (#34, `docs/marten/DOCUMENTS.md`):** a mapped type (`DocumentMapping`, registered with
  `registerDocumentType` / `document(type, configure)` or given the default mapping at first use, never scanned) has
  one table, `mt_doc_<alias>`, with Marten 10's columns, and no function: Marten 10 has no `mt_upsert_` /
  `mt_insert_` / `mt_update_` / `mt_overwrite_` (marten#4404), so the upsert is Marten 10's
  `insert … on conflict … do update` statement, an internal `StorageOperation` in the unit of work's composite. Ids
  are `UUID`, `String`, a day (#36), an `int` or a `long` (#38) or a type wrapping one of them, found by name (`id`), `@Identity` or the mapping. Numeric
  revisions (`mt_version bigint`; 0 writes the next one, a given revision only over a lower one) and conjoined
  tenancy (`tenant_id` leads the key) are per mapping.
- **Document session calls (#36, `docs/marten/DOCUMENTS.md`):** `store`, `insert`, `update` (each taking any mix of
  types; the runtime class picks the mapping), `delete(document)`, `delete(type, id)` and `checkExists(type, id)`,
  on Marten 10's inline statements, in the unit of work's one composite. An insert of a stored id fails with
  `DocumentAlreadyExistsException` and an update of a missing one with `NonExistentDocumentException`, decided by
  the affected-row count. The store assigns an id only to a settable member holding the empty value, at the call,
  and only a `UUID` or a number (#38), bare or wrapped, is generated; a read-only member with an empty id fails the call
  (`DocumentIdRequiredException`), and a document is never copied. The calls that name a version or a revision
  are #37's, below.
- **Id kinds, annotations and policies (#36, `docs/marten/DOCUMENTS.md`):** an id is a `UUID`, a `String`, a day
  (`LocalDate` in a `date` column, Marten's `DateOnly` id; never generated, and 0001-01-01 counts as not set) or a
  type wrapping one of them. A Kotlin `@JvmInline value class` id is erased: the mapping is the underlying type's,
  and a session takes the id as the value class or as what it wraps. An id of another type is refused with
  `DocumentIdTypeMismatchException`. A mapping's settings come from the store's policies (`forAllDocuments`,
  `documentPolicy(DocumentPolicy)`, `allDocumentsAreMultiTenanted()`; applied last added first, as Marten applies
  them, so of two policies that set the same value the one added first wins, #37), then
  the class's annotations (`@DocumentAlias`, `@DatabaseSchemaName`, `@MultiTenanted`, `@SingleTenanted`), then
  `document(type, …)`: each wins over the one before, as in Marten. Reset-all-data and the initial-data sets
  (`InitialData`, `StoreData`, `StoreFixture.initialData()`) are in `marten-test`, not in `StoreOptions`.
- **Versions and optimistic concurrency (#37, `docs/marten/DOCUMENTS.md`):** a mapping is unguarded (the default),
  optimistically concurrent on its Guid version (`useOptimisticConcurrency`, `@UseOptimisticConcurrency`,
  `allDocumentsEnforceOptimisticConcurrency()`) or on numeric revisions, never both. `@Version` on a member, or
  `versionMember(name)`, names the member that holds the version, and its type decides: a `UUID` is optimistic
  concurrency, an `int` an `integer` revision column (Marten's `IRevisioned`), a `long` a `bigint` one; there are no
  marker interfaces. A load reads `mt_version` into the member (a read-only one through the constructor), and a
  save writes the new one onto a settable member only after the commit. The expected Guid version is the document's
  own member when set, else what the session loaded or last wrote (`versionFor`, which reads nothing). `store`
  takes a non-zero revision member as the revision; `updateExpectedVersion`, `updateRevision` and
  `tryUpdateRevision` name one. In a session with its checks off (`ConcurrencyChecks.DISABLED`) `store` overwrites;
  `update` keeps its guard, as Marten's `Update` does (#38). A refused write is a `ConcurrencyException` naming the
  type and the id, never a bound value.
- **Numeric ids through HiLo (#38, `docs/marten/DOCUMENTS.md`):** an `int` id is an `integer` column and a `long`
  id a `bigint` one, bare, wrapped or a value class. A store with a numeric id has Marten 10.7.0's `mt_hilo` and
  `mt_get_next_hi` in its schema, and no other store has them. A sequence's row is named for the type's short name
  (`Class.getSimpleName()`) or the `sequenceName` of its settings, as in Marten, so a .NET store and a JVM store on
  one schema draw blocks from one row; both must have the same `maxLo`. `HiloSettings` (`maxLo` 1000, `sequenceName`,
  `maxAdvanceToNextHiAttempts` 30) come from `hiloSequenceDefaults`, `@HiloSequence` or the mapping, a type's own
  replacing the store's whole. A settable plain id at zero or below, or a wrapped one at zero or null, is assigned
  at the call; a read-only one fails the call and takes `session.nextId(type)` / `nextIntId(type)` first. A
  sequence's first block is reserved by the calling thread on a connection of its own, in one round trip, outside
  the unit of work. Every later one is prefetched (the owner, 2026-12-24: "Build the prefetch"): each time a block
  is installed the next is reserved on a virtual thread (`marten-hilo-prefetch-<sequence>`), one per sequence at a
  time, on by default as in Marten. It is the store's first background work. A caller takes the prefetched block
  only if it has arrived and otherwise reserves its own at once; a failed prefetch fails nothing and is told to
  `StoreObserver.sequencePrefetchFailed`. `DocumentStore.close()` stops new prefetches, waits for the ones in
  flight for at most the command timeout and then interrupts what is left, so it returns within twice that with no
  thread of the store's running. `store.advanced.resetHiloSequenceFloor(type, floor)` is Marten's,
  and `deleteAllDocuments()` starts the sequences again.
- **Patching (#39, `docs/marten/PATCHING.md`):** `session.patch(type, id)` returns a `PatchExpression<T>`
  (`net.jasperfx.documents`, pure Java) and queues one statement at the call: Marten 10.7.0's
  `update … set data = mt_jsonb_patch(data, ?::jsonb)` with Marten's patch items, on the `mt_jsonb_*` functions the
  store has had since #32, in the unit of work's one composite. A member is named by a path of the names the class
  declares (`"address.city"`, a map entry as `"countByRegion.north"`), turned into stored names by the store's
  serializer and checked against the mapped type when the action is added (`IllegalArgumentException`); there is no
  property-reference or lambda form until the query DSL spike (#28) settles. `setByName`, `deleteByName` and
  `rename`'s old name take a stored name unchecked (provisional names). The id is any id the mapping takes. A patch
  writes a new version (or the next revision), the time and the session's tracking columns, checks no version,
  reaches only a live document of the session's tenant and of the class asked for, and touches neither the identity
  map nor the versions the session knows, as in Marten. An empty patch is dropped at the save. A patch by a where
  clause and a list element named by a predicate wait for `query-where-order`.
- **Bulk insert (#40, `docs/marten/BULK_INSERT.md`):** `store.bulkInsert(documents[, mode[, batchSize]])` and the
  form with a tenant id load documents through `COPY`, outside any session. One name for Marten's
  `BulkInsertAsync<T>` and `BulkInsertDocumentsAsync`: any mix of types, grouped by table. `BulkInsertMode` has
  Marten's four (`INSERTS_ONLY`, the default; `IGNORE_DUPLICATES`; `OVERWRITE_EXISTING`;
  `OVERWRITE_IF_VERSION_MATCHES`, which skips a stale document without an error), on Marten 10.7.0's statements:
  inserts-only copies into the table, the others into `<table>_temp` (`on commit drop`) and move the rows in one
  statement. One connection and one transaction for the whole call, attempted once, a `COPY` per `batchSize` (1,000);
  a failure leaves nothing. The ambient-transaction guard applies. The row is what `store` writes in a session with
  no values. Where the JVM differs from Marten, as choices the owner can overrule: an unassigned id is assigned in
  every mode, `mt_last_modified` is the server's transaction time, and the members a session fills are emptied
  before serializing. As in Marten, every bulk-written row is at revision 1. The format is binary, chosen by a
  measurement; the writer is `BinaryCopy` in `weasel`, over pgJDBC's `CopyManager`. The command timeout bounds the
  statements around the copies and not a `COPY`. The observer hears `executing(sql)` only. The
  enlist-in-a-transaction forms are not ported, and bulk event import is not here.
- **Raw SQL that reads (#41, `docs/marten/RAW_SQL.md`):** `session.query(type, sql, values…)` (Marten's
  `QueryAsync<T>(sql, …)`), `session.advancedSql` (`AdvancedSql`: `query` and `stream` for one, two and three types;
  a row of two or three is a `Row2` or a `Row3`, Marten's SQL with `row(…)` unchanged), the same query as a batch
  item, and `nextSequenceValue` / `nextSequenceValueAsLong`. The names `query`, `Row2` and `Row3` are provisional
  until #28. **The store adds no filter to such a query, as Marten adds none:** no tenant, no soft-delete, no class
  of a hierarchy; a fragment on a conjoined table reads every tenant unless it says `d.tenant_id = ?`. A scalar type
  reads the first column; a text that starts with `select`, or with `with` and has a `select` outside every
  parenthesis, is a whole select whose first column is JSON (no identity map, no version); anything else is a
  fragment behind the storage's select (alias `d`), read as a load reads a row. Values are bound three ways: `?`
  (`??` is a literal question mark), another placeholder character given first, or `:name` with a `Map`, names
  matched exactly. `CallerSql` in `weasel` reads the text as pgJDBC does, so a placeholder inside a literal, a quoted
  identifier, a dollar quote or a comment is text; it checks the number of values before anything is sent, takes
  one statement, refuses a literal or comment that never ends and ends a trailing `--` comment with a line break.
  `queueSqlCommand` goes through it too. Advanced SQL reads a document from `id, data` and the columns its mapping
  reads into members, or the same with no id (Marten's query-session list), on every kind of session: with plain
  columns a first column of `json` / `jsonb` is the data, in a row value one field fewer means no id. A SQL null is
  a null element. A stream is a `java.util.stream.Stream` over a server cursor (256 rows a round trip); **an open
  stream holds a connection** (its own at read committed, the session's transaction above that), and closing the
  session closes its streams. A sequence's name is bound and resolved by the server (`nextval(?::regclass)`).
- **Indexes (#42, first of four pushes, `docs/marten/INDEXES.md`):** a mapping declares computed indexes over
  members (`index(path)`, `index(List.of(paths))`), unique ones (`uniqueIndex`, `uniqueIndexNamed`, with a
  `TenancyScope`), GIN indexes on the document and on a member (`ginIndexJsonData`, `ginIndexJsonDataMember`),
  indexes on the metadata columns (`indexLastModified`, `indexCreatedAt`, which turns the column on, `indexTenantId`),
  `ignoreIndex(name)` and `startIndexesByTenantId()`; the annotations are `@GinIndexed`, `@IndexedLastModified`,
  `@IndexedCreatedAt`, `@IndexedTenantId` and `@UniqueIndex`. A member is a path of declared names (the patching
  rule, provisional until #28), checked when the store is built. **Names and definitions are Marten 10.7.0's, and a
  difference is a failure, not a listed difference:** the name comes from the declared names
  (`<table>_idx_<members>`, `_uidx_` when unique, the members of one index joined with nothing between them) and
  the definition from the stored names and the member's kind. `StoredMembers` (`.storage`, internal) classifies a
  member by the .NET twin of its type and writes Marten's locator for it; the query nodes extend it. A JDK type
  with no twin is refused when the store is built. A computed index's derived name is never shortened: over 63
  bytes it is refused, and two indexes of one name are refused, both when the store is built. `predicate`, `mask`
  and `collation` are SQL written by the application in configuration; nothing in a definition comes from a
  document's value. A predicate is written as PostgreSQL prints it (`::integer`, not `::int`), or both runtimes
  read the index as changed at every migration. A primary key name over 63 characters ends in a hash, as Marten's
  does. A write a unique index refuses is a `DocumentAlreadyExistsException` (23505 on the type's
  table; `StorageOperation.transformShared` in `weasel` answers when the save wrote several rows of the table and
  the error names none, with no id). `Id_Then_TenantId` is not ported. Foreign keys are the next paragraph but one, and
  the search indexes the one after it.
- **Duplicated fields (#42, second of four pushes, `docs/marten/INDEXES.md`):** `duplicate(path)`,
  `duplicate(path, f -> f.pgType(…).notNull().index(…))`, `duplicate(subClass, path)`, `@DuplicateField`, and a
  unique index over duplicated fields (`uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, …)`, `@UniqueIndex(indexType
  = …)`) keep a member in a column of its own, with an index on it. **The column is Marten 10.7.0's:** its name is
  the table alias of the **stored** names joined with nothing (`userName` is `user_name`; a nested member under the
  JVM's default names is `addresscity`, and `address_city` when the stored names are .NET's), its type the one
  Marten gives the member's .NET twin (an array is `<element>[]`, a list `jsonb` unless `pgType` names an array).
  The two store settings are Marten's: `duplicatedFieldEnumStorage` (the serializer's unless set) and
  `duplicatedFieldUseTimestampWithoutTimeZoneForDateTime` (true). `store`, `insert`, `update` and a bulk insert in
  every mode write the member's value read from the document object (a bound parameter, or a field of the binary
  copy, for which `BinaryCopy` has a writer per column type; a column type with no writer is refused by
  `bulkInsert` at the call). A column added to a table with rows is filled in the same migration, and a patch is
  followed in the same composite by a statement that refreshes the columns it may have changed (marten#5295), both
  with Marten's expressions. `pgType` is SQL written in configuration; no document value is part of any statement.
  `dbType` and `partOfPrimaryKey` are not ported. **A date or a time goes to a column as Npgsql sends it**, through
  one place (`NpgsqlMoments` in `.storage`), on every write path and in the fill: 0001-01-01 and 9999-12-31 (at
  23:59:59.9999999), .NET's two extremes and no other value, are `-infinity` and `infinity`, and a time is cut to
  microseconds as Npgsql cuts its ticks (toward 2000-01-01), where pgJDBC alone would round. A query that compares
  such a column with a parameter must bind it through the same functions (the query nodes). Java's own extremes are
  refused at the write. Where the JVM differs, by the lead's calls on the node: four declarations Marten 10.7.0
  builds broken are refused when the store is built (a duplicate of the id, `index` and `duplicate` of one member,
  a `byte[]`, a GIN member index on a duplicated nested member), and so is a `LocalDateTime` in a
  `timestamp with time zone` column, which has no instant; the fill gives what a write gives where Marten's
  expression does not (an enum held in another storage than the serializer's, an `Instant` in a
  `timestamp with time zone` column, a list in `jsonb`, .NET's two extremes, a seventh digit of a second); and
  three writes Marten 10.7.0 refuses are made (a UTC time into a column with no zone, an offset that is not zero,
  a bulk insert of a `string[]`). The finding is `interop/README.md`'s eighth.
- **Foreign keys (#42, third of four pushes, `docs/marten/INDEXES.md`):** `foreignKey(path, referenceType)`, with a
  callback for the key (`onDelete`, `onUpdate`, `named`) and one for its index, `@ForeignKey(Type.class)`, and
  `foreignKey(path, schema, table, column)` for a table no store owns. **The constraint is Marten 10.7.0's:** the
  column is the member's duplicated field (the id member is `id`), the name `<table>_<column>_fkey`, an index on the
  column unless the key is to an outside table; between two conjoined types the key is
  `(tenant_id, <column>) → (tenant_id, id)` and named `<table>_tenant_id_<column>_fkey`; a name over 63 characters
  ends in Marten's hash. **A key's tenancy is decided where it is declared**, as Marten builds the key at the call:
  one declared before `multiTenanted()` keeps the name with no tenant in it. Document tables are created with a
  referenced type first (by alias, then by the keys; a ring of keys is refused with Marten's message), and an
  unregistered referenced type is given the default mapping. **`saveChanges()` orders its operations by the keys,
  as Marten's `UnitOfWork.Sort`:** only when two tables written are joined by a key, deletes first (referencing
  types first), then operations that name no document type, then the other writes (referenced types first), by
  table and stable; a store with no key reads one flag (`OperationOrder` in `.sessions`). A write a key refuses is
  weasel's `CommandException` over 23503, the twin of Marten's `MartenCommandException`: neither runtime names it.
  Refused when the store is built, by the lead's call on the node: a key to a sub-class of a hierarchy (Marten
  builds a key to a table no document is stored in; reference the root), and, each measured on Marten first, two
  different keys of one name on a table and an outside-table key on the id member. The same key declared twice
  (the mapping twice, or the annotation and the mapping) is one key: Marten creates the one constraint and can
  then neither check nor migrate it, and the JVM can. The finding is `interop/README.md`'s ninth.
- **Search indexes, the schema side (#42, fourth of four pushes, `docs/marten/INDEXES.md`):** `fullTextIndex()` over
  the whole document or over a list of members, `weightedFullTextIndex(w -> w.weighted(path, weight)…)`,
  `ngramIndex(path)`, `@FullTextIndex` on a class or on members, and the store setting
  `useNGramSearchWithUnaccent`. `fullTextIndex(String)` is the text search configuration, as in Marten, never a
  member. **Names and definitions are Marten 10.7.0's:** a full-text index is `<table>_idx_fts`
  (`<table>_<regConfig>_idx_fts` when not `english`), named after the table and never after its members, so two of
  one name over different members are refused (`AmbiguousFullTextIndexException`, Marten's) and the same one
  declared twice is one index; a weighted index is a GIN index over `setweight(to_tsvector(…, coalesce(<member>,
  '')), 'A') || …`, with at least two different weights; an ngram index is `<table>_idx_ngram_<member>` over
  `<schema>.mt_grams_vector(<member>, FALSE)`, the schema being the document's as in Marten, and the second argument
  the unaccent setting, which also adds the `unaccent` extension to the store's schema objects. A callback is handed
  weasel's `FullTextIndexDefinition` or marten's `NgramIndex`; `documentConfig` and `dataConfig` are SQL written in
  configuration, `regConfig` is written as an escaped literal, and no document value is part of a definition.
  **The order of the declarations matters, as in Marten**, which writes a search index's expression where it is
  declared: a member duplicated before the index is indexed through its column, one duplicated after through the
  document; the annotation is read before any `@DuplicateField`. The search operators (`Search`, `PlainTextSearch`,
  `NgramSearch`, …) are `query-where-order`'s: until then a search is SQL over the indexed expression.
- **Events: start, append, read and aggregate live (#8, first of three pushes, `docs/marten/EVENTS.md`):**
  `session.events` is a `QueryEventStore` on a query session (`fetchStream`, `aggregateStream`) and an
  `EventStoreOperations` on a document session (`startStream` with or without an aggregate type, `startNewStream`,
  `append`), for Guid stream ids and string keys; every call that takes events takes them one by one or as a
  collection, and returns the `StreamAction`. **The save is Marten 10.7.0's:** one call of the store's own
  `mt_quick_append_events` per stream with events, for a start and an append alike, with Marten's parameters in
  Marten's order (`expected_version` 0 for a start, null for an append), ahead of every document operation in the
  same composite and round trip; with two or more streams, Marten's `LockStreamsForAppend` statement first. The
  append mode is `QuickWithServerTimestamps` unless the store is set to `Quick` (#43, below): timestamps come from `events.clock` (a
  `java.time.Clock`), cut to microseconds through `NpgsqlMoments`. Event types are registered at first append or
  with `events.addEventType`; a store registers the types it only reads. A start of a stored stream is
  `ExistingStreamIdCollisionException`, two appends that could not see each other
  `EventStreamUnexpectedMaxEventIdException`, both in `net.jasperfx.events`; `ConcurrencyException` is
  `net.jasperfx.ConcurrencyException` now (it was weasel's), and the event and document exceptions derive from it.
  There is one `EventStreamUnexpectedMaxEventIdException`, JasperFx's: weasel's own class of that name is gone.
  A refused save keeps the session's streams. A stream is read by Marten's `EventStatement` (archived and skipped
  events left out, by `seq_id`). `aggregateStream` folds it with the projection registered for the type
  (`projections.add(projection, ProjectionLifecycle.LIVE)`, an explicit `evolve`) or the KSP-generated evolver of
  its conventional methods, and writes the stream id to a settable id member. Inline snapshots are the next
  paragraph, and `fetchForWriting` and the pipeline on this path the one after it. Where the JVM
  differs: `mt_dotnet_type` holds the Java class name, and a save that failed before the function drew a sequence
  leaves `mt_streams` and `mt_events` exactly as they were, where Marten leaves a stream row at version 0 (the
  lead's answer on the node; the JVM reads past the rows a .NET process leaves). A save that failed after the
  function drew sequences is the tombstones paragraph's, below.
- **Inline snapshots (#8, second of three pushes, `docs/marten/EVENTS.md`):**
  `projections.add(projection, ProjectionLifecycle.INLINE)` (an explicit `evolve`) and
  `projections.snapshot(type, SnapshotLifecycle.INLINE)` (conventional methods, through KSP) keep a single-stream
  aggregate as a document, written by the save that appends the events, after the event statements in the same
  composite. **A snapshot is a document on the real document storage,** with Marten's `ProjectionDocumentPolicy`
  as its mapping: numeric revisions on, optimistic concurrency on a Guid version refused when the store is built,
  the id the stream's, the tenancy the events'. **The revision is the stream's version, read in the statement**
  (Marten 10.7.0's `UseVersionFromMatchingStream` expression over `mt_streams`): the write binds revision 0. The
  version member is the one annotated `@Version`, or, for a type registered as a snapshot only, a settable `int`
  or `long` member called `version` unless it carries `@Ignore`; an ordinary document keeps `@Version` alone. The
  JSON holds what Marten writes: the stream's version after a start and 0 after a plain append, with the stream's
  version in `mt_version` (the rows of both runtimes are compared). A save reads the stored snapshots of its
  appended streams in one round trip, applies the save's events and stores or deletes: a start is the composite
  and its commit, a plain append one read more, Marten's counts (folding that read into the composite is a
  candidate for later, not built). A snapshot none of whose events are in the save is not written. A session that
  keeps an identity map for the type applies the events to the document it holds (`useIdentityMapForAggregates`,
  on by default as in Marten). The asynchronous lifecycles are refused until the daemon is built. Where the JVM
  does more than Marten, by the lead's call: a snapshot's write reads `mt_streams`, so the first use of a snapshot
  type's storage creates the event tables ahead of its own table when the store creates schema as it goes; Marten
  10.7.0 fails that first store with 42P01 (measured). No table, column or row differs.
- **Fetch for writing, and the command pipeline on it (#8, third of three pushes, `docs/marten/EVENTS.md`):**
  `session.events.fetchForWriting(type, id | key)`, the same with an expected version, and
  `fetchForExclusiveWriting(type, id | key)` return an `EventStream<T>` (`net.jasperfx.events`, pure Java): the
  aggregate, the version it was built at, and `appendOne` / `appendMany`. **A fetch is one round trip:** Marten
  10.7.0's version statement with the stream's events (live, folded as `aggregateStream` folds them) or with the
  snapshot's load by id (inline, no event read), in one composite. The save writes the handle's events with the
  fetched version as `mt_quick_append_events`' expected version, so a stream that moved since fails the save
  (`EventStreamUnexpectedMaxEventIdException`); an expected version that does not match fails the fetch
  (`ConcurrencyException`, Marten's message). A handle with no events writes and checks nothing unless
  `alwaysEnforceConsistency(true)`, which adds Marten's `AssertStreamVersion` to the save. For an inline aggregate
  the session keeps an identity map for the type (`useIdentityMapForAggregates`), so the save reads no snapshot.
  **An exclusive fetch is the one case where a read-committed session holds a connection:** ` for update` on the
  version statement, and the session keeps that connection and transaction until `saveChanges()` or `close()`; a
  writer that waits longer than its command timeout gets `StreamLockedException` and returns a clean connection.
  `CommandPipeline` keeps `Decider`, `CommandResult`, `PipelineOptions` and its tests, and runs on the event
  store's statements; the spike's own event operations are gone (#43), and spike 1's tests of the executor
  append through the store's own operation. **A save prepares its events before its before-save listeners run, as Marten does:**
  what a listener sets on the session (a user name, a header) is not on that save's events (measured on Marten),
  so a pipeline's `SessionHandler` sets them before it appends; and a listener that appends events is refused
  with `IllegalStateException`, by the lead's call, where Marten 10.7.0 writes the event unprepared (a timestamp
  of `-infinity`) or loses the stream (measured). The other fetches are in
  the next paragraph.
- **The other fetches (#48, `docs/marten/EVENTS.md`):** `fetchLatest(type, id | key)` is the aggregate of the
  committed events, `projectLatest` the same with the events the session has pending, and `projectLatestForCommit`
  the aggregate as the next save leaves it: the events get their versions and timestamps at the call and the save
  keeps them, so a plain `append` and the `Quick` append mode are refused (`IllegalStateException`), and a version
  changed after the call fails the save (`InvalidStreamOperationException`). `writeToAggregate(type, id[,
  expectedVersion], stream -> …)` and `writeExclusivelyToAggregate` fetch, hand the stream over and save.
  `fetchManyForWriting(type, ids)` and `batch.events`' `fetchForWriting`, `fetchForExclusiveWriting` and
  `fetchLatest` read several streams in one round trip (127 streams to a round trip, weasel's page). Every fetch
  takes the `UUID`, the key, a declared stream id type or the aggregate's own strong-typed id, which needs no
  declaration. **All of them go through `Fetches` in `.sessions`,** on #46's evolver and #44's stream read: a fetch
  for writing is answered in one place (`WritingFetch.complete`). A session that holds an aggregate from a fetch
  (`events.useIdentityMapForAggregates`) answers `fetchLatest` and `projectLatest` from it with no round trip: a
  live one with the handle's events, saved or not, an inline one once they are saved, as in Marten. After a save a
  handle is appended to again once `tryFastForwardVersion()` has moved it on. `StubEventStream`
  (`net.jasperfx.events`) tests a handler with no store. `FetchScriptInteropTests` runs the same sessions call by
  call on both runtimes.
- **The aggregate write cache (#48, second push, `docs/marten/EVENTS.md`):**
  `events.cacheAggregatesForWriting(type[, sizeLimit])` keeps a type's aggregates in the process between sessions, off
  for every type not named; `events.aggregateWriteCache(cache)` hands in the application's own. The contract is
  JasperFx's, pure Java in `net.jasperfx.events.fetching`, with a small bounded cache of our own and no library.
  **The database still decides:** every fetch reads the stream's version, and the events or the snapshot the cached
  aggregate lacks, in its one round trip, and the save checks the version. **An aggregate is in the cache or with a
  session, never both:** a fetch takes the entry out, and it goes back only once the session's own transaction has
  committed; a failed save, a close and a transaction somebody else commits put nothing back. **The session lets go of
  an aggregate it published** (its next `fetchLatest` reads): Marten 10.7.0's session goes on with the cached instance
  and can hand a handler events counted twice (measured, JasperFx/marten#6467; the owner, 2026-12-26: "do not recreate
  the Marten bug"). An aggregate the session held before the fetch is not cached. The store's side is
  `AggregateWrites` in `.sessions`; cleaning a store forgets its entries.
- **Conjoined tenancy for events (#49, `docs/marten/EVENTS.md`, "Conjoined tenancy"):** a stream is (tenant, id), so one
  stream id used by two tenants is two streams, on every path: the appends under both append modes, the reads, live
  aggregation, inline snapshots and projections, the fetches, the write cache. `session.forTenant(tenant)` is that
  tenant's session in the same unit of work: one save writes every tenant's events in one composite, at no further round
  trip. A session with no tenant is the default tenant's; a single-tenancy store writes the tenant and lets it name
  nothing, as Marten. **A refusal is attributed by the server's detail, which names the tenant for a key and not for the
  append function**, so with one id under several tenants in one save the exception's kind and stream id are certain and
  its tenant is not. **A document of a type with no tenant is one document for every tenant of a session** (marten#4947),
  in the identity map and in the known versions; `SessionImpl.identities(type)` is the one place that decides. An
  exclusive append or fetch through `forTenant` can be saved, where Marten 10.7.0's save waits for its own nested
  session's lock until it times out (measured). `TenantScriptInteropTests` runs the same sessions on both runtimes.
  Partitioning by tenant and global projections in a conjoined store are other nodes'.
- **Appends that name a version or a lock (#43, first of six pushes, `docs/marten/EVENTS.md`):**
  `session.events.appendExpectingVersion(stream, expectedVersion, events)` (Marten's
  `Append(stream, expectedVersion, …)`: the version the stream is to be at after the append; the function is sent
  that less the events the session has for the stream), `appendOptimistic(stream, events)` and
  `appendExclusive(stream, events)` (one round trip that reads the stream's version, ` for update` in a transaction
  the session keeps when exclusive; a stream that is not stored is `NonExistentStreamException`), each for a `UUID`
  and for a `String`, with the events one by one or as a collection, each returning the `StreamAction`. **The first
  has a name of its own, by a measurement:** as an overload of `append` beside `append(stream, vararg events)`, a
  Kotlin call with an `Int` variable, an `Int` read from Java, an `Int` expression or a `Short` compiles, binds to
  the plain append and stores the number as an event, and every Java call with the events one by one is ambiguous;
  under its own name no call shape binds to another method. **A `Number`, a `String`, a `UUID`, a `Boolean`, a
  `Character` or a collection (an `Iterable`, a `Map`, an array) handed over as an event is refused** with
  `IllegalArgumentException` at the call, on every call that
  takes events and through a handle (`EventRegistry.assertEventData` in `jasperfx`; the message names the class,
  never the value); Marten 10.7.0 stores no such scalar either, by its types and not by a guard, and stores a
  collection among the events as one event (both measured).
  **`appendExclusive` is the second case where a read-committed session holds a
  connection,** with the exclusive fetch's properties: the lock lasts until `saveChanges()` or `close()`, a close
  gives it up and returns the connection, and a writer that waits out its command timeout gets
  `StreamLockedException` and returns a clean connection. A plain append whose save times out behind the lock is
  weasel's `CommandException`, the twin of Marten's `MartenCommandException`. **A save's error is a collision only
  for an action whose type is a start,** as in Marten: an append that expects version 0 of a stored stream is
  `EventStreamUnexpectedMaxEventIdException`. The messages of `ExistingStreamIdCollisionException` and
  `NonExistentStreamException` name the JVM's calls. The node's later pushes are the paragraphs below; the last
  one retired the spike.
- **Stream guards, mandatory stream types and read failures (#43, second of six pushes, `docs/marten/EVENTS.md`):**
  `events.useMandatoryStreamTypeDeclaration(true)` (off by default, Marten's setting) refuses a start that names
  no aggregate type at the call (`StreamTypeMissingException`) and a plain append that would start its stream at
  the save (`MandatoryStreamTypeAppendException`, a `NonExistentStreamException`; both in
  `net.jasperfx.marten.events`); an append that declares its type (`append(…).aggregateType(type)`) starts the
  stream, as in Marten. The store refuses that save on reading the function's answer, so tombstones fill the
  numbers it drew, as in Marten (the tombstones paragraph). **A read that cannot make an event of a row says which
  kind:** `UnknownEventTypeException` (no class for the alias or the stored class name) or
  `EventDeserializationFailureException` (the body does not fit the class), both JasperFx's, both an
  `EventFailureContext` (`net.jasperfx.events.daemon`, with `ShardFailureCategory`) carrying the row's sequence
  and type, the second also the stream and the tenant and never the body. The unknown type is named by its alias,
  and the message adds the stored class; Marten names it by `mt_dotnet_type` when the row has one. **The append
  function's `MT001` is `ArchivedStreamException`** (`net.jasperfx.events`, not a `ConcurrencyException`), for a
  plain append and an append that names the stream's version, with nothing written (the function checks the
  version first, so another version is a version mismatch and a start a collision); archiving itself is a later
  node's, so the interop test has Marten archive. A call with the other identity's id is
  `IllegalStateException` naming the setting and the calls to use, the empty `UUID` or key
  `IllegalArgumentException`, and a null key the language's refusal. `pendingChanges.streams()` and
  `ejectAllPendingChanges()` are covered by the shared compliance suite. **A stream id of the application's own
  type is declared** (`events.streamIdType(OrderId.class)`): a type wrapping one `UUID` or one `String`, by the
  document id rule, taken by `startStream`, `append` and the appends that name a version or a lock, and stored as
  the value it wraps. Only a declared type is taken, by a measurement: with a stream id parameter of any type, a
  call that leaves the id out compiles in Kotlin and in Java with its first event where the id is expected, and
  an event with one `UUID` member would be read as the id. A value of any other type there is refused at the call
  (`IllegalArgumentException`, naming the type, never the value); a declared type that cannot name the store's
  streams, or that is also an event type, is refused when the store is built. The reads take a declared type
  too (#44, below), and so do the fetches (#48). An unregistered alias with a NULL `mt_dotnet_type` is
  `System.InvalidCastException` on Marten 10.7.0 and `UnknownEventTypeException` on the JVM (measured).
  **`appendExpectingVersion` checks the version before the events join the session's action** (the lead's call,
  on a measurement): a call refused for a version below its events leaves the session as it was, where Marten
  10.7.0 keeps the refused call's events in the session and stores them unchecked at the next save. The starting
  version of an accepted call is JasperFx's; `EventLockedAppendInteropTests` pins Marten's result.
- **Event metadata, event type names and the indexes on the event tables (#43, third of six pushes,
  `docs/marten/EVENTS.md`):** the four metadata settings (`correlationIdEnabled`, `causationIdEnabled`,
  `headersEnabled`, `userNameEnabled`, all off by default; `enableAllMetadata()`) each add Marten's column and
  Marten's parameter of `mt_quick_append_events`, so each of the sixteen combinations is a function signature of
  its own, compared with Marten's for both stream identities. A save puts the session's values on its events
  (`correlationId`, `causationId`, `lastModifiedBy`, `setHeader`), and an event wrapped by the application
  (`session.events.buildEvent(data)`, Marten's `BuildEvent`) keeps its own id, timestamp, correlation id, causation
  id and user name; a header of the session's wins over the event's of the same key, as in JasperFx. **A change of
  the metadata settings on a schema that has the function is migrated,** as Marten migrates it (the next
  paragraph but one; until that push it was refused by #32's shared-database startup check). **Event type
  names:** `events.namingStyle` (`CLASSIC_TYPE_NAME`, the default; `SMARTER_TYPE_NAME`; `FULL_TYPE_NAME`, the
  class's canonical name, which no .NET name can equal), `mapEventType`, `mapEventTypeWithNameSuffix` and
  `mapEventTypeWithSchemaVersion`, Marten's four. **A type is named by the style in force where it is registered,
  as in Marten:** set the style before the types. Two types may be mapped to one alias (#7's refusal is lifted, as
  Marten has none): a read picks between them by the row's `mt_dotnet_type` (Marten's alt-mapping swap,
  `EventRegistry.registeredMappingForJavaName`). Nothing is scanned; a sealed type registers what it permits. A
  generic event class has one name whatever its type argument, so each closed form is a class of its own.
  **Indexes:** `enableUniqueIndexOnEventId` (`idx_mt_events_event_id`), `enableEventTypeIndex`
  (`idx_mt_events_event_type_seq_id`) and `ignoreIndex(name)`, which hands the name to the eight event tables
  Marten hands it to, so a migration by either runtime leaves an index somebody else made alone. Stream keys,
  event type names, header names and metadata values are bound parameters (`EventInjectionRegressionTests`).
- **Tombstones (#43, fourth of six pushes, `docs/marten/EVENTS.md`):** a failed save has rolled its events back
  and kept the sequence numbers they drew. **For every number the session read from the server's answer the store
  writes Marten 10.7.0's tombstone:** an event at that `seq_id` with `version` the same number, `type` `tombstone`,
  `mt_dotnet_type` `JasperFx.Events.Tombstone, JasperFx.Events`, data `{}`, `timestamp` `-infinity`, the session's
  tenant and no metadata, under the store's tombstone stream (a row of `mt_streams` at version 0 with no type: an
  id picked per store under Guid ids, `mt_tombstone` under string keys). `Tombstone` is in `net.jasperfx.events`,
  and **its stored names are .NET's** (the lead's answer: a JasperFx type both runtimes have, so the row equals
  Marten's whole; the same will hold for `Archived`); a store that never wrote one reads the row by its stored
  name, as Marten does (a type name ending in `.Tombstone`). The write is Marten's: in the background, never
  awaited (a virtual thread, `marten-tombstones`, a connection and a transaction of its own, one round trip),
  attempted four times (pauses of 50, 100 and 250 ms), and a write given up is told to
  `StoreObserver.tombstoneWriteFailed`. **`DocumentStore.close()` waits for the writes in flight** with the HiLo
  prefetches (`BackgroundWork` in `.storage`: one list of the store's threads, one deadline), which Marten's
  disposal does not (marten#6453); a store already closed writes none; the cleaners that restart the sequence
  wait first. **Never a tombstone for a guessed number** (the lead's answer on the node). A save the server
  refuses in a statement behind its append has its numbers filled too, as on Marten (#54, the owner, 2026-12-27; it was a
  gap until then): pgJDBC drops the answers of a refused round trip, so weasel's own result handler (`AnswerKeeper`)
  keeps them, **only for a page in which a statement stands behind the first append** (`SequenceAnswers` states the rule);
  a save whose append is its last statement is sent as it always was. A connection that does not unwrap to pgJDBC's, or a
  driver whose internal classes do not link, takes the ordinary path and keeps the gap. A save that a replay stored
  leaves the replaced attempt's numbers unfilled, as Marten. Of every unfilled number the observer is told
  (`eventSequencesUnfilled(events, sqlState)`). No tombstone stream is written
  with nothing under it. The events of a failed save keep their numbers until the session saves again.
- **Schema changes are migrated, not refused (#43, a push of its own after the fourth,
  `docs/marten/STORE_OPTIONS.md`):** the owner, 2026-12-25: "the jvm should migrate the metadata changes. In all
  cases, all database schema objects should be created or migrated by the jvm version of weasel". An
  `mt_quick_append_events` in another form than the store's own (another store's, or this store's under earlier
  event settings) stops nothing: the store's migration replaces it as Weasel on .NET does (every form the catalog
  holds dropped with `cascade`, the store's created), **on an apply and at the first use of the event storage
  under the store's `autoCreate`** (`CREATE_ONLY` refuses the update with weasel's `SchemaMigrationException`,
  `NONE` migrates nothing at first use), and no column or row changes: the four metadata columns are on `mt_events`
  whatever the settings. `SharedDatabaseMismatchException` is gone; the one startup check left is the session
  timeout. The assert reports the delta (weasel's `DatabaseValidationException`), and the store adds the form
  found, the form expected and the .NET settings that give its form (`DatabaseValidationException.withNote`).
  **The observer is told** when a migration replaced another form: `StoreObserver.eventAppendFunctionReplaced(found,
  expected)`, once per such migration, through weasel's `DatabaseBase.migrationApplied` hook. **The requirement on
  a shared .NET store stays** (the same event settings), with the measured consequence (Marten 10.7.0): each
  store's migration replaces the other's form, and the store whose form is gone fails its next append over 42883
  (`MartenCommandException` there, weasel's `CommandException` here) until it migrates again; no event is lost.
  **A changed stream identity is not migratable on either runtime** (42804 on the foreign key from `mt_events`;
  Marten's apply fails with `MartenSchemaException`, the JVM's over the same SQLSTATE, nothing half applied). The
  twins of Marten's `Bug_2103…should_add_new_metadata_table` and
  `always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created` assert the
  migration. Marten's second test ends with the first store's assert passing, and is green: its stores register no
  event type, and a Marten store's migration holds the event store only while it is active (`EventGraph.IsActive`);
  with a type registered that assert fails over the function (measured through the console's `two-store-apply`;
  JasperFx/marten#6459).
  The JVM store always holds the event store (#32), so its twin stops before that step and a test beside it pins
  what the first store is left with. The finding is `interop/README.md`'s twelfth.
- **The `Quick` append mode and the exclusive lock on concurrent appends (#43, sixth of the node's pushes,
  `docs/marten/EVENTS.md`):** `events.appendMode(EventAppendMode.QUICK)` and
  `events.useExclusiveLockOnConcurrentAppends(true)`, Marten's two settings. The default stays
  `QUICK_WITH_SERVER_TIMESTAMPS`, and `RICH` is refused when the options are built (no rich append). **Under `Quick`
  the function is Marten 10.7.0's of that mode:** no `timestamps` parameter, and `now()` for each event. **A start
  is Marten's routing** (`QuickEventAppender`): the stream's row (`insert into mt_streams (id, type, version,
  tenant_id)`) and one insert per event with Marten's columns in Marten's order, each ending
  `nextval(…)) returning seq_id` (marten#5454), in the save's one composite. Only an action that is a start takes
  it (a `startStream`, and the events of a fetch for writing of a stream that is not stored); everything else is one
  call of the function. So a start keeps the store's clock, or the timestamp the application set on an event, and
  an append carries the server's time whatever the application set, as in Marten (compared both ways). A start of
  a stored stream is refused by the streams' key (23505), is still `ExistingStreamIdCollisionException`, and draws
  no sequence. **A failed start's numbers are filled as an append's are,** whether the session read
  every answer or the server refused the round trip (#54), as on Marten (measured; `interop/README.md`'s thirteenth
  finding). **The exclusive lock** is `for update` where the
  default is `for no key update`, in the function's body and in the lock statement of a save with several
  streams, Marten's two places; it conflicts with the key-share lock of a foreign key, which the default does not.
  **Both settings are in the function,** so changing either is a migration that replaces the function and nothing
  else (compared with Marten's own migration of the same schema, the rows unchanged and read by both), and a .NET
  store on the same schema holds the same values. JasperFx's `AppendModeAxis` `Quick` runs as four compliance
  leaves (`QuickAppend…Compliance`, in the default leaf's schema with `_quick`; the two facts that override a
  timestamp on an append are skipped, as on Marten). The event test classes that Marten runs once per append mode
  are abstract with a leaf per mode (`AppendModeContext`; the `Quick` leaf is `Quick<Class>` in `<schema>_quick`),
  on `OneOffConfigurationsContext.configureEveryStore` in `marten-test`.
- **Reads of a stream, of its state and of one event (#44, first push, `docs/marten/EVENTS.md`):**
  `session.events.fetchStream(id | key)`, the same up to a `version`, and with Marten's three bounds in Marten's
  order (`version`, `timestamp`, `fromVersion`; 0 and null are no bound, and Kotlin names them);
  `fetchStreamState(id | key)`, which returns a `StreamState` (`net.jasperfx.events`, a Java record) or null; and
  `load(eventId)` / `load(eventType, eventId)`, Marten's `LoadAsync`. On a query session and a document session
  alike. **Each is Marten 10.7.0's statement in one round trip** (Marten sends one command for each too, measured),
  and a read-committed session holds no connection afterwards. A stream read leaves out archived and skipped
  events; **a stream's state and an event by its id leave neither out,** as in Marten: an archived stream has a
  state that says so, and an id names one row, archived, skipped or not (under conjoined tenancy a row of the
  session's tenant: #47, below). A bound that is not zero is compared as it is
  (a `version` of -1 reads nothing). The timestamp bound is an `Instant`, inclusive, bound as text for
  `?::timestamptz` and cut to microseconds as Npgsql cuts it; it is a filter and not a cut. A state's
  `aggregateType()` is found among the aliases the store has written and the aggregates of its projections, and is
  null when the store cannot place the alias, never an error. `load(eventType, eventId)` registers the type first,
  as Marten does, and an event of another type is `ClassCastException` (Marten: `InvalidCastException`), naming the
  classes and never the data. A read is a first use of the event storage: it creates the tables under the store's
  `autoCreate`, and under `NONE` fails with the driver's `SQLException` over 42P01, as Marten lets Npgsql's
  through. `fetchStreamState` of the other identity's id has Marten's two results (null for a key on a store of
  Guid ids, with nothing sent; `IllegalStateException` for a `UUID` on a store of string keys), by the owner's
  answer on the node (follow Marten; the guard Marten lacks is JasperFx/marten#6462, named by the tests that pin
  the results). The finding is `interop/README.md`'s fourteenth.
- **Event reads in a batch, and query plans (#44, second push, `docs/marten/EVENTS.md`):** `batch.events`
  (`BatchEvents`, Marten's `IBatchedQuery.Events`) has `load(eventId)`, `fetchStreamState(id | key)` and
  `fetchStream` with the session's overloads; each enlists the statement the session's call sends, and the batch
  sends them with its document reads in one composite and one round trip (Marten: one command, measured). A
  `fetchStream` with the other identity's id is refused at the call, where Marten 10.7.0 fails the whole batch at
  its execute over 42883 (measured). The batch's `execute()`, not the call that enlists a read, is the first use
  of the event storage. **Query plans are the reusable form of a query** (no compiled queries): `QueryPlan<T>` and
  `BatchQueryPlan<T>` (`net.jasperfx.marten`, Marten's `IQueryPlan<T>` and `IBatchQueryPlan<T>`, functional
  interfaces, so a plan can be a lambda in Java), run by `session.queryByPlan(plan)` and
  `batch.queryByPlan(plan)`. `FetchStreamPlan` and `FetchStreamStatePlan` (`net.jasperfx.marten.events`) are
  Marten's two, each both kinds of plan, with every bound carried alone and in a batch. Marten's `QueryListPlan<T>`
  waits for the query model. There is no typed `load` in a batch, as in Marten.
- **A query over the events of every stream (#44, third push, `docs/marten/EVENTS.md`):**
  `session.events.queryEvents(EventQuery)` is Marten's `QueryEventsAsync(EventQuery)` and answers a `PagedEvents`
  (the page's events by sequence, the total across every page, the page number and size). `EventQuery`,
  `PagedEvents` and `EventQueryFilter` are JasperFx's, in `net.jasperfx.events`, pure Java; **the query is
  immutable and made by a builder** (`EventQuery.builder()`), where JasperFx's has settable properties. The
  filters are Marten's, combined with AND: the event type names (one name and a list, one filter), the stream as
  text, the correlation id, the causation id, the user name, the tenant (in place of the session's), and inclusive
  windows of time and of sequence. **The count and the page are Marten 10.7.0's two statements, in one composite
  and one round trip** (Marten sends two commands, measured), with Marten's `where` in Marten's order. Archived
  events are left out; skipped events and tombstones are returned, as in Marten. **A filter the store cannot honor
  is refused, never ignored:** one on a metadata column the store does not write is
  `UnsupportedOperationException` naming the filter, before anything is sent (JasperFx's
  `AssertFiltersAreSupported`). **The stream filter is read by its shape, as Marten reads it:** `GuidText`
  (`.events`, internal) is .NET's `Guid.TryParse`, checked against a table measured on .NET; a text of the other
  identity matches nothing and sends nothing, where Marten compares a member of the event's body. On a store of
  string keys that includes a key that is a Guid's text (Marten's result, measured, kept by the owner's answer on the node; JasperFx/marten#6461). A
  page number below 1 is page 1; a negative page size is `IllegalArgumentException` at the call, where Marten
  fails after its count over 2201W. Under conjoined tenancy a stream, a state and a query are the session's
  tenant's, as in Marten (measured); `load(eventId)` is too, where Marten's is anybody's (#47, below). The tag
  filters are #51's, and there is no query in a batch, as Marten has none.
- **A declared stream id type on the reads (#44, fourth push, `docs/marten/EVENTS.md`):** what the writes take,
  the reads take (the lead's answer on the node). `fetchStream` with every bound, `fetchStreamState` and
  `aggregateStream`, the same reads in a batch, and `FetchStreamPlan` / `FetchStreamStatePlan` take a `UUID`, a
  `String` or a value of a type declared with `events.streamIdType(...)`, and read the stream the wrapped value
  names, in the one round trip of the read by that value. **Any other value where the stream id is expected is
  refused at the call** (`IllegalArgumentException` naming the type, never the value) before anything is sent; a
  plan holds no store and is refused where it is run. The price, measured on the node's issue: calls that are
  compile errors against the `UUID` and `String` forms alone (a number, an event, a list of ids where the id is
  expected) compile and are refused at run time; no call shape reads another stream. One event is loaded by a
  `UUID` only. The fetches take it too (#48).
- **An event loaded by its id is the session's tenant's (#47, `docs/marten/EVENTS.md`):** the owner ruled the
  unfiltered load a bug, here and in Marten. Under conjoined tenancy `load(eventId)`, `load(eventType, eventId)`
  and a batch's `load(eventId)` send `where d.id = ? and d.tenant_id = ?`, the session's tenant bound as the
  document `load` binds it: an event of another tenant is null, as an id no event has, and the default tenant's
  session reads the default tenant's events only. One round trip each, and one for a batch. With single tenancy
  the statement is unchanged. **A deliberate difference from Marten 10.7.0 until JasperFx/marten#6464 ships:**
  Marten's statement is `where id = ?` and nothing else. `EventReadTenancyInteropTests` asserts both halves by
  name, so it fails on the Marten release that has the fix: make the answers equal again then.
- **Live aggregation within bounds, and strong-typed aggregate ids (#46, first push, `docs/marten/EVENTS.md`):**
  `session.events.aggregateStream(type, id | key)`, the same up to a `version`, and with Marten's four bounds in
  Marten's order (`version`, `timestamp`, `state`, `fromVersion`; 0 and null are no bound, and Kotlin names them),
  and `aggregateStreamToLastKnown(type, id | key[, version, timestamp])`, Marten's `AggregateStreamAsync<T>` and
  `AggregateStreamToLastKnownAsync<T>`, each also by a declared stream id type. **Each is one round trip, the
  bounded stream read of #44:** there is no second read path. With no event in the bounds the answer is the
  `state` as handed over (null without one); **a `version` past the last event read is null,** as in Marten; the
  last known aggregate is found by one forward fold in memory and a second up to the last position where the
  aggregate existed. The stream's id and the version of the last event applied are written to the aggregate's
  settable id and version members; a type with no id member, or one the store cannot use as a document id, is
  aggregated and left as the fold made it, and **no document table is made for a type that is only aggregated
  live.** **An aggregate's id may be a type wrapping the stream's id** (the document id rule): live aggregation
  writes the wrapped id, an inline snapshot is a document keyed by it (loaded by the wrapped id, stored in the
  column of what it wraps), and a fetch for writing returns the aggregate with it. **Marten has no live
  aggregation of several streams in one round trip,** so neither has the JVM. An aggregate with conventional
  methods and no id member carries `@Aggregate` for the KSP processor. The processor reads two `apply` overloads
  on `EventEnvelope<A>` and `EventEnvelope<B>` as two handlers (it compared signatures without type arguments).
- **Handlers of an aggregation: the wrapper, the session and asynchronous code (#46, second push,
  `docs/marten/EVENTS.md`):** one evolver per aggregate type (`AggregateEvolver` in `.events`, internal) serves live
  aggregation, inline snapshots and the fetch for writing. A synchronous one (an explicit `evolve`, conventional
  methods) is called directly. **An asynchronous one is run to its end on the calling thread before the next event
  is applied:** a projection that overrides `evolveAsync`, or a generated `AsyncEvolver`
  (`net.jasperfx.projections`, pure Java, a `CompletionStage`), which every `SuspendEvolver` of `jasperfx-kotlin`
  now is, so `marten` runs `suspend` handlers with no coroutine dependency of its own. What a handler throws comes
  out as thrown. The session a handler asks for is a `ProjectionSession` over the calling session (its identity
  map, its tenant; a load is a round trip of its own). `evolve` is handed every event in its wrapper, so Marten's
  `ApplyMetadata` and `DetermineAction` have no twin; `ActionType.StoreThenSoftDelete` and `UnDeleteAndStore` cannot
  be said. A type's own `evolve` / `evolveAsync` (Kotlin, through KSP) is aggregated with no registration; a Java
  aggregate's logic is a registered `SingleStreamProjection`. **The store knows an unregistered aggregate at its
  first use, never at startup** (the lead's answer on #46, on #29's decision that generated-evolver discovery at
  startup is not ported): `projections.aggregateTypes` holds the registered types only, and the shared fact
  `self_aggregating_types_are_auto_discovered` is out of scope. There is no self-aggregating type from plain Java.
- **Which conventional method an event reaches, and an ending event (#46, third push, `docs/marten/EVENTS.md`):**
  measured on Marten 10.7.0 first (the console's `aggregation-calls`, `AggregationEdgeInteropTests`: 135 streams
  folded and stored by both runtimes, the same answers and rows), and the KSP processor generates Marten's answer.
  **The most specific handled type wins, and a class before an interface, whatever the order of the declarations.**
  An event with a `create` and no `apply` calls nothing once the aggregate exists; one with an `apply` alone builds
  the aggregate through its no-argument constructor. **A `create` and an `apply` of related event types have two
  answers, as in .NET:** on a self-aggregating type the first handled type an event matches owns it, for the
  create and the apply alike; on a projection class the creates are asked while there is no aggregate and the
  applies once there is one (`Emitter` in `jasperfx-ksp`; `JvmConventionTests`). **An ending event** (a
  `shouldDelete`, `@DeleteOn`, an explicit `evolve` returning null) **ends the aggregate where it stands, and the
  events behind it go on**, live and inline: a save that ends with it deletes the document, one with events behind
  it stores what they made. **A soft-deleted snapshot type built by conventional methods is taken** (the JVM
  refused it until this was measured): the ending event marks the row, and a later event is applied onto what the
  marked row held, as in Marten. Marten's snapshot lifecycle tests are `SnapshotLifecycleTests` in `:marten:test`.
- **Aggregation with a .NET store on the same schema (#46, fourth push, `docs/marten/EVENTS.md`):** for Guid ids
  and string keys, under both append modes, both runtimes give the same live aggregate, the same aggregate within
  every bound and the same last known aggregate of streams either wrote or both wrote in turn, and leave the same
  snapshot row after each save (`AggregationInteropTests`, four parity shapes). A strong-typed aggregate id is
  the wrapped value in the `id` column and `{"value": …}` in the JSON from both. Such an id is a DCB
  tag type of both stores by default (#51). The finding is `interop/README.md`'s sixteenth.
- **Inline projections beyond a single stream (#50, `docs/marten/PROJECTIONS.md`):** the store's
  `ProjectionOptions` extends JasperFx's `ProjectionGraph`, so every projection is a named, versioned source of one
  graph, a single-stream one included (`SingleStreamSource`, `.events`, internal), and built options are fixed.
  `projections.add(projection, lifecycle)` takes a multi-stream or an event projection, `addProjection` a bare one
  (a lambda, which should be named); `snapshot` takes a callback for the name, the version and the options. A
  projection's published types are document types of the store; a version above 1 has a table of its own
  (`mt_doc_<alias>_2`). A document an `apply` or a `project` body stores is declared with `registerPublishedType`, as
  Marten needs too. **A save runs its inline projections after its events are prepared and before the composite is
  built, in registration order:** a multi-stream projection adds one load for all its documents (none when the identity
  map holds them), an event projection nothing beyond its own reads. The handler's type is `ProjectionOperations`
  (`.events`), a `DocumentOperations`: the reads and queued writes of a `DocumentSession`, which now extends it, with
  no `saveChanges()`. A failed save takes back whatever its projections queued. **Events are serialized when the
  composite is built,** so what an event projection's `enrichEvents` changed in an event's data is stored, as in Marten
  (measured). `enrichEvents` of a multi-stream projection does not run inline, on Marten either. **Appending events from
  an inline projection is refused,** where Marten 10.7.0 saves and loses the event (measured). **A fan-out keeps every
  child** where JasperFx 3.38.1 loses some (jasperfx#1521), in `EventSlice` alone (the owner, 2026-12-26: "Keep every
  child"). An `EventProjection`'s `schemaObjects` are part of the event store's schema, after `mt_quick_append_events` as in
  Marten. A message an inline side effect publishes goes nowhere until there is an outbox. The asynchronous lifecycle is
  refused until the daemon.
- **Inline flat tables (#50, second push, `docs/marten/PROJECTIONS.md`):** a `FlatTableProjection` registered inline has
  its table and one function per projected event type in the event store's schema, with Marten 10.7.0's names and text
  (`FlatTables`, `.events`, internal, compiled when the store is built), and each event is one statement in the save's
  composite: no round trip. **An event type that maps only some of the columns only updates** (marten#4255), so a table
  needs one that maps them all. A `setValue` is an escaped literal in the function (Marten does not escape it,
  marten#6466); every other value is a bound parameter, bound as a duplicated field binds it (`ColumnValue` in
  `.storage`, which `DuplicatedField` uses too). `ConfiguresFlatTable.configureTable(table)` hands a projection the
  weasel table for an index, a default or a column type. Where the JVM differs (marten#6468, each measured): a name
  with upper-case letters is quoted, where every save of such a table fails on Marten; the statements exist under
  `AutoCreate.NONE`; and two event types that would share a function are refused when the store is built, where Marten
  writes both with the mapping of one of them (the owner, 2026-12-26: "do not recreate the Marten bug").
- **Tags: types, tables, writes and reads (#51, first push, `docs/marten/DCB.md`):** a tag type wraps one `UUID`, `String`,
  `int`, `long`, `short` or `LocalDate` (`events.registerTagType(type[, suffix])`), and the store also finds the strong-typed ids
  of its aggregates and the types of `@DcbTag` members (`autoDiscoverTagTypes`, on as in Marten 10). **The storage is Marten
  10.7.0's default, tag tables:** `mt_event_tag_<suffix>`, `mt_dcb_tag_version` with its sequence, and a parameter of
  `mt_quick_append_events` for each type, so both stores of a shared schema name the same types in the same order.
  An event is tagged by hand (`buildEvent(data).withTag(…)`), by its members or by a rule (`tagWith`, `tagEventsBy`), and a tag of
  an unregistered type is refused. A tagged save is one round trip, and writes the version rows of its tags last, in one
  order (`dcbConflictScope` says which). `queryByTags`, `aggregateByTags` and `eventsExist`, on a session and in a batch, and
  the tag filters of `EventQuery`, are one round trip each. **Marten's bugs are not copied:** `eventsExist` over two tag
  types, the two extreme days, and a second tag through `forTenant` (each measured, `interop/README.md`'s twentieth finding).
  **A version row's tenant (the owner, 2026-12-26):** conjoined, the stream's, and a boundary's the tenant of the session or
  `forTenant` session that fetched it, where Marten 10.7.0 writes the outer session's (JasperFx/marten#6484); with single tenancy the
  session's, as Marten, so two sessions naming different tenants both commit (JasperFx/marten#6485). The append names its
  tag parameters, so a function with the types in another order never swaps two tags.
- **Fetch for writing by tags (#51, second push, `docs/marten/DCB.md`):** `session.events.fetchForWritingByTags(type, query)`,
  alone and in a batch, returns an `EventBoundary<T>`: one round trip, the version rows first and then the events. **The
  check is part of the save's own composite,** in the one ordered pass that moves the save's version rows, so it costs no
  round trip, crossed decisions end in a `DcbConcurrencyException` and never in a deadlock, and an append in flight below
  what a decision read still conflicts. The exception names the tags, the sequence and the event type, from one read after the rollback.
  A stream identity tag, or `forAggregate`, names the stream an event goes to. A boundary aggregate from plain Java is a registered
  projection. **A failed save made again is the same save,** where Marten 10.7.0 stores its events twice (measured).
- **The values of a tag (#51, third push, `docs/marten/DCB.md`):** `store.advanced.fetchTagValues(TagValueQuery)` lists the
  values of one tag type that have events, with their counts and sequences, a page at a time in the order of the column's
  type, in one round trip. Every ledger fact of the node is ported but one, which is out of scope. `hstore` storage stays a node of its own: the
  reason to port it is a .NET store that already uses it (the findings are in `DCB.md`).
- **Metadata, soft delete and hierarchies (#37, `docs/marten/DOCUMENTS.md`):** the table has Marten 10's metadata
  columns with Marten 10's defaults: `mt_version`, `mt_last_modified` and `mt_dotnet_type` on, `mt_created_at`,
  `correlation_id`, `causation_id`, `last_modified_by` and `headers` opt-in. A member annotation
  (`@LastModifiedMetadata`, `@CreatedAtMetadata`, `@TenantIdMetadata`, `@SoftDeletedMetadata`,
  `@SoftDeletedAtMetadata`, `@DocumentTypeMetadata`, Marten's names; `@CorrelationIdMetadata`,
  `@CausationIdMetadata`, `@LastModifiedByMetadata`, `@HeadersMetadata`, the JVM's own) or `metadata(m -> …)` maps a
  member and turns its column on; there are no marker interfaces. A write puts the session's values into the
  columns and onto settable members before the document is serialized; a load reads each column into its member.
  `session.metadataFor(document)` reads the row. A soft-deleted type (`softDeleted()`, `@SoftDeleted`,
  `allDocumentsSoftDeleted()`) keeps its row on `delete`, marked; a load by id returns it, any write brings it back,
  and `hardDelete` removes it. A hierarchy (`addSubClass`, `addSubClassHierarchy`) is one mapping and one table with
  `mt_doc_type`; a sub-class shares the root's identity map and version, and one nobody registered is refused.
  Nothing is scanned: `addSubClassHierarchy()` takes what a sealed type permits.
- **Metrics and trace context (#15, `docs/micrometer/README.md`):** `critterstack-micrometer` keeps Marten 10.7.0's
  metric names and adds the JVM's own for commands and flushes. **No stream id, tenant id, document id or body is a tag,
  a span attribute or an error text,** but for Marten's `tenant.id` on `marten.event.append`, the event's own tenant (the
  owner, 2026-12-26), which an application with many tenants drops with a `MeterFilter`. A failed command's span gets a
  stand-in error without the exception's message. A save or a command is one observation up to its outcome; one in a
  transaction somebody else ends is `handed_over` when it returns. The observation opens no scope. **Every command and
  save ends in exactly one of `StoreObserver`'s `committed`, `commandHandedOver` or `commandFailed`**, a handler's
  `Error` (rethrown as it was, never re-run) and a held transaction refused at `COMMIT` included
  (`StoreObserverOrderTests`); `fetchedForWriting` carries Marten's `events_replayed`. The trace id is the correlation id, and the causation id is Marten's form, the W3C
  `traceparent` of the current span's parent (`00-<trace id>-<parent span id>-<flags>`; the owner, 2026-12-26: "Use
  Marten's full parent"); OpenTelemetry's bridge gives no parent for an unsampled span.
- **Spring Modulith (#13, `docs/spring/README.md`):** the starter `critterstack-spring-boot-starter-modulith`, in modes B and
  C. **Modulith's publication inserts ride the command's composite, on by default:** three round trips whatever the number
  of events and listeners (`critterstack.modulith.fold-in=false` leaves them to Modulith). The store writes only the
  publications of the event it is publishing on that thread; everything else is Modulith's repository, through a JDK
  proxy, because Kotlin's `by` forwards no Java default method. `StoreEventSerializer` writes every publication with the
  store's JSON and the context's `JacksonModule` beans, on a mapper of its own (`StoreSerializer.withModules`). A
  registry whose rows cannot be in the store's transaction (MongoDB, Neo4j, JDBC on another `DataSource`) is refused at
  startup; JPA's is accepted without the fold-in. The table is Modulith's, never the store's migration's.
- **What is published, and how (#13, `docs/spring/README.md`), the owner's decisions of 2026-12-26:** "Yes to both, but
  base `StreamEvent` more on the `IEvent<T>` types from JasperFx.Events. Let's keep the naming and shape identical to
  Marten and JasperFx.Events as much as possible in all cases. Let's make the notification work through the same
  IDocumentSessionListener plugin mechanism that we do for Marten and Marten + Wolverine today. That sets us up for
  being able to support multiple outboxes".
  - **Every save in a Spring transaction publishes:** mode C's bound session, and `execute` and `handle` in modes B and C.
    A session opened from the store does not.
  - **The event itself is published, and its `EventEnvelope<T>` beside it** (there is no `StreamEvent`), so a listener is
    `on(OrderPlaced)` or `on(EventEnvelope<OrderPlaced>)`; a row is written only for one somebody listens to. An envelope's
    version is 0 before the save of a plain append, JasperFx's "not known yet"; one read back from its publication reads
    it from the store, lazily and at most once.
  - **The one mechanism is `DocumentSessionListener`:** `PublishIncomingEventsBeforeCommit` (Wolverine.Marten's name) reads
    `session.pendingChanges.events()` (Marten's `GetEvents()`). The pipeline's own `EventSink` is gone. The starter puts
    every `DocumentSessionListener` bean on the pipeline's sessions and on the bound session, never on the store; another
    outbox is another bean.
  - A decider's event is published as the class registered under its name, and an unregistered name refuses the save,
    only where a listener asks for the events. A save that failed, in a listener or in the database, keeps the
    transaction it is part of from committing, also when the caller catches the exception.
- **Ambient-transaction guard:** an owned-mode command inside an active Spring transaction on the same DataSource fails fast by default; opt out with `PipelineOptions.allowAmbientTransaction` (spike 2 Q6; confirmed by Jeremy).
- **Optimistic version conflicts:** re-run inside the command pipeline by default (spike 2; confirmed by Jeremy).
- **Store-owned outbox:** planned, but after the early waves, which focus on storage and persistence first. When built it copies Wolverine's design with a single commit; see "Framework integration" below for how outboxes join the unit of work.

## Query DSL spike (#28; pull request #45, not reviewed yet)

A spike, kept in a pull request of its own for the owner's review: **nothing in this section is decided until that
review.** `docs/spikes/query-dsl/FINDINGS.md` has the verdict (go), the measurements and every choice the owner can
overrule; `docs/spikes/query-dsl/LINQ_TRANSLATION.md` writes the 214 facts of the nine `Linq*Compliance` suites in
the API, from Kotlin and from Java.

- **Where:** `net.jasperfx.marten.query` in `marten`, a slice of Marten 10.7.0's member and filter model on the
  store's own `StoredMembers`. It changes nothing in the storage, the sessions, the events or the migrations; the
  entry point is an extension (`session.query<T>()`) and a static function (`Queries.query(session, type)`).
- **The forms:** Kotlin names a member by a property reference with infix operators
  (`Target::inner / Inner::number gt 5`), Java by a method reference through `Members.member(…)`, overloaded by
  what the getter returns (`member(Target::getInner).then(Inner::getNumber).gt(5)`); both have a string path. No
  compiler plugin, no KSP, no generated class.
- **Equal to Marten's, or refused:** 99 queries give Marten 10.7.0's whole statement and rows
  (`QueryDslInteropTests`, and `DocumentQueryTests` against the answers kept under `marten-10-linq/`). A shape
  outside the slice is refused with `UnsupportedOperationException`, never written as SQL nobody compared.
- **Proposed, not built:** the members marked `@ProposedQueryApi` refuse at the call. They exist so that the
  translation table compiles from both languages; their SQL is not written.
- **Run it:** `./gradlew :marten:test --tests 'net.jasperfx.marten.query.*'`,
  `./gradlew :interop:test --tests '*QueryDslInteropTests'`,
  `./gradlew :marten-javac-it:test --tests 'plainjava.PlainJava*Query*' --tests 'plainjava.PlainJavaLinqShapes*'`,
  `./gradlew :spikes:jmh -Pjmh.includes=Query`; after the two shape tests,
  `python3 docs/spikes/query-dsl/translation/generate.py --check`.

## Framework integration (Jeremy, 2026-12-21)

Settled in the framework-integration conversation; "Hand these decisions on to the spike repo's CLAUDE.md file now".
Items marked *recommendation* were proposed and kept but not confirmed separately.

- **Principles.** "In all cases, we should be optimizing to minimize database round trips. That philosophy has
  served us well in the .NET Critter Stack": in every transaction mode and every integration. Best practice on
  avoiding unnecessary commits goes into AI skills for the JVM rather than runtime machinery.
- **Frameworks.** Spring Boot 4 is the only framework integration at first. A Quarkus extension is a low-priority
  item ("move on with only Spring Boot integration at first"). How it would be hosted, and a JTA guard in core,
  are deferred with it.
- **Starter transaction mode** (`critterstack-spring-boot-starter`, #12). The default is owned (mode A), as in plain Java ("Keep A as default"). Spring-started
  (B) and joined (C) are opt-in. *Recommendation:* they are the values `spring-started` and `joined` of
  `critterstack.transactions.mode`, with no automatic `participate` mode. The starter refuses mode A with
  `PublishIncomingEventsBeforeCommit`, because mode A writes phantom publications (spike 2 Q4). The ambient guard's message names the
  property and both opt-in values. A JPA fault matrix (spike 2's, against `JpaTransactionManager`) gates offering
  mode B to JPA apps; #14 measured it (`docs/spikes/02-transaction-ownership/JPA_FINDINGS.md`), and the owner decided
  (2026-12-26): "Offer B with warning". The starter accepts a `JpaTransactionManager` in both opt-in modes and logs a
  warning at startup when mode B meets open-in-view, which keeps a dead connection for every retry.
- **What the starter configures** (#12, `docs/spring/README.md`). One store, on the application's one `DataSource` or on a
  pool of its own (`critterstack.datasource.url`, mode A only); a second store is the application's own bean with
  `defaultCandidate = false`. Properties hold what differs between deployments. What decides how the code reads the data
  (identity, tenancy, JSON names, mappings, projections) is set in code, by `StoreOptionsCustomizer` beans, which win over
  the properties. The schema is applied by a Boot database initializer (`critterstack.schema.on-startup`: `apply`,
  `assert` or `none`), after Flyway's, through the store's own migration only. The endpoint is read-only. What cannot
  work is refused at startup (`CritterStackConfigurationException`) and explained by a failure analyzer.
- **Sessions.** `DocumentStore` and the command pipeline are singletons.
  - **Mode A:** explicit sessions; one `saveChanges()` is one composite and one round trip.
  - **Handler workflow:** the pipeline passes the session or stream to the handler as an argument, Wolverine-style.
  - **Mode C:** a transaction-bound `DocumentSession` proxy (`TransactionSynchronizationManager.bindSynchronizedResource`),
    flushed once in `beforeCommit`: `TransactionBoundSession` in `critterstack-spring` (#11, `docs/spring/README.md`),
    on marten's `JoinedSession`, which is for framework integrations and not for applications. A mid-transaction flush
    is an explicit `saveChanges()`; there is no auto-flush before queries. The proxy throws outside a transaction, and
    a failed flush fails the commit. A `beforeCommit` callback must never throw a Spring `TransactionException` (Spring
    then does not roll back), and pgJDBC's `commit()` returns normally when the server rolled back (both measured).
  - **No request-scoped session** (unlike Marten's `AddScoped`). The proxy is registered only in mode C. In mode A a
    `FailureAnalyzer` explains the alternatives.
- **Outboxes.** A Wolverine-style outbox of the store's own is planned ("That's always going to give us the most
  performance"). The early waves focus on storage and persistence first. Marten's `IStorageOperation` concept is the
  seam any outbox, the store's own or a third party's, uses to join the unit of work in the same composite. Here that
  is `StorageOperation` in `weasel/src/main/kotlin/net/jasperfx/weasel/Operations.kt`, and the Modulith fold-in
  already uses it.
  - **Spring Modulith:** the integration (`critterstack-spring-modulith`, split out by #11) ships in the first release,
    for modes B and C. Its session listener refuses a save outside a Spring transaction, and the starter mode A at startup (above). Its fold-in is on by default, guarded by a startup check of Modulith's schema settings (`use-legacy-structure`,
    schema name) and a comparison with each supported Modulith minor (`modulithCompatibilityTest`, run locally; one line of
    `modulithVersions` each). Built by #13. Two upstream Modulith issues (cache the default
    `JsonMapper`; an SPI to defer publication writes into a store's batch) are agreed in principle. They are not
    drafted or filed; filing needs Jeremy's go-ahead.
  - **namastack-outbox** works unchanged in modes B and C (it joins the store's transaction). In mode A it commits
    separately; the docs and a JVM skill say so.
  - **Debezium** is parked as a longer-term issue.
  - *Recommendation:* no first-class integration with any other outbox tool.
- **CritterWatch.**
  - **Module:** a framework-neutral `wolverine-critterwatch` (#17; .NET's `Wolverine.CritterWatch`).
  - **Channel:** the PostgreSQL queue comes first ("PostgreSQL first"). That implies porting Wolverine's binary
    `EnvelopeSerializer`, because the queue's body column carries the binary envelope.
  - **Database:** the agent has its own DataSource for the fleet-wide queue database (`wolverine_queues` by default),
    which is often not the store's.
  - **Transport layer:** the envelope codec and the PostgreSQL queue sender and listener are built as the first
    piece of the minimal Wolverine's transport layer, not code private to the agent.
  - **Timing:** the spike runs right after the Spring Boot starter ("After the starter"). Its target is a JVM process
    in the console's service list answering one command.
  - **Messaging, if built:** CloudEvents plus Wolverine's envelope wire format.
  - *Recommendations:* RabbitMQ then SQS after PostgreSQL; CritterWatch bodies sent as `0x00` + JSON, with pure-Java
    Brotli decoding inbound; CloudEvents matching Wolverine's `CloudEventsMapper` field for field.

## Working rules

- **SQL injection by construction (#1, `docs/security/SQL_INJECTION.md`).** A runtime value reaches SQL only as a
  bound parameter (`appendParameter`, `?`), a name only through `Identifier` / `DbObjectName` (`appendIdentifier`,
  quoted like `quote_ident`), and a literal that cannot be a parameter only through `appendEscapedLiteral`.
  `append(String)` and `SqlText.append` take SQL written in code, never a value. Stored values (tenant ids, stream
  keys) are untrusted. `./gradlew sqlInjectionGate` enforces it (part of `localGate`); a deliberate exception takes a trailing
  `// sql-gate: <reason>`. Port Marten's injection regression tests, with their names, as each feature lands.

- **No shared mutable state in a store (#32, `docs/marten/STORE_OPTIONS.md`).** An application may run several stores
  in one JVM, over several databases or several schemas of one, so a store keeps nothing in a global or a static:
  no `var` and no mutable holder (a collection, a lookup, an atomic, an array, a `ClassValue`) in a Kotlin `object`,
  a `companion object` or at the top level of a file, and no mutable Java static, in `jasperfx`, `jasperfx-kotlin`,
  `weasel` or `marten`. State belongs to an instance the store owns. The one exception is state that cannot differ
  between two stores (a cache derived from its key alone, a handle resolved once): it carries a trailing
  `// shared-state: <reason>`, or one on the line above, and is listed in `NoSharedMutableStateTests` (`:marten:test`),
  which enforces the rule. Two stores sharing a database take different advisory-lock ids unless both keep the
  default store name.

- **No pull requests, no GitHub Actions runners (Jeremy, 2026-12-21):** "No pull requests to the CritterStackOnTheJVM
  repository. Let's do pushes directly to main until I say otherwise. Avoid using GitHub Action runners on that
  project". Push straight to `main`, normally; never force-push. The `CI` workflow is disabled
  (`gh workflow disable CI`): don't re-enable or dispatch it. So **verify locally before every push**, holding
  critterstack's `heavy` resource for the run: **`./gradlew localGate`** (#25). It runs the SQL gate, the database layer
  and the modules on PostgreSQL latest, then both again on PostgreSQL 15; every step runs whatever the others did, and
  it ends with one line per step. It fails when any step failed.

  Report those lines in the commit message or the issue comment. Tell any agent or session started in this
  repository.
- This repository is public. Never commit machine-specific paths, credentials or anything private.
- Measured vs inferred: findings mark anything not measured as *(inferred)*.
- **Nothing gets published (released) until [issue #1](https://github.com/JasperFx/CritterStackOnTheJVM/issues/1) closes:** eliminate SQL injection by construction (values only bind as parameters, identifiers go through a quote_ident-style type, stored values are untrusted, no `${…}` inside SQL strings, a build gate for both quoting styles, fuzz tests, and Marten's injection tests ported with each feature).

## Build & test

**Prerequisites:** Docker, and a JDK 25 (any JDK can launch the Gradle wrapper;
`gradle/gradle-daemon-jvm.properties` and the toolchain find the 25 and run the build on it).
The interop harness also needs a .NET SDK 10 or later on the `PATH`; without one it is skipped with a message and
nothing fails.

```bash
docker compose up -d     # PostgreSQL latest on 15432, PostgreSQL 15 on 15433, Toxiproxy API on 18474
```

The Compose network is named `critterstack-spikes` (not derived from the checkout folder); `Db.network` reads it,
overridable with `SPIKE_DOCKER_NETWORK`. `docker compose up -d --wait` returns once both databases accept connections.

The ports deliberately avoid 5432, so the spikes never touch a local Marten database. Toxiproxy proxies 16432 →
PostgreSQL latest and 16433 → PostgreSQL 15 (`toxiproxy/config.json`). Tests connect as `postgres`/`postgres` to the
`spike` database.

| Command | What it runs |
|---|---|
| `./gradlew localGate` | **the gate of a push** (#25, `gradle/local-gate.gradle.kts`): `sqlInjectionGate`, `databaseLayerTest` and `modulesTest` on PostgreSQL latest, then the two test runs on PostgreSQL 15, each a Gradle build of its own, never with the disruptive tests. `:marten:test` and `:interop:test` run in lanes there (below), one per processor and at most 4; `./gradlew localGate -PtestLanes=1` runs every suite in one JVM. No result of an earlier run is counted. A step also fails when a module that has tests reported none, and says when a test case of its last passed run did not run, by name. Under `build/local-gate/`: `report.md` (each suite's counts and duration beside the last run's, the slowest classes), `durations.csv` (every run so far) and each step's output and list of test cases. The interop harness is still skipped without a .NET SDK, and the gate then says that it did not run |
| `./gradlew databaseLayerTest -PskipDisruptive` | **the database layer's own test run**, part of `localGate`: the low-level database code (command building, batched execution, retries, migrations). Today that is `:weasel:test`; this name stays when the code moves (the list is `databaseLayerProjects` in the root `build.gradle.kts`) |
| `./gradlew modulesTest -PskipDisruptive` | every other module's tests, KSP and javac integration modules and the interop harness included; part of `localGate` |
| `./gradlew interopTest` | the interop harness against released .NET Marten 10 (#24, `interop/README.md`), today `:interop:test`: schema parity through weasel's diff, .NET writes and the JVM reads, the JVM writes and .NET reads. It is also part of `modulesTest`, and the slowest suite there: 9 to 10 minutes in `localGate`'s four lanes, 25 to 35 in one JVM (measured with 4 cores, #25). Add `-Dspike.pg=15` for PostgreSQL 15. Needs a .NET SDK 10 or later; skipped with a message without one |
| `./gradlew :weasel:test` | weasel: spike 1's command builder and the retry classifiers |
| `./gradlew :marten:test` | marten: the store (#32: options, schema layout, apply / assert / AutoCreate, startup checks, cleaning, statistics, two stores, the no-shared-mutable-state scan), the JSON serializer (#31: naming, .NET number and time forms, and the fixture of every member type against Marten's kept answers; no database), sessions (#33, `net.jasperfx.marten.sessions`: opening, the unit of work and the batched query counted on the wire, the identity map, listeners and correlation, the command timeout and the isolation levels, each class in a `sessions_*` schema), document storage (#34, `net.jasperfx.marten.documents`: the mapping with no database, and the storage on a real table in `documents_storage`; #38's numeric ids and HiLo sequences in `documents_numeric_ids` and `documents_hilo`, the prefetch in `documents_hilo_prefetch`; #39's patching in `documents_patching` and `documents_patching_naming`, with `PatchingCompliance` in `compliance_patching`; #40's bulk insert in `documents_bulk_insert`; #41's raw SQL that reads in `documents_raw_sql`; #42's indexes in `documents_indexes`, duplicated fields in `documents_duplicated_fields`, foreign keys in `documents_foreign_keys` and search indexes in `documents_search_indexes`, with `DocumentForeignKeyCompliance` in `compliance_foreign_keys*` and the order of a save's operations in `sessions_operation_ordering`), events (#8, `net.jasperfx.marten.events`: start, append, read and live aggregation in `events_append`, the wire counts in `events_round_trips`, inline snapshots in `events_inline_snapshots` and their wire counts in `events_snapshot_round_trips`, the fetches for writing in `events_fetch_live` and `events_fetch_inline` (#48's in a batch, several at once, the latest and projected aggregates and the handle in `events_fetch_*`, `events_project_latest*` and `events_reading_after_fetch_*`, the write cache in `events_cache_*` with `AggregateWriteCacheCompliance` in `compliance_aggregate_cache`) and their wire counts in `events_fetch_round_trips`, #43's appends that name a version or a lock in `events_append_locks*`, `events_append_expected_version`, `events_append_attribution`, `events_append_start_race`, `events_append_concurrency`, `events_append_occ_gap`, `events_append_zero_events`, `events_append_value_guard`, `events_end_to_end*` and `events_aggregate_repository`, the guards and read failures in `events_stream_guards`, `events_read_failures`, `events_archived_append` and `events_mandatory_stream_type`, declared stream id types in `events_wrapped_stream_ids` and on the reads (#44) in `events_wrapped_stream_id_reads`, the refused expected version in `events_append_refused_version*`, #43's metadata in `events_metadata`, the event table indexes in `events_index_options`, event type names in `events_type_mapping` and the injection regressions in `events_injection`, the tombstones in `events_tombstones`, their background write, the close and the cleaners in `events_tombstones_background` and the numbers a refusal by the server draws, filled in `events_refused_sequences` and left as a gap on a connection that does not unwrap in `events_unfilled_sequences`, and what keeps a tombstone off a number nobody knows in `events_sequence_safety` (#54), the `Quick` append mode in `events_quick_append` and `events_quick_append_time_zone`, the exclusive lock in `events_exclusive_lock_option`, and the classes Marten runs once per append mode again under `Quick` and with the exclusive lock in their schemas with `_quick`, `_lock` and `_quick_lock`, #44's reads of a stream, its state and one event in `events_stream_reads` and `events_stream_reads_quick` and their wire counts in `events_read_round_trips`, the same reads in a batch and the stream query plans in `events_batched_reads` and `events_batched_reads_quick` and their wire counts in `events_batched_read_round_trips`, the queries by an `EventQuery` in `events_query` and `events_query_quick`, every read under conjoined tenancy in `events_read_tenancy`, the wire counts of a load under it (#47) in `events_read_tenancy_round_trips*`, and the queries' wire counts in `events_query_round_trips`, #46's live aggregation within bounds in `events_live_aggregation` and `events_live_aggregation_quick` with its wire counts in `events_live_aggregation_round_trips`, strong-typed aggregate ids in `events_strong_typed_ids` and `events_strong_typed_ids_quick`, the handlers of an aggregation in `events_aggregation_handlers`, projections with an event base type in `events_typed_projections` (#55) and the life of a snapshot (constructors, the id on a base class, when a save reads it, an ending event) in `events_snapshot_lifecycle`, #49's conjoined tenancy in `events_tenancy` and `events_tenancy_quick`, over multi-stream projections in `projections_tenancy` and for documents with no tenant in `sessions_tenantless`, with `ConjoinedEventTenancyCompliance` (in `compliance_conjoined*`), #50's inline projections (`net.jasperfx.marten.projections`) in `projections_multi_stream` and `projections_event` with their wire counts in `projections_round_trips`, and its flat tables in `projections_flat_*` with `FlatTableProjectionCompliance` (in `compliance_flat_table`), #51's tags in `events_tag_storage*`, `events_tag_schema`, `events_tag_reads*`, `events_tag_boundaries*`, `events_tag_values*` and `events_tag_date_style` with `EventTagReadCompliance`, `DcbTagAttributeCompliance`, `DcbTagRuleCompliance`, `DcbTagQueryAndConsistencyCompliance`, `DcbConjoinedTenancyCompliance`, `DcbDateOnlyTagCompliance`, `DcbStreamIdentityTagCompliance` (in `compliance_stream_identity_tags*`), `TagValueListingCompliance` (in `compliance_tag_values*`) and `DcbAppendConditionCompliance` (in `compliance_dcb_*`), with `SelfAggregatingEvolveCompliance` (in `compliance_evolve`), `AutoDiscoveredAggregateCompliance` (in `compliance_auto_discover`), `AggregationConventionCompliance` (in `compliance_aggregation_conventions` for its Inline rows), `StrongTypedIdentityCompliance` (in `compliance_strong_typed*`), `StreamReadCompliance` (in `compliance_stream_reads`), `StreamQueryPlanCompliance` (in `compliance_stream_plans*`), `EventQueryCompliance` (in `compliance_event_query`), `DocumentSessionEventsCompliance` (on the store of `PendingStreamActionsCompliance`), `EventMetadataCompliance` and `EventTypeMappingCompliance` (in `compliance_event_metadata*` and `compliance_event_type_mapping*`), `EventAppendCompliance`, `StreamIdentityGuardCompliance`, `PendingStreamActionsCompliance`, `LiveAggregationCompliance`, `StringStreamIdentityCompliance`, `SnapshotLifecycleCompliance`, `StringIdentitySingleStreamCompliance`, `EventFailureCategoryCompliance` `FetchForWritingCompliance` and `FetchLatestCompliance` (four leaves each) and `AlwaysEnforceConsistencyCompliance` (#48) on the compliance event fixtures; its test source set applies the KSP processor), spike 1's execution and retries over Marten-shaped operations, and spike 2 Q1 (handler pipeline) |
| `./gradlew :marten-test:test` | the test-support module (#35, `docs/marten/TEST_SUPPORT.md`): the JUnit extension and `@MartenTest` (declared types cleared before each test, undeclared ones left alone; one fixture per run), the base contexts, the SQL logger that never writes a bound value, the wire counter and request counting, `TestDatabase` and the schema rules |
| `./gradlew :spikes:test` | spike-only experiments: the pgJDBC internal-API attribution, composite caching, the error matrix, and what pins or interrupts a virtual thread (#52, `VirtualThreadExperiments`, no database) |
| `./gradlew :critterstack-spring:test` | the `critterstack-spring/` module, on a plain Spring Framework context (no Boot): spike 2 modes B and C (Q2's fault matrix, A vs B, plus mode C's rows), the joined-mode rules (Q3), the footgun guard (Q6), #11's transaction-bound session (`TransactionBoundSessionTests`, in `spring_bound_session`, under `JpaTransactionManager` in `spring_bound_jpa`, and from Java in `spring_bound_java`); and mode B under `JpaTransactionManager` (#14, the `Jpa*` classes: the fault matrix, the flush's own failures, cost per command), with JPA and Hibernate on the test classpath only |
| `./gradlew :critterstack-spring-modulith:test` | the `critterstack-spring-modulith/` module, on Spring Boot with Modulith's JDBC registry: Q4's fault matrix (B and C with Modulith, and mode A's phantom publications), cost per command (Q5), Q1 in mode B with Modulith |
| `./gradlew :critterstack-spring-boot-autoconfigure:test` | the starter's auto-configuration (#12), in schemas `boot_*`: the beans and when each steps aside, the properties, the three transaction modes under Boot's `JdbcTransactionManager` and `JpaTransactionManager`, what the startup refuses, the schema at startup and its place after Flyway, health and the endpoint, and what a failed application prints |
| `./gradlew :critterstack-spring-boot-sample:test` | the sample application (#12) in modes A, B and C, each on a PostgreSQL container that Testcontainers starts (latest, or 15 with `-Dspike.pg=15`). It needs Docker and not the Compose databases |
| `./gradlew :critterstack-micrometer:test` | the `critterstack-micrometer/` module (#15): the observer's callbacks on Micrometer's own handlers with no database, a real store in `micrometer_store` and `micrometer_event_append`, the ids of a trace on both tracing bridges' real SDKs, and `ActivityCorrelationCompliance` in `compliance_activity` |
| `./gradlew :critterstack-spring-boot-starter-modulith:test` | the Modulith auto-configuration (#13), in schemas `modulith_*`: each bean and when it steps aside, the round trips with the fold-in on and off, each refusal, the JPA registry, and the startup order with Flyway and Modulith's initializer |
| `./gradlew :critterstack-spring-boot-sample-modulith:test` | #13's sample application in modes B and C, and what it prints when it is refused, on a Testcontainers PostgreSQL. It needs Docker and not the Compose databases |
| `./gradlew modulithCompatibilityTest` | the tests of `critterstack-spring-modulith` and the Modulith starter on every version in `modulithVersions` (root `build.gradle.kts`); part of `modulesTest`. `-PmodulithVersion=2.1.3` adds a version for one run |
| `./gradlew :weasel:test :marten:test :spikes:test :critterstack-spring:test :critterstack-spring-modulith:test -Dspike.pg=15` | the same against PostgreSQL 15 (ports 15433 / 16433) |
| `./gradlew sqlInjectionGate` | issue #1's build gate over every module's sources (its own rules: `:sql-gate:test`) |
| `./gradlew :jasperfx:test :jasperfx-kotlin:test` | the jasperfx event model and the projection and daemon model (#29): the ported JasperFx.Events unit tests. No database |
| `./gradlew :jasperfx-ksp:test :jasperfx-ksp-it:test :jasperfx-javac-it:test` | spike 3: the KSP processor's ported generator tests (kctfork, in-process), Gradle-built subjects, and the plain-`javac` Java path. No database |
| `./gradlew :weasel:test :marten:test :spikes:test -PskipDisruptive` | leaves out the `@Tag("disruptive")` tests (below) |
| `./gradlew :spikes:jmh` | spike 1's JMH benchmarks with `-prof gc`. Filter with `-Pjmh.includes=Builder`; `-Pjmh.fork`, `-Pjmh.wi`, `-Pjmh.i`, `-Pjmh.jvmArgsAppend="-XX:-DoEscapeAnalysis"`, `-Pjmh.profilers="gc\|async:libPath=…;event=alloc"`, `-Pjmh.resultsFile=…` |
| `./gradlew :spikes:jmh -Pjmh.includes=Lookup` | #27's lookup benchmark (`LookupBenchmark.kt`): `ClassLookup` / `KeyLookup` against `ClassValue`, the JDK maps, two persistent tries and `ConcurrentHashMap`. `python3 tools/lookup_benchmark_table.py <results.json>` prints the tables |
| `./gradlew :spikes:jmh -Pjmh.includes=BlockBenchmark` | spike 4's benchmarks (#52, `BlockBenchmark.kt`): `Block` against eleven things it could have been built on, one and ten workers, a page of slices, batches. No database. `python3 tools/block_benchmark_table.py <results.json>` prints the tables. `BlockLatency.kt` is a main, run from the JMH jar (its header says how) |
| `dotnet run -c Release --project spikes/dotnet/BlockBaseline -- throughput` | the .NET side of spike 4 on released JasperFx: `throughput`, `latency`, `pages`, `batching`, and `behaviour`, which prints what a drain, a stop and a failure leave behind. Needs a .NET SDK 10 or later |
| `./gradlew :critterstack-micrometer:jmh` | #15's benchmarks, `-prof gc`: what the observer costs the callbacks of a save and a whole save with no module, with nobody listening and with a meter registry. The same `-Pjmh.*` filters |
| `./gradlew :jasperfx-ksp-it:jmh` | spike 3's dispatch benchmark (generated vs hand-written `when`) |
| `./gradlew :critterstack-spring-modulith:test --tests '*ModulithAllocationProfile*' -Pasprof=/path/to/libasyncProfiler.dylib` | the Spring allocation profile, written to `profiles/spring-alloc.collapsed` and read with `tools/alloc_attribution_spring.py` |

- Always prefix a task with its project (`:marten:test`, `:critterstack-spring:test`). A bare `test` runs in every module, and a
  `--tests` filter then fails in the modules that do not have the class.
- Measured evidence is regenerated into `build/spike-results/*.md`. The findings documents quote those files.
- **Some tests are disruptive**, and are tagged `@Tag("disruptive")`: every test that adds a Toxiproxy toxic or disables
  the proxy (`FaultMatrixTests`, `ModulithFaultMatrixTests`, the latency and connection-cut tests in `ExecutionTests`, `RetryTests`,
  `CompositeCachingExperiment` and `CostPerCommandTests`), `ErrorMatrixTests`, which restarts the PostgreSQL
  container, and the zombie-backend test, which disconnects the Toxiproxy container. The proxy is one per machine, so
  these collide with other test JVMs and other sessions. `-PskipDisruptive` leaves them out (every module);
  `Toxi.clear()` is a no-op in a JVM that never touched the proxy, so the remaining classes are safe to run side by side.
- **Bobcat lanes.** `Db` reads the database name from `SPIKE_DATABASE` (default `spike`); Bobcat's JVM lanes
  (JasperFx/bobcat#985) hand each lane its own database there. Lane runs should exclude the `disruptive` tag.
- **Test lanes (#25).** `-PtestLanes=4` with `-PskipDisruptive` runs `:marten:test` and `:interop:test` in four test JVMs
  side by side, one class at a time in each. A JVM claims a database of its own, `spike_lane_<n>` (after
  `SPIKE_DATABASE` where it is set), makes it new and leaves it in place (`Lanes` in weasel's test fixtures); its
  evidence is under `build/spike-results/<lane database>/`. Gradle deals the classes out in turn, not by duration.
  Without either property a suite runs in one JVM: **disruptive tests are never split.** A test that writes a file
  shared by the suite asks `Lanes.directory` where. A claim drops `<database>_lane_<n>` and nothing else, under that
  name's advisory lock (`LaneDatabaseTests`).
  **Connections of a `localGate` with four lanes, at the peak: 59 on PostgreSQL latest and 56 on 15** (client
  connections, `pg_stat_activity` sampled ten times a second through a whole gate on 4 cores), out of a
  `max_connections` of 200 on latest and 100 on 15. A lane has up to 20 on its own database and its claim on
  `postgres`; while no lane runs the peak is 21. The gate uses one server at a time, so what is left there is what
  other suites can have beside it. Fewer lanes need fewer: `./gradlew localGate -PtestLanes=1`. The sample
  applications' tests run on containers of their own and are not counted.
- Otherwise tests run one class at a time against one shared `spike` database. The database layer's
  tests create the tables they use themselves; `spike-schema.sql` is gone (#43). The tests of the executor and of the command
  pipeline (marten, the `critterstack-spring*` modules, `spikes`) run on `PipelineStore` (#43; it was `SpikeStore`,
  in `public`): a default store in the schema `command_pipeline`, on `marten-test`'s `StoreFixture`, with
  `mt_doc_target` and `mt_doc_user` as its schema objects; `PipelineStore.reset()` removes the store's objects and
  applies its schema, and the tests' own SQL names the schema.
- **Store tests** (#32) each work in a schema of their own (`store_*`, `two_stores_*`, `sessions_*`, `documents_*`, `plain_java_*`)
  and never in `public`. They connect through `TestDataSource`, which sets `idle_in_transaction_session_timeout` for its own
  sessions through pgJDBC's `options`: the store's startup check asks for it, and it must not be set on the role or
  the database, which the disruptive tests and other lanes share. `TwoStoresTests` creates the database
  `<SPIKE_DATABASE>_second_store` on the same server and drops it afterwards. The session, document-storage and
  cleaner tests run on `marten-test`'s helpers (#35), which take the same database through `LaneTestDatabase`; the
  shared default fixture works in the schema `integration`.

**Layout** (issue #2). The root project has no sources; every package is a module:

| Module | Package | Role |
|---|---|---|
| `jasperfx` | `net.jasperfx`, `net.jasperfx.events`, `.events.fetching`, `.events.grouping`, `.events.daemon`, `.events.daemon.highwater`, `.events.upcasting`, `net.jasperfx.projections`, `.projections.composite`, `.projections.flattened`, `net.jasperfx.documents`, `net.jasperfx.blocks`, `net.jasperfx.internal` | JasperFx, the JasperFx / JasperFx.Events role. Pure Java with no dependencies: the database-free projection and daemon model (#29, `docs/jasperfx/PROJECTION_MODEL.md`: shard names and state, `AsyncOptions` and where a shard starts, event pages, the daemon's settings and error options, failures and their classification as instances a store owns, dead letters, the event range marks and backfill runs, the advisory lock id of a shard as .NET computes it, the high-water contract, `ProjectionBase`, the upcasting registry on `EventRegistry.upcasters()`, and multi-stream projections: `MultiStreamProjection<S, ID>` with its grouping rules, fan-out, enrichment, side effects and inline pass, the slicers and `SliceGroup` in `.events.grouping`, `EventSlice` and `EventRange`, how one identity's events are found (`IdentityAccess`) and the parked identities' records, on the contracts a store implements (`StorageOperations`, `ProjectionStorage`, `MessageSink`, `ProjectionBatch`), event projections (`EventProjectionBase`, written as one `apply` or as handlers registered by event class), `JasperFxProjection` and its `ProjectionWrapper`, composite projections with their stages and member shard names in `.projections.composite`, the `ProjectionGraph` a store's options extend (`ProjectionSource`, `SubscriptionSource`, `AsyncShard`, `ValidatedProjection`, `@ProjectionVersion`) the `ProjectionTeardownPlan` of a rebuild, and the declaration of a flat table projection in `.projections.flattened` (Marten 10.7.0's `FlatTableProjection` with no database in it: the table and its columns, what each event type writes or deletes, Marten's column and function names as code in `FlatTableNames`, and each event's statement as data for a store's session, `FlatTableOperations`; the table, the functions and the SQL are `inline-projections`'); no database and no thread), the blocks (#52, `docs/jasperfx/BLOCKS.md`, in `net.jasperfx.blocks`: work in the background on virtual threads, the only threads this module starts), `ConcurrencyException` (#8, JasperFx's, which the document and event concurrency exceptions derive from), `ProjectionLifecycle`, `SnapshotLifecycle` and `InvalidProjectionException`, the store-agnostic session listeners (#33: `DocumentCommitListener`, `DocumentSaveListener`) and patch expression (#39: `PatchExpression`, `RemoveAction`), the event model (#7, `docs/core/EVENT_MODEL.md`: `Event` / `EventEnvelope`, `EventRegistry` and aliases, `StreamAction`, `EventStream`, the handle of a fetch for writing (#8), and `StubEventStream` for a test with no store (#48), the aggregate write cache in `.events.fetching` (#48: `AggregateWriteCache`, `RecentlyUsedAggregateWriteCache`, and the baseline and session write-back a store builds on), `StreamLockedException`, `NonExistentStreamException`, `ArchivedStreamException`, `StreamState` (#44, what a read of a stream's row returns), `EventQuery`, `EventQueryFilter` and `PagedEvents` (#44, the criteria of a query over events and its page), the tag types, rules, tag queries, the boundary's handle and the listing of a tag's values in `net.jasperfx.events.tags` (#51), `Tombstone` (#43, the event that fills a sequence number a failed save drew, under its .NET names), `EventDeserializationFailureException` and, in `net.jasperfx.events.daemon`, `EventFailureContext` with `ShardFailureCategory` (#43), stream identity, tenancy, `SequentialGuid`), the projection API from spike 3, and the internal read-mostly lookups (#27, `docs/core/INTERNAL_LOOKUPS.md`: `ClassLookup`, `KeyLookup`; not an API), which `weasel` and `marten` use too |
| `jasperfx-kotlin` | `net.jasperfx.events`, `net.jasperfx.projections` | Kotlin-only additions to jasperfx (`asEvent()`, reified `eventTypeName<T>()` / `identity<ID>()` / `mapEventType<T>()`, `SuspendEvolver`, which is jasperfx's `AsyncEvolver` so that a store runs it without coroutines (#46), and the reified upcast registrations `upcast<Old, New> { … }` / `upcastJson<New> { … }` and grouping rules of a multi-stream projection (`identity<OrderPlaced, CustomerId> { … }`, `fanOut`, `deleteEvent<E>()`, `enrichWith<Entity>()`) and declarations of a flat table projection (`project<E> { … }`, `delete<E>()`), #29) |
| `jasperfx-ksp` | `net.jasperfx.projections.ksp` | the KSP processor for conventional projections |
| `weasel` | `net.jasperfx.weasel`, `.tables`, `.functions`, `.schema` | Weasel, the Weasel-like library: low-level JDBC (`CommandBuilder`, pooled arrays, `StorageOperation`, `UnitOfWork` / `BatchExecutor` / `BatchedQuery`, transaction phases, classifiers, retry loop, exceptions, `BinaryCopy`, #40's binary `COPY … FROM STDIN` writer, `AnswerKeeper`, #54's result handler over pgJDBC's `QueryExecutor`, which keeps the answers in front of a refused statement for the pages a store picks and is not an API, and #41's `CallerSql`, which reads an application's SQL for its placeholders as pgJDBC does, with `CompositeText`, `ScalarReader` and `RowCursor`, the readers of a `row(…)` value, a scalar and a server cursor), the SQL-safety types (`Identifier`, `DbObjectName`, `SqlText`, #1) and the PostgreSQL schema model with its DDL (#5, `docs/weasel/README.md`: tables, columns, keys, indexes, sequences, functions, partitioning). Introspection and migrations are #6. Its `testFixtures` (`net.jasperfx.weasel.testing`: `Db`, `Toxi`, `WireCounter`, `Results`, `RawStatement`) are the database test plumbing for every module; a test creates the tables it uses itself. Transactions go through `TransactionStrategy` (Java SPI: owned mode A, `CallerOwnedTransaction`; Spring B/C in `critterstack-spring`), with `AmbientTransactionDetector` and an allocation-free `StoreObserver` (#10; its `executing(sql)` callback, #35, hands over each composite's text once per round trip, which never holds a bound value; `tombstoneWriteFailed` and `eventSequencesUnfilled`, #43, carry a count and a failure or a SQLSTATE, never data, and `eventAppendFunctionReplaced`, #43, two parameter lists as the catalog prints them; `commandHandedOver` and `fetchedForWriting`, #15). HikariCP is an OPTIONAL feature variant (`registerFeature("hikari")`, `HikariDataSources`); weasel itself needs only `javax.sql.DataSource` |
| `marten` | `net.jasperfx.marten`, `.events`, `.events.schema`, `.storage`, `.sessions`, `.json` | Marten, the event store and document database (the Marten role, and nothing else), on top of weasel: `StoreOptions` and the singleton `DocumentStore` (#32, `docs/marten/STORE_OPTIONS.md`: the Java builder, the event store's schema as weasel objects with Marten's names, AutoCreate, apply / assert / export, cleaning, statistics, the startup check, and the migration of an append function found in another form (#43); Marten 10's function sources are resources under `schema/sql`), the store's JSON serializer (#31, `docs/marten/JSON.md`: `StoreSerializer`, `SerializationOptions`, the one Jackson 3 configuration in `.json`; its test fixtures hold the JVM twins of the interop fixture of every member type, `net.jasperfx.marten.testing.membertypes`, and Marten's kept answers under `marten-10-json/`), sessions and the unit of work (#33, `docs/marten/SESSIONS.md`: `QuerySession`, `DocumentSession`, `SessionOptions`, `QueryBatch`, listeners, `CorrelationSource`, and the query plans `QueryPlan` / `BatchQueryPlan` (#44); the implementation is in `.sessions`, and `.storage.DocumentStorage` is the seam document mapping implements), document storage (#34, `docs/marten/DOCUMENTS.md`: `DocumentMapping`, the document table and `MappedDocumentStorage` in `.storage`, load by id and the internal upsert), patching by id (#39, `docs/marten/PATCHING.md`: `DocumentPatch` in `.storage`, the member paths in `StoreSerializer`), bulk insert (#40, `docs/marten/BULK_INSERT.md`: `BulkInsertMode`, `DocumentBulkLoader` and `BulkInsertion` in `.storage`), raw SQL that reads (#41, `docs/marten/RAW_SQL.md`: `AdvancedSql`, `Row2`, `Row3`, and `SqlQueries` in `.sessions`), events (#8, `docs/marten/EVENTS.md`: `QueryEventStore` and `EventStoreOperations` in `.events`, with `BatchEvents`, `FetchStreamPlan` and `FetchStreamStatePlan` (#44) and `GuidText`, .NET's reading of a Guid's text for a query's stream filter (#44), `ProjectionOptions`, and internally `EventStorage` with the append, lock and stream-read statements, `SessionEvents` in `.sessions`, and `InlineProjections` there, which applies a save's events to the inline snapshots of its streams; `EventTags` and `EventTagReads` in `.events`, the writes and reads of the tag tables (#51); `TombstoneWriter` in `.events`, the background write of a failed save's tombstones (#43), with `SequenceAnswers`, which pages keep their answers for it (#54), on `BackgroundWork` in `.storage`, the store's threads that `close()` waits for), indexes (#42, `docs/marten/INDEXES.md`: `DocumentIndex`, `ComputedIndex`, `TenancyScope`, the index annotations, and `StoredMembers` in `.storage`, which says how SQL reads each kind of member; `DuplicatedFieldOptions`, `UniqueIndexType`, `@DuplicateField`, and `DuplicatedFields` in `.storage`, the column, the value a write binds or copies and the SQL that fills it; `@ForeignKey` and `DocumentForeignKey`, a key from a member to another document type or to a table no store owns, and `OperationOrder` in `.sessions`, which orders a save's operations by the keys; `@FullTextIndex`, `TextSearchWeight`, `WeightedFullTextIndexExpression`, `NgramIndex` and `AmbiguousFullTextIndexException`, the schema side of the search indexes, on weasel's `FullTextIndexDefinition`), the document cleaners on `store.advanced.clean` (#35: delete all documents, by type, all except, completely remove a type), the aggregate handler pipeline, and the document upsert it writes a decider's snapshot with (`UpsertDocument`, what is left of the spikes' operations: the spike's event operations and `spike-schema.sql` were deleted by #43). The pipeline runs on a store's own schema objects and on sessions (#33). Its `testFixtures` (`net.jasperfx.marten.testing`: `Fixtures`, `Matrix`, `Accounts`, for store tests `TestDataSource` and `StoreTesting`, and `PipelineStore` for the tests of the executor and the command pipeline) are shared with the `critterstack-spring*` modules and `spikes`. Java builders: `CommandPipeline.builder(store)`, `PipelineOptions.builder()` (#10); future settings are new builder members, never new optional parameters |
| `marten-test` | `net.jasperfx.marten.test` | test support for applications and for the port's own tests (#35, `docs/marten/TEST_SUPPORT.md`; the name is provisional, for the owner to confirm): what Marten.Testing's harness gives, as `StoreFixture` / `DefaultStoreFixture`, the JUnit Jupiter `MartenExtension` with `@MartenTest`, the base contexts `StoreContext`, `IntegrationContext`, `DestructiveIntegrationContext` and `OneOffConfigurationsContext`, `TestResources`, `TestSqlLogger` (a `StoreObserver`; never a bound value), `WireCounter`, `SingleConnectionDataSource`, `SessionRequests`, and `TestDatabase` / `TestSchemas` (the database comes from a `ServiceLoader` provider or `MARTEN_TEST_DATABASE_URL`; never `public`). Its own module so that no production jar carries JUnit, which is `compileOnlyApi`. marten's test fixtures depend on it and provide the repository's `TestDatabase` (`LaneTestDatabase`) |
| `critterstack-spring` | `net.jasperfx.critterstack.spring` | the Spring Framework integration (spike 2, #11), Spring Framework only: no Spring Boot and no Modulith, in main or in its tests. Modes B (`SpringStartedTransactions`) and C (`JoinedTransactions`) on `TransactionStrategy`. Its `testFixtures` (`net.jasperfx.critterstack.spring.testing`: `FaultMatrix`, spike 2's fault-matrix harness, and `JoinedService`, the mode-C `@Transactional` entry points) are shared with `critterstack-spring-modulith`. `TransactionBoundSession` is mode C's transaction-bound `DocumentSession` (#11, `docs/spring/README.md`), one session per Spring transaction, flushed once in `beforeCommit`. `SpringStores` (#35) finds the store bean in an application context and cleans it, Marten's `HostExtensions`. Named `critterstack-*` like every framework integration |
| `critterstack-spring-modulith` | `net.jasperfx.critterstack.spring.modulith` | the Spring Modulith integration (spike 2 Q4, #11), on `critterstack-spring` and Spring Modulith: `PublishIncomingEventsBeforeCommit` (#13, the session listener that publishes a save's events in modes B and C), `PublicationFoldIn` with `InsertPublication` (#13: Modulith's repository with the publication insert folded into the store's composite) and `StoreEventSerializer` (#13). Its tests run on Spring Boot |
| `critterstack-spring-boot-autoconfigure` | `net.jasperfx.critterstack.spring.boot` | the Spring Boot 4 auto-configuration (#12, `docs/spring/README.md`), in plain Java, because Boot's annotation processors run on javac only: `CritterStackProperties` (`critterstack.*`), `StoreOptionsCustomizer`, the beans in `StoreConfigurations`, `StoreTransactions` (the mode and its startup checks), `CritterStackSchemaInitializer` with its two database-initialization detectors, the health contributor, the endpoint and the failure analyzers; for Modulith (#13) `CritterStackEventSerializerAutoConfiguration`, `CritterStackModulithAutoConfiguration` and `ModulithRegistry`, its startup checks. HikariCP, `spring-orm`, Actuator and `critterstack-spring-modulith` are optional (`compileOnly`, each behind a class condition) |
| `critterstack-spring-boot-starter` | none | an empty jar: the auto-configuration and Boot's JDBC starter |
| `critterstack-spring-boot-sample` | `sample` | #12's sample application, plain Java on the starter alone; never published |
| `critterstack-spring-boot-starter-modulith` | none | an empty jar (#13): the starter, `critterstack-spring-modulith` and Modulith's JDBC starter. Its tests are the Modulith auto-configuration's, because they need Modulith's four registries on the classpath |
| `critterstack-spring-boot-sample-modulith` | `sample` | #13's sample application, two modules on the Modulith starter alone; never published |
| `critterstack-micrometer` | `net.jasperfx.critterstack.micrometer` | the Micrometer integration (#15, `docs/micrometer/README.md`), framework-neutral: `MicrometerStoreObserver` (`StoreObserver` as the observation `marten.command` and the flush and failure meters), `EventAppendMetrics` (Marten's `marten.event.append`, a session listener) and `TraceContextCorrelationSource` (a trace's ids onto sessions and events; Micrometer Tracing is an OPTIONAL feature variant, `tracing`). Its tests hold `ActivityCorrelationCompliance` |
| `jasperfx-ksp-it`, `jasperfx-javac-it` | `subjects`, `plainjava` | spike 3's build-shape tests: aggregates compiled by the processor in Gradle, and the javac-only Java path; `PlainJavaDaemonModelTests` (#29) uses the daemon's model and the upcasting registry from plain Java, `PlainJavaMultiStreamProjectionTests` (#29) writes and runs a multi-stream projection with no annotation processor, `PlainJavaProjectionGraphTests` (#29) an event projection both ways, a composite, a projection graph and a teardown plan, and `PlainJavaFlatTableProjectionTests` (#29) declares a flat table projection by member paths and by functions, and `PlainJavaBlockTests` (#52) uses every kind of block |
| `marten-javac-it` | `plainjava` | #10's plain-Java check: javac only, no Kotlin plugin and no HikariCP; configures the pipeline through the builders with a Java `TransactionStrategy` and `StoreObserver`, and a store through `StoreOptions.builder` (#32). Its build fails if Hikari reaches its classpath. `PlainJavaTestSupportTests` (#35) is an application's tests written with `marten-test` in plain Java, with its own `TestDatabase` provider. `PlainJavaBulkInsertTests` (#40) calls every overload of `bulkInsert`. `PlainJavaRawSqlTests` (#41) calls every form of the raw SQL calls. `PlainJavaIndexTests` (#42) declares every kind of index, of duplicated field, of foreign key and of search index through the builder and by annotation. `PlainJavaEventTests` (#8) starts, appends to, reads and aggregates a stream with an explicit `evolve`, for both stream identities, keeps an inline snapshot, fetches a stream for writing, and appends naming a version (with an `int`, an `Integer`, a `long` and a `Long`), optimistically and exclusively, runs a store that asks every stream for its type and the guards on a stream's identity, and names streams by a declared record (#43) and reads them by it (#44), and sets the metadata, the naming style, the mapped names, a sealed family and the event table indexes through the builder, with an event that carries its own metadata (#43), and fails a save whose tombstones are stored when the store's `close()` returns, with every number it drew filled, a refusal by the server behind its append included, and a Java `StoreObserver` told of none (#43, #54), and sets the `Quick` append mode and the exclusive lock through the builder (#43), and reads a stream within bounds, a stream's state and one event by its id, with and without its type, for both stream identities, and the same in a batch and through the stream plans and a plan written as a lambda, and queries the events by an `EventQuery` built in Java (#44), and aggregates a stream up to a version, up to a time, onto a state and to its last known aggregate, for both stream identities and by a declared record, with an aggregate whose id is a record around the stream's, and an asynchronous projection (`evolveAsync`) that reads through its session and takes the event in its wrapper, live and inline (#46), and under conjoined tenancy loads an event by its id, alone and in a batch, from a session of each tenant (#47). `PlainJavaInlineProjectionTests` (#50) runs multi-stream, event and bare projections inline, and `PlainJavaFlatTableTests` (#50) a flat table. `PlainJavaTagTests` (#51) registers tag types each way and tags, saves and reads events by their tags, and decides on what it read through a boundary, alone and in a batch, with a tag that names the stream too, and lists the values of a tag type. `PlainJavaFetchTests` (#48) calls every fetch, for both stream identities and by a record around the stream's id, with a lambda, several at once and in a batch, keeps aggregates in the write cache and in one written in Java, tests a handler with a `StubEventStream`, and uses one stream id for two tenants, for both stream identities (#49) |
| `interop` | `net.jasperfx.interop` (tests only), `dotnet/MartenInterop` | the interop harness (#24, `interop/README.md`): a .NET console on released Marten 10, pinned and restored from nuget.org only, and the JVM tests that drive it against the Compose databases in `interop_*` schemas. It checks schema parity both ways through weasel's diff and both directions of reads and writes, and round-trips the fixture of every supported member type through the store's serializer under four pairs of JVM and .NET settings that give the same names, down to the bytes of the `data` columns (#31, `MemberTypeRoundTripTests`). The document features run both ways too (#37, `DocumentFeaturesInteropTests`: a Guid version, numeric revisions, soft delete, the metadata columns, a hierarchy, the same id under two tenants), and every shape registers fifteen document types so the parity checks cover their tables. Patching runs both ways (#39, `PatchingInteropTests`: 44 named patches leaving the same `data` whichever side applied them, the columns a patch moves, the rows it reaches). Bulk insert runs both ways in each mode (#40, `BulkInsertInteropTests`: the rows each side copies loaded by the other, the same columns, overwrite if the version matches at the other side's version, numeric ids from one `mt_hilo` row). Raw SQL that reads runs both ways on each kind of session (#41, `RawSqlInteropTests`: the same text and values through Marten's `QueryAsync` / `AdvancedSql` and the JVM's `query` / `advancedSql` over documents each side wrote, and one sequence both draw from). Indexes run both ways (#42, `IndexInteropTests` and two parity shapes of 51 indexes: one index for each kind of member, compared with Marten's definition, and unique indexes that refuse the same writes from either runtime). Duplicated fields run both ways (#42, `DuplicatedFieldInteropTests` and four parity shapes: the same values in every duplicated column from either runtime through store, insert, update, bulk insert and a patch, .NET's two extreme dates and every fraction of a second included; the JVM's fill of a new column against Marten's writes; the writes Marten refuses, recorded with their errors). Foreign keys run both ways (#42, `ForeignKeyInteropTests` and one parity shape of fourteen keys: each key refuses the same writes from either runtime over 23503 on the same constraint, a cascading delete by one removes the other's documents, a save handed over in an order the keys would refuse is saved by both; and what Marten builds for a key to a sub-class, which the JVM refuses, is recorded). Search indexes run both ways (#42, `SearchIndexInteropTests` and two parity shapes of 23 full-text, weighted and ngram indexes, with the accents kept and taken off: Marten's own `Search`, `PlainTextSearch` and `NgramSearch` find what either runtime wrote through the indexes either built; a weighted index over a duplicated `varchar` column is read as changed by both runtimes at every migration, so the shapes weight a `text` column). The appends that name a version or a lock run both ways (#43, `EventLockedAppendInteropTests`: each runtime's append expecting a version, optimistic append and exclusive append against the other's writer, the conflict on whichever loses, an exclusive append by either making the other wait or refusing the other's as a locked stream; a stream Marten archived refusing the JVM's appends as an archived stream). Event metadata runs both ways (#43, `EventMetadataInteropTests`: each of the sixteen combinations of the four settings for both stream identities, the schema both ways and the same metadata columns from either runtime, each reading the other's; the console's `batch` command runs the thirty-two configurations in three processes). Event type names and the event table indexes run both ways (#43, `EventNamingInteropTests` and `EventIndexInteropTests`: the same `type` under mapped names, the smarter style and the full style, each reading the other's events as its own classes; the unique index on the event id refusing a second event from either; an index made outside the stores left alone by both migrations when both ignore it). Tombstones run both ways (#43, `EventTombstoneInteropTests`: the tombstone rows either runtime writes for a failed save are the same in every column, under Guid ids, string keys, the full naming style and every metadata column; a .NET process that has had no failed save reads the JVM's tombstone stream as tombstones and the JVM Marten's; each appends past the other's; and the save the server refuses behind its append, filled with the same tombstones by both, and left as a gap by the JVM on a connection that does not unwrap). Refused saves run both ways (#54, `RefusedSaveInteropTests` on two parity shapes: five kinds of refusal behind an append of tagged events under both append modes, the same failures, tombstones, tags and version rows from either runtime, and a fresh .NET process reading the JVM's and appending behind them). The `Quick` append mode and the exclusive lock run both ways (#43, `EventQuickAppendInteropTests` on eight shapes: the schema both ways with the function's catalog form, the same rows and one timestamp rule from either runtime, each appending to the other's stream, an append by either waiting behind a key-share lock only under the exclusive lock, and a failed `Quick` start, filled by both). Which conventional method an event reaches and what an ending event leaves are compared with Marten (#46, `AggregationEdgeInteropTests` on the parity shape `aggregation-edges`: Marten folds and stores 135 streams through `aggregation-calls`, on each path its source generator has, and the JVM gives the same live aggregate, the same aggregate at each version, the same last known aggregate and the same snapshot row after each save). Tags run both ways (#51, `TagScriptInteropTests` on ten parity shapes: the same scripts of tagged saves, reads by tags, decisions over a boundary and listings of a tag's values by either runtime and by both in turn, the same answers, refusals and rows; what Marten does otherwise asserted by name). Inline projections beyond a single stream run both ways (#50, `ProjectionInteropTests` on two parity shapes, Guid ids and string keys: the same saves by either runtime and by both in turn leave the same rows of a multi-stream projection, a fan-out and an event projection after every save, with the same number of loads; and what Marten loses of a fan-out and of an event appended by a projection, asserted by name). Flat tables run both ways (#50, `FlatTableInteropTests` on three parity shapes: the same saves leave the same rows whoever makes them, and what Marten does with a mixed-case table name, with two event types of one simple name and under `AutoCreate.None`). Aggregation runs both ways (#46, `AggregationInteropTests` on four parity shapes, Guid ids and string keys under both append modes: twelve streams Marten wrote, twelve the JVM wrote and twenty-four both wrote in turn, for a live aggregate, an inline snapshot and an inline snapshot with a strong-typed id, each read by both runtimes within every bound and to the last known aggregate, with the snapshot's row after each save). The reads run both ways (#44, `EventReadInteropTests` on ten configurations: the same bounded stream reads, stream states and loads of one event by both runtimes of the same rows, under both append modes, with the metadata off and on, with an archived stream and with times out of order, alone, in one batch and through the stream query plans, and 39 queries by an `EventQuery` answered the same or refused the same; the JVM reading through a store that wrote none of the streams, as a console process is one; and `EventReadTenancyInteropTests` on two conjoined configurations: one stream id under two tenants by each runtime, and every read from a session of each tenant and of the default tenant answered the same by both, but for the load of one event, which Marten answers whatever the session's tenant and the JVM for the event's own tenant, asserted by name (#47)). The fetches run call by call on both runtimes (#48, `FetchScriptInteropTests`: thirty sessions of fetches, appends and saves on streams either runtime wrote, the same versions, aggregates, refusals, costs and rows, for an inline and a live aggregate and both stream identities; the same and fourteen scripts of several sessions with the write cache on in both). Conjoined tenancy runs both ways (#49, `TenantScriptInteropTests` on four parity shapes and two with single tenancy: thirty-four sessions of two and three tenants, call by call, the same answers, refusals and costs, and the same rows of the streams, the events, the snapshots and the tombstones). Fetch for writing runs both ways (#8, `EventFetchInteropTests`: a stream either runtime wrote is fetched for writing by the other, the optimistic conflict is raised on whichever loses, at its save or at its fetch, and an exclusive fetch by either makes the other's append wait). Inline snapshots run both ways (#8, `EventSnapshotInteropTests` and two parity shapes of four and two snapshot types: the snapshot rows either runtime writes are the same column by column, each loads the other's snapshot as a document and goes on from it). The event slice runs both ways (#8, `EventSliceInteropTests` and two parity shapes, for Guid ids and string keys: a stream either runtime starts is read, aggregated live and appended to by the other; the `mt_streams` and `mt_events` rows either writes are the same column by column; both appending to one stream at once give one gapless version sequence; `EventSliceMartenRowsTests` records what Marten itself writes). Numeric ids run on one schema with .NET (#38, `NumericIdInteropTests`: interleaved new documents with no id twice, the same `mt_hilo` rows, a floor reset each way), on two shapes of their own, so the other shapes stay stores with no `mt_hilo`. The schema parity checks run on the JVM store's own objects (#32) for fifty-six shapes (Guid and string stream ids, with and without conjoined tenancy, the optional metadata and indexes, numeric ids, the document indexes with enums as integers and as strings, the duplicated fields under four pairs of settings, the foreign keys, the search indexes with and without the unaccent setting, the event slice with and without inline snapshots for both stream identities, the event slice with the two optional event indexes, the aggregates of #46's dispatch and ending events, the aggregates both runtimes fold over one another's streams for both stream identities and both append modes, the flat tables for both stream identities and with enums as names, the tagged events under every tenancy, identity, append mode and conflict scope of #51, the refused saves of #54), and `SharedDatabaseCheckTests` migrates schemas .NET created with other event settings beside Marten's own migration of the same schemas, each runtime checking the other's result, and pins what two stores with different settings do to each other (#43). The extension points for later nodes are marked `EXTENSION POINT (issue #24)`. Its measured findings (Rich append beside the JVM store, which default-on event features change the schema, Marten's schema leaving `mt_hilo` out for a strong-typed numeric id, what a patch does when the stored document does not fit it, what Marten's bulk insert does outside its plain inserts-only path, that a query by SQL has no tenant, soft-delete or class filter, what an index needs for both runtimes to leave it alone, what a duplicated field needs and where Marten's own fill and write of one disagree, what a foreign key needs, what Marten builds for a key to a sub-class and for a key declared twice, what a search index needs, what Marten writes for a stream and what two runtimes need to share one, what two stores with different event settings do to each other, what the `Quick` mode changes and what a failed `Quick` start leaves, what a read of events returns on Marten and where it does not filter, which conventional method an event reaches and what an ending event leaves, what two runtimes need to aggregate one another's streams, to project one another's events inline, to write one flat table, and what a session of several tenants does) are in its README |
| `spikes` | `net.jasperfx.spikes` | spike-only code: the pgJDBC internal-API experiment, composite caching, the error matrix, spike 1's benchmarks, and spike 4's (#52): the block benchmarks, what pins a virtual thread, a structured scope's rules (`structured-scope/`) and the .NET console `dotnet/BlockBaseline` |

Planned modules (#10 to #16, named in #17):
`wolverine-critterwatch` (the CritterWatch agent, the first piece of the `wolverine` transport layer) and `wolverine`
(the minimal Wolverine). Every artifact is `net.jasperfx:<module>`; the group is set for every project in the root
`build.gradle.kts`.

`tools/` holds the allocation-attribution scripts, the Weasel test ledger (`weasel_test_ledger.py`) and the compliance
ledger (`python3 tools/compliance_ledger.py <jasperfx checkout> --check`; run it after porting compliance facts and
commit the regenerated ledger).

## CI (disabled on purpose)

**The `CI` workflow is disabled** (Jeremy, 2026-12-21: no GitHub Actions runners on this project; see "Working rules").
`.github/workflows/ci.yml` stays in the tree, disabled on purpose, as the record of what a full check runs. The same
commands run locally before every push. What it did while enabled:

GitHub Actions, `.github/workflows/ci.yml` (issue #3), on every push to `main`, every pull request and by hand. One
matrix of four jobs, each on its own runner:

| Job | Runs | PostgreSQL |
|---|---|---|
| Database layer (weasel) | `./gradlew databaseLayerTest -PskipDisruptive` | latest, and 15 (`-Dspike.pg=15`) |
| Modules | `./gradlew modulesTest -PskipDisruptive` | latest, and 15 |
| SQL injection build gate (#1) | `./gradlew sqlInjectionGate` | none |

- Each job starts the repository's `docker-compose.yml` (`docker compose up -d --wait`), not GitHub service containers:
  Compose also brings Toxiproxy with its config mounted from `toxiproxy/`, which service containers cannot do, and CI
  then runs on the same ports and containers as a developer's machine.
- JDK 25 (Temurin, `actions/setup-java`) and the Gradle wrapper through `gradle/actions/setup-gradle`, which caches
  Gradle's dependencies and wrapper (read-only on pull requests).
- **`-PskipDisruptive` always**: the disruptive tests restart containers or inject Toxiproxy faults and never run in CI.
  Run them locally. **No JMH** in CI.
- Each job writes a summary of its test counts per module and its failed tests (`.github/scripts/test_summary.py`),
  and uploads its JUnit XML, HTML reports and `build/spike-results/` as the artifact
  `test-reports-<job>-pg-<latest|15>` (kept 14 days).
- To reproduce a CI job locally: `docker compose up -d --wait`, then the job's command above (add `-Dspike.pg=15` for
  the 15 leg).
