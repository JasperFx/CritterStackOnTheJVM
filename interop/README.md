# Interop harness: .NET Marten and the JVM store on one database

Issue [#24](https://github.com/JasperFx/CritterStackOnTheJVM/issues/24). A small .NET console on **released Marten 10**
(`dotnet/MartenInterop`, restored from nuget.org, never a local build) and the JVM tests that drive it against the
Compose databases. It answers one question from both sides: can a .NET Marten store and the JVM store use the same
schema?

## What you need

- **A .NET SDK, version 10 or later**, on the `PATH` (`dotnet --list-sdks`). The console targets `net10.0` and rolls
  forward to a later runtime.
- The Compose databases (`docker compose up -d`, see the root `CLAUDE.md`).
- Network access to nuget.org the first time the console is built (the restore). Later builds are offline.

**Where there is no .NET SDK, nothing fails.** The `:interop:dotnetBuild` and `:interop:test` tasks are skipped, and
Gradle prints:

```
interop harness SKIPPED: no .NET SDK found on the PATH. Install the .NET SDK 10 or later (https://dot.net/download)
to run the .NET Marten interop checks; see interop/README.md.
```

Run from an IDE, without Gradle's build of the console, every test is skipped with the same message.

## Running it

```bash
./gradlew interopTest
```

```bash
./gradlew interopTest -Dspike.pg=15
```

`interopTest` is the stable entry point (today `:interop:test`). The harness is also part of `modulesTest`,
because schema parity is worth guarding on every push. The whole run takes 9 to 10 minutes in `localGate`'s four lanes
and 25 to 35 in one JVM (measured with 4 cores, #25). It injects no faults and restarts nothing, so
`-PskipDisruptive` leaves nothing of it out.

It works in schemas of its own inside the test database (`Db.database`, so a Bobcat lane's database when one is set).
Every schema it creates starts with `interop_`, each test class drops and recreates the ones it uses, and nothing in
`public` is touched. The schemas are left in place after a run, so a failure can be looked at with `psql`.

## Layout

| Path | What it is |
|---|---|
| `dotnet/nuget.config` | Clears every package source except nuget.org, so a local feed can never supply Marten |
| `dotnet/MartenInterop/MartenInterop.csproj` | The console. **Marten is pinned** (`10.7.0`, since #36): raise it on purpose |
| `dotnet/MartenInterop/Shapes.cs` | The named `StoreOptions` shapes |
| `dotnet/MartenInterop/Fixtures.cs` | The fixture events, aggregate and document |
| `dotnet/MartenInterop/MemberTypes.cs` | The fixture of every supported member type (#31): one event and one document. Its JVM twins are in marten's test fixtures |
| `dotnet/MartenInterop/Program.cs` | The commands |
| `build.gradle.kts` | Builds the console (`dotnetBuild`), passes its path to the tests, skips both without an SDK |
| `src/test/kotlin/net/jasperfx/interop/` | The JVM side: `DotnetHarness` (runs the console), `SchemaSnapshot` (a whole schema read through weasel), and the checks |

### The console's commands

One process per command, about 0.4 s each: `dotnet MartenInterop.dll <command> --host --port --database [--shape] [--schema] [--in file] --out file`.
The answer is one JSON document. A schema difference or a failed append is data in the answer, not an exit code.

| Command | Does |
|---|---|
| `shapes` | Lists the shapes and the Marten version |
| `batch` | Several commands in one process (#43), for the checks that run one command over many shapes: `--in` holds `{ "calls": [ { "command", "shape"?, "schema"?, "input"? } ] }`, and the answer is `{ "martenVersion", "answers": [ … ] }`, each answer what the command alone would write. Each call builds and disposes its own store, as a process of its own would |
| `create-schema` | Drops the schema and creates it from the shape (`ApplyAllConfiguredChangesToDatabaseAsync`) |
| `apply-schema` | Migrates an existing schema to the shape, as a second store with `AutoCreate.CreateOrUpdate` would |
| `assert-schema` | Marten's own migration of the shape against a schema it did not necessarily create: the deltas, and the DDL it would run |
| `two-store-apply` | Two stores in one process on one schema (#43), as Marten's own two-store test runs them. Drops the schema; the first store ensures its event storage and applies, the second does the same and asserts, then the first asserts. The answer lists each step with whether it passed, the exception's type and message when not, and the parameters of `mt_quick_append_events` as the catalog holds them after it. `--in` holds `{ "second": "<shape>" }` for two stores built from shapes (the first is `--shape`), or `{ "as": "marten-test" }` for the stores of `always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created` with that test's own options and no shape, with `"eventTypes": true`, `"secondAutoCreate": "All"`, `"firstMetadata"` and `"secondMetadata"` to change one thing at a time |
| `probe-schema` | What Marten does with a shape that may not be buildable (#42): drops the schema (unless `keep` is set, for a shape applied over tables another shape created), builds the store, writes its script, applies it and then runs Marten's own check of what it applied, and answers with how far that got (`configure`, `script`, `apply`, `check`; `applied` when all four passed, with the check's difference and SQL), the exception that stopped it with its SQLSTATE, and the script's statements for the tables named. `--in` is `{ "tables": [...], "keep": bool }`. A failure is data, not an exit code |
| `write-fixtures` | Writes the fixture streams and document through Marten's session, and answers with their ids |
| `read` | Reads streams (events, live aggregate) and documents through Marten's session, whoever wrote them |
| `write-documents` | Stores the #34 fixture documents it is given through Marten's session, one commit each, and answers with the revision or version Marten then reads |
| `read-documents` | Loads the #34 fixture documents through Marten's session, in the tenant given, with Marten's metadata for each |
| `append` | Appends to streams in the shape's append mode, one commit per iteration, and reports every outcome |
| `numeric-ids` | Numeric ids through HiLo (#38), in one store for the whole run, so that it keeps the block it holds between steps: stores new documents with the id left for Marten to assign and answers with the ids, loads by id, and resets a sequence's floor (`Advanced.ResetHiloSequenceFloor`) |
| `patch-calls` | Marten's patching (#39), each call in a session and a commit of its own: stores the seed `InteropPatched`, applies one named patch to it by id (the console's `PatchOf`: 44 names, each written again with a path in the JVM test), or one fixed patch to a document of another baseline type (an audit, a meter, a ledger, a contract, an archive, a note, a truck, a vehicle), with the session's tenant and tracking values when given; then loads the `InteropPatched` documents it is asked for and answers with each as Marten's serializer writes it again. A call Marten refuses is data in the answer |
| `bulk-calls` | Marten's bulk insert (#40), each call a `BulkInsertAsync<T>` in the mode, the tenant and the batch size given, on documents of one baseline type (or, for `mixed`, a `BulkInsertDocumentsAsync` of a truck and a bus); answers with each document's id and version member after the call, or the failure with its SQLSTATE, and then loads the documents it is asked for with Marten's metadata |
| `sql-calls` | Raw SQL that reads (#41): each query through `QueryAsync<T>(sql, …)` (also with another placeholder character, or one anonymous object for a named parameter), `AdvancedSql.QueryAsync<T>`, `AdvancedSql.QueryAsync<T, long>` or `AdvancedSql.StreamAsync<T>`, on a lightweight, an identity-map or a query session, for a tenant or none; answers with the rows in Marten's order (the class it built, the id, a member, the members it fills from a column) or the failure with its SQLSTATE. Then draws the next value of each sequence it is given, by name or by object name |
| `index-calls` | Writes against the index shapes' documents (#42), each call one session and one commit of one document or of several, in a tenant or in the default one, through `Store`, `Insert` or `Update`; answers with the exception a unique index raises, its SQLSTATE and the index PostgreSQL names |
| `duplicated-calls` | Writes against the duplicated-field shapes' documents (#42), each call one session and one commit, or one bulk insert: `Store`, `Insert`, `Update`, `BulkInsertAsync` in a named mode, or a named patch, in a tenant or in the default one. A document arrives as the JSON a store keeps for it and is read with Marten's own serializer. Answers with the exception a call raises, PostgreSQL's SQLSTATE and the constraint under it |
| `foreign-key-calls` | Writes against the foreign key shapes' documents (#42), each call one session and one commit of its steps in the order given, in a tenant or in the default one: a step is a `Store`, an `Insert`, an `Update` or a `Delete` by id of one document. Answers with the exception a key raises, its SQLSTATE and the constraint PostgreSQL names |
| `search-calls` | Marten's search operators against the search index shapes (#42): stores the documents it is given (a session and a commit for each tenant), then runs each named search (`Search`, `PlainTextSearch` under another configuration, `NgramSearch` on a member, on a nested member and on a duplicated one) in a tenant or in the default one, and answers with the ids each found, or the exception |
| `event-calls` | The event slice (#8, `docs/marten/EVENTS.md`), each step one session: `start` (typed by an aggregate, or untyped), `append` (plain, or with a `mode`: `expecting` a version, `optimistic` or `exclusive`, #43; like a fetch it can say when its call has returned, wait for another writer and hold its session before the save), `fetch` (`FetchForWritingAsync`, with an expected version or exclusively, then an append and a save) `read` (the stream's state, its events with every column Marten reads, the live aggregate and the inline snapshots), `reads` (#44: the stream's state with every member, the versions `FetchStreamAsync` returns within each of a list of bounds, what `LoadAsync(Guid)` returns for each of a list of event ids, and what `LoadAsync<TripLeg>` returns or fails with for each of another; then, as `batched`, the state, the bounds and the loads again in one `CreateBatchQuery`, the state through `FetchStreamStatePlan` and every second bound through `FetchStreamPlan`), `query` (#44: `QueryEventsAsync(EventQuery)` for each of a list of queries in one query session, answering each with the total, the page as reported and the page's events by id, sequence and type, or with the exception it fails with), `archive` (Marten's `ArchiveStream`, #43) `append-refused-then-save` (an append that names a version below its events, what the session holds after the refusal, and a save, #43), and two saves that fail behind their append: `append-then-fail` (an insert of a stored document id, Guid ids) and `append-then-refused-sql` (queued SQL the server refuses, both identities and every shape, #43), each answering with the sequences Marten copied onto the events, and a save that fails behind a start, `start-then-fail` (queued SQL the server refuses, or a second start of a stream that is stored; for the `Quick` mode, whose start is not a call of the function, #43). The command waits for Marten's pending tombstone writes before it disposes its store. A fetch can hold its handle until another writer has moved the stream to a version, then append and save. Answers with each step's versions, or the exception a refused step raises |
| `aggregation-calls` | Aggregation (#46) on the shapes `aggregation-edges` and `aggregation-interop…`: `--in` holds `{ "scenarios": [ { "name", "aggregate", "stream"?, "started"?, "bounds"?, "saves": [ [ kind, … ], … ] } ] }`. Each scenario is one stream, a new one or the one `stream` names (a Guid's text or a key, by the store's stream identity; taken as stored unless `started` is false), written save by save (a `StartStream<T>` for a stream that is not stored, then `Append`; no save only reads), of events named by kind (`a`, `b`, `c`, `base`, `derived`, `marked`, `derivedMarked`). The answer holds, for each, the stream's version, the live aggregate (`AggregateStreamAsync<T>`), the aggregate at each version, the last known aggregate (`AggregateStreamToLastKnownAsync<T>`), and for an inline kind the snapshot's row after each save (`mt_version`, `mt_deleted`, `data`) and the document as loaded by its id (the wrapped id for a strong-typed one). With `bounds`: the aggregate from each version and up to the timestamp of each event (which are in the answer), and the last known aggregate at each version and at each of those timestamps |
| `projection-calls` | Saves of a store whose projections span streams (#50) on the shapes `projections-interop…`: `--in` holds `{ "prefix", "saves": [ { "streams": [ { "stream", "start", "events": [ [kind, argument…] ] } ] } ] }`, one session and one commit per save. Answers, per save, with the requests it made beside its own batch and every row of the projections' tables under the prefix, and at the end with the events stored and how often the multi-stream projection's enrichment was asked for |
| `flat-table-calls` | Saves of a store with flat table projections (#50) on the shapes `flat-tables…`: `--in` holds `{ "listObjects", "saves": [ [ { "stream", "event", "data" } ] ] }`, one session and one commit per save. `listObjects` has the store list its schema objects first (finding 18). Answers, per save, with the requests it made beside its own batch, or with what it threw; the caller reads the rows |
| `listener-metadata` | Which of a session's metadata values reach the events of a save (#8), for a shape that keeps every metadata column: one stream started in a session whose correlation id, causation id, user name and header are set before the append, and one in a session whose listener sets them in `BeforeSaveChangesAsync`. Answers with the metadata columns of each stream's event |
| `snapshot-before-events` | What Marten does with an inline snapshot type before any event was appended, in a schema it creates as it goes (#8): drops the schema, opens a store with `AutoCreate.All`, loads a snapshot by id and then stores one. Answers with how each ended (the exception and its SQLSTATE) and which of the snapshot's table, `mt_streams` and `mt_events` exist after each |
| `serialize-matrix` | What Marten's serializer writes, as text, for the fixture of every supported member type (#31): the event and the document. No database |
| `write-matrix` | Writes that fixture through Marten's session: one event on a new stream and one document |
| `read-matrix` | Reads fixture events and documents through Marten, whoever wrote them, and says whether each holds the fixture's values |
| `deserialize-matrix` | Reads one fixture event from JSON text with Marten's serializer and writes it again. No database |
| `naming` | What System.Text.Json's camel-case and lower snake-case policies make of each name it is given. No database |
| `linq-calls` | Marten's LINQ, for the query DSL spike (#28, `docs/spikes/query-dsl/FINDINGS.md`): seeds the query fixtures (`InteropQueryTarget` and the types beside it: a nested and a renamed member, a child collection, a tenanted type, a soft-deleted one, a hierarchy, and types that are several of those at once) and runs each query it is asked for by name (the console's `LinqQueries`; the JVM's catalogue has the same names) on a query, a lightweight or an identity session, in a tenant or in the default one. Answers with the statement `ToCommand()` gives, its parameters (the value, with Npgsql's type) and the rows as the store's serializer writes them, or with `rows: "ids"` a document as its id |

### The shapes

| Shape | `StoreOptions` |
|---|---|
| `default` | Marten 10's defaults, which are the JVM store's defaults: `QuickWithServerTimestamps`, bigint events, Guid stream ids, single tenancy, no optional metadata |
| `rich`, `quick` | `Events.AppendMode` |
| `no-bigint-events`, `no-advanced-async-tracking`, `no-extended-progression-tracking`, `no-event-skipping`, `no-inline-side-effects` | The default with one default-on event feature turned off |
| `metadata` | `Events.MetadataConfig.EnableAll()` |
| `string-streams` | `Events.StreamIdentity = AsString`. Schema parity only; its fixtures are a later node's |
| `conjoined`, `string-streams-conjoined` | `Events.TenancyStyle = Conjoined` (#32), with Guid and with string stream ids. Schema parity only |
| `string-conjoined-metadata` | String stream ids, conjoined tenancy and `Events.MetadataConfig.EnableAll()` at once |
| `event-indexes` | `Events.EnableUniqueIndexOnEventId` and `Events.EnableEventTypeIndex` |
| `numeric-ids` | The default, with three more document types (#38): `InteropCounter` (an `int` id on the default HiLo settings), `InteropTally` (a `long` id, `[HiloSequence(MaxLo = 5, SequenceName = "interop_tallies")]`) and `InteropBill` (a strong-typed id around an `int`). The only parity shape with a numeric id, so the only one whose schema has `mt_hilo` and `mt_get_next_hi` |
| `numeric-ids-outside-the-schema` | The default, with `InteropStub` (an `int` id with no setter) and `InteropParcel` (a strong-typed id around a `long`) and no plain numeric id (#38). Marten counts neither id strategy as numeric, so its schema has no `mt_hilo`; the JVM store's has. Not a parity shape: `NumericIdInteropTests` names the difference |
| `indexes`, `indexes-string-enums` | The default, with the eight index documents of `IndexFixtures.cs` (#42, `docs/marten/INDEXES.md`) and their 51 indexes: `InteropIndexed` (one index for each kind of member, with casing, a sort order, a predicate, explicit names, two multi-member indexes, two unique ones, the whole-document GIN index and two on members, and the indexes on `mt_last_modified` and `mt_created_at`), `InteropTenantIndexed` (conjoined: global and per-tenant indexes, the index on `tenant_id`), `InteropTenantFirstIndexed` (conjoined with `StartIndexesByTenantId`), `InteropIndexedAnimal` (a hierarchy), two types indexed by attributes alone, and two with no index whose primary key names run past 63 characters (65, and 73 under conjoined tenancy), which Marten ends in a hash. The second shape stores enums as strings, which changes how an enum member is indexed. `InteropSeat`, a wrapper written as a bare number, is registered with `RegisterValueType` |
| `duplicated`, `duplicated-string-enums`, `duplicated-other-settings`, `duplicated-integers-under-string-enums` | The default, with the six duplicated-field documents of `DuplicatedFixtures.cs` (#42, `docs/marten/INDEXES.md`): `InteropDuplicated` (one duplicated field for each kind of member a column can hold: 25 columns, 24 under `duplicated-other-settings`, with an index callback, a `NOT NULL` column, a list with `pgType: "text[]"`, two nested members, a value type, and a computed index over a duplicated member and one that is not), `InteropDuplicatedList` (a `List<int>` in the `jsonb` column Marten picks), `InteropDuplicatedLetter` (a `char`), `InteropDuplicatedTenant` (conjoined, with a unique index over a duplicated field within a tenant), `InteropDuplicatedAnimal` with `InteropDuplicatedDog` (a hierarchy, with `Duplicate<TSub>`) and `InteropDuplicatedAnnotated` (`[DuplicateField]` and `[UniqueIndex(IndexType = DuplicatedField)]` alone). Four times: the serializer's enums as integers and as names, each with the duplicated fields' enum storage the same and the other (`Advanced.DuplicatedFieldEnumStorage`), and `duplicated-other-settings` also with `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false`, where `CreatedOn`, a `DateTime` with no zone, has no duplicated field: the JVM refuses a `LocalDateTime` in a `timestamp with time zone` column when the store is built |
| `duplicated-local-time-with-zone` | `duplicated-other-settings` with that field on `CreatedOn`. A shape of the console only, and no parity shape: it is there to measure what Marten does with such a write (finding 8) |
| `foreign-keys` | The default, with the fourteen foreign key documents of `ForeignKeyFixtures.cs` (#42, `docs/marten/INDEXES.md`, "Foreign keys") and their fourteen keys: `InteropFkBook` (a plain key, one with cascade actions, a name of its own and a hash index, one to a string id, one on a nested member, and one to `interop_external.customers(code)`, a table no store owns), `InteropFkProfile` (the id is the key, cascading), `InteropFkCategory` (a key to itself), `InteropFkAnnotated` (`[ForeignKey]`), four conjoined types (the tenant in the key, a name of its own, a referenced type that is not conjoined, a key declared before `MultiTenanted()`, and a generated name over 63 characters), and a hierarchy referenced by its root whose root holds a key |
| `foreign-key-to-sub-class` | A hierarchy and a document with a foreign key to a sub-class of it. A shape of the console only, and no parity shape: the JVM refuses the configuration, and the harness records what Marten builds for it (finding 9) |
| `foreign-key-declared-twice`, `foreign-key-attribute-and-registry` | One member made a foreign key twice with the same settings: through the registry twice, and by `[ForeignKey]` and again through the registry. Both runtimes build the one constraint. No parity shapes, because Marten's own check of a table with such a key throws, whichever runtime created it (finding 9) |
| `foreign-key-not-yet-declared` | The documents of `foreign-key-declared-twice` with no key: the tables it leaves are what the key is then added to |
| `foreign-key-declared-twice-differently`, `foreign-key-outside-on-id`, `foreign-key-single-to-conjoined` | Three more shapes of the console only: one member made a key twice, the second time with a cascading delete; a key to a table no store owns on the id member; a single-tenanted type with a key to a conjoined one. The JVM refuses the first two when the store is built and cannot put the third's tables together; the harness pins what Marten does with each (finding 9) |
| `search-indexes`, `search-indexes-unaccent` | The default, with the eight search index documents of `SearchFixtures.cs` (#42, `docs/marten/INDEXES.md`, "Search indexes") and their 23 search indexes: `InteropSearchWhole` and `InteropSearchConfigured` (the whole document: the default, `italian`, and a name and `french` set in a callback), `InteropSearchArticle` (three full-text indexes over members, one renamed in a callback, one over a nested member, and three ngram indexes, one with a name of its own), `InteropSearchWeighted` (three weighted indexes: the default, `french`, and `italian` with a given name), `InteropSearchDuplicated` (a member duplicated before its full-text and ngram indexes are declared and one duplicated after, and a weighted index over a member duplicated into a `text` column), `InteropSearchTenant` (conjoined, its indexes starting by tenant), `InteropSearchBook` (`[FullTextIndex]` on the class) and `InteropSearchPost` (`[FullTextIndex]` on members: a group of three with a `[DuplicateField]` member among them, another configuration, a name). The second shape sets `Advanced.UseNGramSearchWithUnaccent`, which changes every ngram index and adds the `unaccent` extension |
| `search-weighted-on-varchar-column` | One document with a weighted full-text index over a member duplicated into its default `varchar` column. No parity shape: both runtimes read the index as changed at every migration (finding 10) |
| `search-two-indexes-of-one-name` | A full-text index and an ngram index given one name in their callbacks. A shape of the console only: the JVM refuses it when the store is built, and Marten cannot apply it (finding 10) |
| `event-slice-live`, `event-slice-live-string` | The default with the three trip events of `EventSliceFixtures.cs` (#8) and no projection registered: the trip log is aggregated live. Guid stream ids, and string keys. Parity shapes |
| `event-slice`, `event-slice-string` | The same events with four inline single-stream snapshots (a conventional aggregate, one with an explicit `Evolve`, one with an `int` version member, one that is deleted by an event). Shapes of the console only until the JVM builds inline snapshots, the slice's next push: `EventSliceMartenRowsTests` measures on them what Marten writes |
| `event-metadata-guid-0` … `event-metadata-guid-15`, `event-metadata-string-0` … `-15` | `event-slice-live` with one of the sixteen combinations of `Events.MetadataConfig` (#43): bit 1 `CorrelationIdEnabled`, 2 `CausationIdEnabled`, 4 `HeadersEnabled`, 8 `UserNameEnabled`, for Guid stream ids and for string keys. Each combination is a signature of `mt_quick_append_events` of its own |
| `event-quick-guid`, `event-quick-metadata-guid`, `event-exclusive-lock-guid`, `event-quick-exclusive-lock-guid`, and the four with `string` | `event-slice-live` with `Events.AppendMode = Quick`, with `Quick` and every `Events.MetadataConfig` setting, with `Events.UseExclusiveLockOnConcurrentAppends` under the default mode, and with `Quick` and that lock (#43), for Guid stream ids and for string keys. Each is compared both ways by `EventQuickAppendInteropTests`, the function's form included |
| `event-conjoined-guid`, `event-conjoined-string` | `event-slice-live` (and its string-keyed twin) with `Events.TenancyStyle = Conjoined` (#44): the reads under conjoined tenancy |
| `event-tenants-guid`, `event-tenants-string`, `event-tenants-quick-guid`, `event-tenants-quick-string` | `Events.TenancyStyle = Conjoined` with a multi-tenanted inline snapshot of the trip events (#49), for Guid stream ids and string keys under each append mode. Parity shapes |
| `aggregation-edges` | Guid streams with the aggregates of `AggregationEdgeFixtures.cs` (#46): conventional aggregates whose `Create` and `Apply` take related event types, on each of the five paths Marten's source generator has, and aggregates that an event ends (`ShouldDelete`, `DeleteEvent<T>()`, an explicit `Evolve` returning null), live and inline, one of them soft-deleted. A parity shape |
| `aggregation-interop`, `aggregation-interop-quick`, `aggregation-interop-string`, `aggregation-interop-string-quick` | The aggregates both runtimes fold and store over one another's streams (#46, `AggregationInteropFixtures.cs`): a live aggregate, an inline snapshot and an inline snapshot whose id is a type wrapping the stream's, each started by one event, counting a second and ended by a third; for Guid streams and for string keys, under `QuickWithServerTimestamps` and under `Quick`. The strong-typed id is a tag type by itself in both stores (#51). Parity shapes |
| `tags`, `tags-quick`, `tags-string`, `tags-string-quick`, `tags-conjoined`, `tags-conjoined-string-quick`, `tags-by-value`, `tags-recording-types`, `tags-streams`, `tags-streams-string-quick` | Six tag types, one of each kind of value (`TagFixtures.cs`, #51), with tags by hand, from members and from a rule; for Guid streams and string keys under both append modes, with and without conjoined tenancy, under the two other values of `DcbConflictScope`, and with a tag type that is the stream's identity (the student for Guid ids, the course for string keys). No storage mode is named: tag tables are Marten's default. Parity shapes |
| `tags-mixed-case`, `tags-discovered` | `tags` with a table suffix in mixed case, and with tag types found from `[DcbTag]` members only: what Marten does with them (finding 20). Not parity shapes |
| `projections-interop`, `projections-interop-string` | The projections of `ProjectionInteropFixtures.cs` (#50), inline: a multi-stream projection with an identity, identities and a delete event, one fan-out after the grouping and one before it, and an event projection that enriches, stores and deletes; for Guid streams and for string keys. Parity shapes |
| `flat-tables`, `flat-tables-string`, `flat-tables-enum-names` | The flat tables of `FlatTableFixtures.cs` (#50), inline: a row per stream with a column for each kind of value, whose later events count, set and delete, and a row per account with an index; for Guid streams, for string keys, and with `DuplicatedFieldEnumStorage.AsString`. Parity shapes |
| `flat-tables-same-names`, `flat-tables-mixed-case` | Shapes of the console only: a flat table written by two event types of one simple name, and one with upper-case letters in its name (finding 18) |
| `projections-interop-probes` | A shape of the console only: a multi-stream projection with conventional methods and an event projection that starts a stream (finding 17), neither of which the JVM has |
| `event-slice-live-indexes` | `event-slice-live` with `EnableUniqueIndexOnEventId` and `EnableEventTypeIndex` (#43). A parity shape |
| `event-ignored-index` | `event-slice-live` with `Events.IgnoreIndex("idx_mt_events_outside_headers")` (#43): an index somebody else made on `mt_events` |
| `event-names-mapped`, `event-names-smarter`, `event-names-full` | `event-slice-live` with the seven cargo events of `EventOptionFixtures.cs` (#43): under the classic style with `MapEventType`, `MapEventTypeWithNameSuffix` and `MapEventTypeWithSchemaVersion`; under `SmarterTypeName`, with one nested type added before the style is set; under `FullTypeName`, where the JVM store maps each shared type to the .NET full name |
| `json-camel`, `json-camel-string-enums`, `json-snake-string-enums` | The serializer settings a .NET store shares JSON with a JVM store under (#31): `UseSystemTextJsonForSerialization` with `Casing.CamelCase`, with `Casing.CamelCase` and `EnumStorage.AsString`, and with `Casing.SnakeCase` and `EnumStorage.AsString`. The JVM store's names are the JVM's own (`taskId`), so no shape has Marten's default casing here. They also register `MemberTypesRecorded` and `MemberTypesDocument`, the fixture of every supported member type (`MemberTypes.cs`). Not schema parity shapes: the event store's schema is the default's |

Every shape also registers the fixture event types and the fixture documents (`Shapes.Baseline`): `InteropUser`
with the default mapping, and for document storage (#34) `InteropLedger` with numeric revisions, `InteropNote` with
conjoined tenancy and a string id, `InteropTenantLedger` with both, and for the public session calls (#36)
`InteropCoupon`, keyed by a strong-typed id around a Guid, and `InteropDailyTotal`, keyed by a day (`DateOnly`).
For the document features of #37 it registers eight more: `InteropContract` (a Guid version in a member,
`IVersioned`), `InteropMeter` (a numeric revision in an `int` member, `IRevisioned`), `InteropArchive` (soft-deleted,
`ISoftDeleted`, with the index on `mt_deleted_at`), `InteropAudit` (`ITracked`, both timestamps in members, and the
headers column), `InteropVehicle` (a hierarchy of three sub-classes, one of them nested), `InteropTenantArchive`
(soft-deleted under conjoined tenancy), `InteropBare` (no informational column) and `InteropEverything`, one table
with every feature that adds a column (conjoined tenancy, soft delete with its index, numeric revisions, a sub-class
and the five opt-in metadata columns).
For patching (#39) it registers `InteropPatched`, the document the patch operations run on (numbers of each kind, a
nested object, an array, lists and dictionaries), with the default mapping.
`JvmStoreSchema.optionsFor` registers the same fifteen types with the same mappings, so every schema check covers
their tables, on every parity shape and in both directions. The numeric ids of #38 are not in the baseline: the
two shapes above register them, on both sides, so every other shape stays a store with no `mt_hilo`. Where .NET reads a marker interface the JVM twin carries
the member annotation.

## The checks, and what is live

| Check | Test class | Status |
|---|---|---|
| **Schema parity, .NET to JVM**: weasel's diff of the JVM store's schema objects against a schema .NET Marten created is empty, and .NET created nothing the store does not define | `SchemaParityTests` | **Live** (#32), on the store's own objects (`DocumentStore.storage.allObjects()`), for the shapes of `InteropShapes.parity`, first of them `default`, `metadata`, `string-streams`, `conjoined`, `string-streams-conjoined`, `string-conjoined-metadata`, `event-indexes`, `numeric-ids`, and since #42 `indexes` and `indexes-string-enums`, the four `duplicated*` shapes, `foreign-keys`, `search-indexes` and `search-indexes-unaccent`. The store's own `assertDatabaseMatchesConfiguration()` runs against the same schemas. The stand-in (weasel's model of the schema, read back by introspection) still runs beside it, as the check on weasel's introspection |
| **Schema parity, JVM to .NET**: .NET Marten's migration finds nothing to change in a schema the JVM created | `SchemaParityTests` | **Live**, twice per shape: the store's objects written with weasel's DDL, and a schema the store applies itself (`applyAllConfiguredChangesToDatabase()`, under its advisory lock) |
| **A schema created with other event settings is migrated, not refused** (#43; this was the shared-database check of #32) | `SharedDatabaseCheckTests` | **Live** (`docs/marten/STORE_OPTIONS.md`, "The shared database"). **The migration, object by object:** for each of `rich`, `quick`, `no-bigint-events` and `metadata`, .NET creates the schema twice; Marten migrates one copy to the default settings and the JVM store the other; then Marten's default store finds no difference in the schema the JVM migrated, the JVM store finds none in the one Marten migrated, and the store with the old settings finds the same differences in both. For `string-streams` neither runtime can migrate: Marten's apply fails over `42804` and the JVM's over the same, and both leave the schema as it was. Against `default` the JVM store asserts and applies and changes nothing. **The consequence, both ways:** Marten with all four metadata settings on creates a schema and starts a stream; the JVM store with none migrates at its first use and appends; Marten's next append fails (`MartenCommandException`, `42883`) and its assert reports `mt_quick_append_events: Update`; Marten migrates back and appends; the JVM's next append is weasel's `CommandException` over `42883` and its assert fails; an apply restores its form, and the stream holds every event either wrote |
| **.NET writes, the JVM reads**: event type aliases, metadata, JSON shapes, enum storage | `DotnetWritesJvmReadsTests` | **Live** at the row level: read through weasel's batched query with the harness's own readers of a row, JSON compared as trees, bound to the JVM twins of the fixtures with the store's serializer, and held token for token against what that serializer writes for the same values (#31). The .NET store is on Marten's default casing (`TaskId`), which no JVM setting stores, so the twins name every member with `@JsonProperty` |
| **The JVM writes, .NET reads** | `JvmWritesDotnetReadsTests` | **Live**, on a JVM store over the schema .NET created: one session starts a stream through `session.events` (for its own `TaskSummary` class, with the timestamps of the store's clock) and stores a document, in one save; Marten reads the stream, builds its aggregate, loads the document, and appends on from there, and the JVM appends naming the version .NET left (a stale one is refused by the function). The bodies are written by the store's serializer from the JVM twins of the fixtures, whose members carry their .NET names with `@JsonProperty` (#31) |
| **Documents, both directions** (#34) | `DocumentInteropTests` | **Live**, on the store's own document storage in one schema .NET created: .NET loads what the JVM stored and the JVM loads (`load`, `loadMany`) what .NET stored, for the default mapping, numeric revisions, conjoined tenancy with a string id, and conjoined tenancy with numeric revisions; each side writes over the other's revision; a conjoined document is seen in its tenant only. The JVM stores through the public `store` (#36) |
| **The public session calls, both directions** (#36) | `DocumentCallsInteropTests` | **Live**, in one schema .NET created, for a document keyed by a strong-typed id around a Guid and one keyed by a day: .NET loads (`LoadAsync`, `CheckExistsAsync`) what the JVM's `insert` and `update` wrote and finds nothing after its `delete`; the JVM loads what .NET's `Insert` and `Update` wrote and finds nothing after its `Delete`; an insert of an id the other side stored and an update of an id nobody stored are refused on both sides by exceptions of the same names (.NET's are `JasperFx.DocumentAlreadyExistsException` and `Marten.Exceptions.NonExistentDocumentException`); and the `data` column is equal, as jsonb text, whichever side's `store` wrote the row |
| **The document features, both directions** (#37) | `DocumentFeaturesInteropTests` | **Live**, in one schema .NET created, through the console's `feature-calls`. **A Guid version:** each side reads the other's `mt_version` into its member and updates at it (`updateExpectedVersion` / `UpdateExpectedVersion`), and a store or an update at a stale version is `ConcurrencyException` on both (.NET's is `JasperFx.ConcurrencyException`). **Numeric revisions:** in an `int` member (an `integer` column) and with no member (a `bigint` one, the write at a revision the caller names that #36 left out): `updateRevision` / `UpdateRevision` by one side is the revision the other reads, a revision that is not higher is refused on both, and the `try` form changes nothing on either. **Soft delete:** each side loads by id the row the other marked, with the deletion in its members, each side's store brings it back for the other, and a hard delete removes the row. **Metadata:** the correlation id, causation id, user name and headers of the writing session, `mt_created_at` and `mt_last_modified` are read by the other side into its members and its `metadataFor` / `MetadataForAsync`, and the four tracking columns hold the same text whichever side wrote them. **A hierarchy:** a truck, a bus, a nested trailer and a plain vehicle stored by either side are loaded through the root as their own class by the other, and `mt_doc_type` holds the same alias. **The same id under two tenants** is two documents on both sides, soft-deleted and hard-deleted one tenant at a time |
| **Numeric ids through HiLo, both runtimes on one schema** (#38) | `NumericIdInteropTests` | **Live**, each test in a schema of its own, through the console's `numeric-ids`. **Interleaved:** a JVM store and two .NET stores store new documents with unassigned ids in turn, for an `int` id, a `long` id in blocks of five and a strong-typed `int` id; no id is issued twice, no block is drawn from by both, and each side loads the other's by id. The ids are checked by the block each falls in, since each store, .NET or JVM, also reserves the block after the one it issues from (the prefetch). **The rows:** `mt_hilo.entity_name` is `InteropCounter`, `interop_tallies` and `InteropBill` in a schema only .NET wrote to and in one only the JVM store wrote to, and a .NET store on `AutoCreate.None` draws from the rows the JVM store made. **A floor reset** by .NET is seen by the JVM store once the block it holds and the one it had prefetched are used up, and one by the JVM store by a .NET store started afterwards. **The objects Marten's schema leaves out** (`numeric-ids-outside-the-schema`): finding 3 below |
| **Patching, both directions** (#39) | `PatchingInteropTests` | **Live**, in one schema .NET created, through the console's `patch-calls` (`docs/marten/PATCHING.md`). **Every operation:** 44 named patches are each applied by the JVM to a document Marten wrote and by Marten to a document the JVM wrote; the two `data` columns are equal as `jsonb` text, and each store loads both documents and reads what the other reads. **The columns:** a patch by either side writes the session's `correlation_id`, `causation_id` and `last_modified_by`, a new `mt_version` and `mt_last_modified`, and leaves `headers`, `mt_created_at` and `mt_dotnet_type`; a numeric revision goes up by one per patch whichever side patched, and neither side checks a version. **The rows:** neither side reaches a soft-deleted document, another tenant's document with the same id, or a document of another class of the hierarchy. **Measured, finding 4:** a rename or a duplicate of a member the document does not hold fails the save on both sides, and a dictionary key that holds a `.` is silently missed by Marten and refused by the JVM |
| **Bulk insert, both directions** (#40) | `BulkInsertInteropTests` | **Live**, in one schema .NET created, through the console's `bulk-calls` (`docs/marten/BULK_INSERT.md`). **Each of the four modes:** on a plain table, a conjoined table with a string id, a hierarchy and a soft-deleted type the JVM copies four documents and .NET four, in two `COPY`s each, each side loads all eight, and a second call on the stored ids ends as the mode says on both sides. **The row:** one copied by the JVM and one copied by .NET have the same columns apart from the id, the version, the two times and `mt_dotnet_type`. **Overwrite if the version matches** on a Guid version and on a revision, each side at the version the other wrote, and a stale one skipped without an error. **Soft delete:** an overwrite brings back what the other side deleted. **Numeric ids** (the `numeric-ids` shape, a schema of its own): both sides copy documents with no id and draw from one `mt_hilo` row. **The schema** is the same for both sides afterwards, with no temporary table left |
| **Raw SQL that reads, both directions** (#41) | `RawSqlInteropTests` | **Live**, in one schema .NET created, through the console's `sql-calls` (`docs/marten/RAW_SQL.md`). Each side writes half of the documents of a plain table, a conjoined table with a string id, a hierarchy, a soft-deleted type and a type with a Guid version. **The same text and values on both sides,** on a lightweight, an identity-map and a query session: fragments (a `where`, capitals, a bare condition, an `order by`, the table's alias), another placeholder character, a named parameter, a whole select, a `with`, scalars, and the advanced calls (documents, a document beside a count, a stream, a scalar); the rows are equal by class, id, member and the members read from a column. **Pinned for Marten:** no tenant, soft-delete or class filter on a query by SQL; a sub-class asked for over another class's row fails; advanced SQL reads `id, data, …` on a lightweight and an identity-map session and `data, …` on a query session, where the JVM reads either on each. **Sequences:** both sides draw from one sequence in turn, by name and by object name, one of them with a name that needs quotes |
| **Indexes, both directions** (#42) | `SchemaParityTests`, `IndexInteropTests` | **Live** (`docs/marten/INDEXES.md`). **The definitions:** the two index shapes are parity shapes, so every one of their 51 indexes is compared both ways with the rest of the schema: the JVM store's objects against a schema .NET created, and Marten's own migration against a schema the JVM created and one it applied. The check that weasel writes a schema again from what it read leaves these two shapes out: an index read from the catalog is held in the comparison's form, which PostgreSQL does not take as a statement for an expression. **Unique indexes:** in a schema .NET created and in one the JVM created, a write one runtime's unique index refuses is refused when the other runtime makes it, for a lower-cased index with an explicit name, an index over two members with its derived name, an update into a taken value, an index within a tenant and one across tenants; .NET raises `JasperFx.DocumentAlreadyExistsException` and the JVM `DocumentAlreadyExistsException`, each over 23505 on the same index. Two documents of one save that share a unique value are refused by both |
| **Duplicated fields, both directions** (#42) | `SchemaParityTests`, `DuplicatedFieldInteropTests` | **Live** (`docs/marten/INDEXES.md`, "Duplicated fields"). **The columns and their indexes:** the four duplicated-field shapes are parity shapes, so every column's name, type and nullability and every index is compared both ways. **Every write path:** in a schema .NET created and in one the JVM created, under each of the four shapes, a full document, a sparse one and five at .NET's two extremes and with a seventh digit of a second, written by .NET Marten and by the JVM through `store`, `insert`, `update` and a bulk insert in three modes, leave the same values in every duplicated column (`tags` apart in the rows a bulk insert copies, which Marten's cannot write); so does a patch, in the columns it refreshes. **Fractions of a second:** 28 times around a microsecond and around 2000-01-01 hold the same values after Marten's `Store` and after the JVM's, and the value is Npgsql's cut of the ticks. **Writes Marten refuses:** a list in `jsonb`, a UTC time in a column with no zone, a time with no zone in a column with one, an offset that is not zero, and a bulk insert of a `string[]`, each recorded with its error. **A hierarchy, a conjoined table and annotations:** the same, and a unique index over duplicated fields refuses the same writes from either runtime, each with its `DocumentAlreadyExistsException`. **The fill:** the JVM's migration adds the columns to a table with rows, and the rows it filled equal rows .NET Marten stores, inserts and updates, the extremes and the fractions included (finding 8) |
| **Foreign keys, both directions** (#42) | `SchemaParityTests`, `ForeignKeyInteropTests` | **Live** (`docs/marten/INDEXES.md`, "Foreign keys"). **The constraints:** `foreign-keys` is a parity shape, so every key's name, columns, referenced table and cascade actions, every column a key adds and every index on one are compared both ways with the rest of the schema. **The same writes refused:** in a schema either runtime created, a reference to a document that is not there (stored, inserted or moved by an update), a delete of a referenced document, a reference to another tenant's document between two conjoined types, a reference to a missing row of a table no store owns, and the same for a key on the id, on a nested member, to a string id, to the type itself, to a hierarchy's root and declared by attribute: Marten raises `MartenCommandException` and the JVM `CommandException`, each over 23503 on the same constraint. **The same writes made:** a cascading delete from either runtime removes the other's documents, and a save handed over in an order the keys would refuse (the referencing document first; the referenced document deleted first; a sub-class before the document its root's key names) is saved by both |
| **Search indexes, both directions** (#42) | `SchemaParityTests`, `SearchIndexInteropTests` | **Live** (`docs/marten/INDEXES.md`, "Search indexes"). **The definitions:** the two search shapes are parity shapes, so each of their 23 full-text, weighted and ngram indexes is compared both ways with the rest of the schema, with the accents kept and taken off; under the setting both stores hold the `unaccent` extension. **The indexes at work:** in a schema either runtime created, through the console's `search-calls`, Marten's `Search`, `PlainTextSearch` and `NgramSearch` find the documents the JVM stored and the ones .NET stored: the whole document, a member index (a word in another member is not found), the index of another configuration over a nested member, the weighted index with null members, trigrams of a member, a nested member and a duplicated column, the group the attribute makes, one tenant's documents; `creme` finds `Crème` only under the setting. The JVM has no search operators yet, and reads the same rows by SQL over the indexed expressions |
| **Inline snapshots, both directions** (#8) | `SchemaParityTests` (the shapes `event-slice` and `event-slice-string`), `EventSnapshotInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Inline snapshots"), for Guid stream ids (four snapshot types: conventional methods with a version found by name, an explicit projection with a `long` version, a type that says it is revisioned with an `int`, a type with no version member) and for string keys (two). **Schema:** the snapshot tables of either runtime are the same, and neither reads the other's schema as changed. **Each way:** a snapshot one runtime writes in the commit of its events is loaded by the other as a document at the stream's version, and the other's next append goes on from it. **The rows:** the same column by column after a start, a plain append and an append none of whose events a snapshot takes, but the times and `mt_dotnet_type`. |
| **Fetch for writing, both directions** (#8) | `EventFetchInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Fetch for writing"), on the shapes `event-slice` and `event-slice-string`, through `FetchForWritingAsync` / `FetchForExclusiveWritingAsync` and the JVM's `fetchForWriting` / `fetchForExclusiveWriting`. **Each way:** a stream one runtime wrote is fetched for writing by the other, with the aggregate the other kept inline or folded live from the events of both, and appended to through the handle; a stream that is not stored is fetched by both as a new one. **The conflict:** raised on whichever loses, at its save when the other appended behind its handle (`EventStreamUnexpectedMaxEventIdException` on both), and at the fetch when the version it expects has been passed (`ConcurrencyException` on both, with one message). **The lock:** an exclusive fetch by either makes the other's append wait for its save. The order of two writers is made by a sign in the database, never by a sleep |
| **A session of fetches, call by call** (#48) | `FetchScriptInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Fetch for writing"), on the shapes `event-slice` and `event-slice-string`, through the console's step `script` (`Program.FetchScript.cs`): thirty lists of calls (fetches for writing, with an expected version, exclusive, several at once and in a batch, the latest and the projected aggregate, lambdas, appends, saves, and appends by another session in between), each run in one session by Marten and by the JVM, on a stream Marten wrote and on one the JVM wrote, for an aggregate kept inline and one folded live. **Equal, call by call:** the handles' starting and current versions, the aggregates with their version members, the kind of the refusal, and what a read costs (Marten's commands, the JVM's round trips); a save costs the JVM no more than Marten. **Equal afterwards:** the stream's row, its events' versions, types and bodies, and the snapshot's row. **One difference, asserted by name:** after a refused save Marten's session sends the refused event statements again with its next save, so a retry in the same session is refused, and the JVM's is saved. **With the aggregate write cache on in both stores** the same scripts and fourteen of several sessions (an entry that is current, behind, taken by a closed session, refused) give the same answers and rows. Two differences: Marten's fetch of one stream takes a second command for an inline entry that is behind, and the JVM's none (in the recorded costs); and, asserted by name, Marten's session goes on with an aggregate its save has cached, so in two live scripts it answers with events counted twice or left out, where the JVM's session reads again. Marten's calls by cost are recorded in `build/spike-results/fetch-script-interop.md` |
| **Appends that name a version or a lock, both directions** (#43) | `EventLockedAppendInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Appends that name a version or a lock"), on the shapes `event-slice` and `event-slice-string`, through Marten's `Append(stream, expectedVersion, …)`, `AppendOptimistic` and `AppendExclusive` (the console's `append` step with a `mode`) and the JVM's `appendExpectingVersion`, `appendOptimistic` and `appendExclusive`. **A named version:** each names the version over the other's events and is stored; a version the stream is not at is refused by both at the save (`EventStreamUnexpectedMaxEventIdException`) with nothing written. **The optimistic append:** stored over the other's events, and refused on whichever loses when the other appended between its read and its save. **The exclusive append:** by either makes the other's plain append wait for its save, so the versions come out in the order of the lock; against the other's lock it is refused by both as `StreamLockedException`, .NET after its session's one-second timeout and the JVM after its own. **A stream that is not stored:** both refuse an optimistic and an exclusive append as `NonExistentStreamException`. **An archived stream:** a stream Marten archived (`ArchiveStream`; the JVM archives nothing yet) refuses the JVM's plain append and its append that names the version as `ArchivedStreamException` with nothing written, and Marten's own append the same way. **A version below the event count (a recording of a difference, filed upstream as JasperFx/jasperfx#1519, which turns the test's Marten half round):** both refuse `Append(stream, expectedVersion, events)` at the call; Marten's session then holds the refused call's events with no expected version and its next `SaveChangesAsync` stores them, where the JVM's session holds nothing of the call (the console's step `append-refused-then-save`; a stored stream, after a plain append in the session, a stream not stored, a negative version). Results: `build/spike-results/event-locked-append-interop.md` |
| **Tombstones, both directions** (#43) | `EventTombstoneInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Tombstones"), on the shapes `event-slice-live`, `event-slice-live-string`, `event-names-full` and the two metadata shapes with every column. **The rows:** Marten fails a save behind its append (`append-then-refused-sql`) and the JVM one (an operation that refuses its own answer); the tombstone events of both are compared as JSON of every column but `id`, `seq_id`, `version` and `stream_id`, and are one value; `version` equals `seq_id` in each; the tombstone stream's row is the same from both. **Reads:** a console process that has had no failed save reads the JVM's tombstone stream (`FetchStreamAsync`) as `JasperFx.Events.Tombstone`, and a JVM store that wrote none reads Marten's as `Tombstone`, with the time nobody set as 0001-01-01T00:00Z. **Appends:** each appends to the stream the other's failed save was for, at version 3, and `seq_id` runs from 1 with no gap. **A refusal by the server behind the append:** two tombstones from either (#54); on a connection that does not unwrap to pgJDBC's the JVM leaves two unfilled sequence numbers, Marten reads the stream untouched and its next append is one past the gap (`build/spike-results/event-tombstones-interop.md`) |
| **A save the server refuses behind its append** (#54) | `RefusedSaveInteropTests`, `SchemaParityTests` | **Live** (`docs/marten/EVENTS.md`, "A refusal behind the append"), on the shapes `refused-saves` (Guid ids, the default mode) and `refused-saves-string-quick`, through the console's `refused-saves`: an append of two tagged events, then a later stream at another version, a start of a stored stream, a unique index, a foreign key or SQL that fails. Both runtimes raise the same failure and leave the same tombstones, tag rows and version rows of the tags, and neither leaves a gap. A fresh console process reads the JVM's tombstones, reads by the tags, decides over them and appends behind |
| **The `Quick` append mode and the exclusive lock, both directions** (#43) | `EventQuickAppendInteropTests`, `EventTombstoneInteropTests` (two `Quick` configurations), `SharedDatabaseCheckTests` (the mode and the lock changed over rows) | **Live** (`docs/marten/EVENTS.md`, "The `Quick` append mode"), on the eight shapes `event-quick-*`, `event-quick-metadata-*`, `event-exclusive-lock-*` and `event-quick-exclusive-lock-*`, in three console processes through `batch`. **The schema:** weasel's diff of the JVM store's objects against the schema Marten created is empty and Marten finds nothing to change in a schema the JVM applied; the function Marten created has no `timestamps` and writes `now()` under `Quick`, and locks the stream's row `for update` under the lock. **The rows:** each runtime starts a stream of three events and appends two, with a timestamp of the application's on one event of each call; version, type, data, tenant, the archived flag and the four metadata columns are the same from both, and so is the row of `mt_streams`. **The timestamps, one rule on both:** a start keeps the application's timestamp; under `Quick` an append carries the server's time whatever the application set, the same for both events of the call, and under the default mode it keeps the application's. **Each over the other's:** each reads the other's stream and appends to it. **The lock:** with a key-share lock held on the stream's row, an append by Marten and one by the JVM each wait until it is released under the exclusive lock, and are stored at once under the default. **A start that fails** (`event-quick-*`, schemas of their own): Marten fills a start the server refuses behind it and a start beside a start of a stored stream with tombstones at the sequences the inserts returned; the JVM fills all three with the same rows (#54); a start of a stored stream alone draws nothing on either; Marten's next start is one past the last tombstone. **The mode and the lock changed over rows:** `Quick` to the default mode and back for both identities, the lock on and off, and `Quick` with every metadata setting to the default mode: Marten's apply and the JVM's first use leave the same function in the catalog and every column of the rows that were there unchanged, and each runtime reads and appends in the schema the other migrated. Findings in `build/spike-results/event-quick-append-interop.md` |
| **The reads of a stream, its state and one event, both directions** (#44) | `EventReadInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Reads"), in ten store configurations: the default append mode and `Quick`, each with no metadata setting and with all four, and the default mode with the streams' aggregate registered as an inline snapshot, each for Guid ids and for string keys, each in a schema .NET created. Marten starts a stream and appends to it, starts a second one and archives it (`ArchiveStream`), and the JVM writes the first stream again as its own; the second event of each call carries a timestamp of its own, years ahead, so the times of a stream are out of order. **Then both make the same reads of the same rows:** `FetchStreamAsync` and `fetchStream` within fourteen bounds (a version, a first version, a time and a microsecond before it, combinations; zero, negative, past the end, a window that ends before it starts) over Marten's stream, the JVM's, the archived one and one nobody wrote; `FetchStreamStateAsync` and `fetchStreamState` for the four (every member, the archived one saying so, none for the fourth); `LoadAsync(Guid)` and `load(id)` for every event, the archived ones included, and for an id that is not stored; `LoadAsync<T>` and `load(type, id)` for an event of the type, of another type (`System.InvalidCastException`, `ClassCastException`) and for an id that is not stored. **And the state, the bounds and the loads again in one batch by each runtime,** Marten's through `IBatchedQuery.Events` and its two stream plans, the JVM's through `batch.events` and its own: the four answers of each read are the same, and the JVM's batch is one request. **And both answer 39 queries over the events of every stream** (`QueryEventsAsync(EventQuery)` and `queryEvents(EventQuery)`): each filter alone (one type, several, a stream in the store's form and in another, a text of the other identity, sequence and time windows at an event and a microsecond beside it, the tenant, the three metadata values), the pages (a second page, page 0, a negative page, one past the end, a page of size 0) and combinations; the total, the page number and size as reported and the page's events by id in order are the same, the six that filter on a metadata column are refused by both on a store that does not write it, naming the same filters, and a negative page size is refused by each in its own way. The JVM reads through a store that wrote none of the streams, as each console process is one, so the state's aggregate type is found by both among their projections or by neither (finding 14). Recorded in `build/spike-results/event-read-interop.md` |
| **Event metadata, both directions** (#43) | `EventMetadataInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Metadata"), for each of the sixteen combinations of `Events.MetadataConfig` and both stream identities (thirty-two store configurations, in three console processes through `batch`). **The schema:** weasel's diff of the JVM store's objects against the schema Marten created is empty, the JVM store's own check of that schema passes, and Marten's migration finds nothing to change in a schema the JVM store applied: sixteen signatures of `mt_quick_append_events` each way. **The rows:** the same three events are written by each runtime from a session that carries a correlation id, a causation id, a user name and three headers (a text, a number, a boolean), the second event with its own id, timestamp, correlation id, causation id, user name and headers: the four metadata columns are equal row by row, a setting that is off leaves its column NULL, the session's header wins a name both carry, the event's own id and timestamp are kept by both, and a stream from a session that set nothing has NULL in all four. **The reads:** each runtime reads the other's events with their metadata, and Marten folds the JVM's stream. Recorded in `build/spike-results/event-metadata-interop.md` |
| **Event type names and the event table indexes, both directions** (#43) | `EventNamingInteropTests`, `EventIndexInteropTests`, `SchemaParityTests` (the shape `event-slice-live-indexes`) | **Live** (`docs/marten/EVENTS.md`, "Event type names", "Indexes on the event tables"). **Names:** on `event-names-mapped`, `event-names-smarter` and `event-names-full` each runtime starts a stream of the same eight events; the `type` column holds the same names from both (a mapped name, a name with a suffix, a name with a schema version, a nested type under the smarter style, a type registered before the style was set keeping the classic name, the .NET full names), the JVM reads Marten's events as its own classes and Marten reads the JVM's as its own, whose `mt_dotnet_type` names a Java class. **The unique index on the event id:** a second event of one id is refused from either runtime over 23505 on `idx_mt_events_event_id`, with nothing of the save stored. **An ignored index:** a GIN index made outside the stores on `mt_events (headers)` is left alone by both migrations under `IgnoreIndex` / `ignoreIndex`, and both would drop it without. Recorded in `build/spike-results/event-naming-interop.md` and `event-index-interop.md` |
| **Which method an event reaches, and what an ending event does** (#46) | `AggregationEdgeInteropTests`, `SchemaParityTests` (the shape `aggregation-edges`) | **Live** (`docs/marten/EVENTS.md`, "Which method an event reaches", "An ending event"), in a schema .NET created. Marten writes and aggregates 135 streams (`aggregation-calls`); the JVM writes the same saves to streams of its own in the same schema and gives the same live aggregate, the same aggregate at each version and the same last known aggregate, and for the five inline kinds leaves the same snapshot row after each save (the revision, the deleted mark, the document) and loads the same document. Eight tests pin Marten's answers themselves, so a Marten that answers differently fails here first. Written to `build/spike-results/aggregation-edge-interop.md` |
| **Aggregation, both directions** (#46) | `AggregationInteropTests`, `SchemaParityTests` (the four shapes `aggregation-interop…`) | **Live** (`docs/marten/EVENTS.md`, "With a .NET store on the same schema"), in four store configurations (Guid ids and string keys, each under both append modes), each in a schema .NET created. For a live aggregate, an inline snapshot and an inline snapshot with a strong-typed id, over four streams each (one that grows, one an event ends and later events start again, in one save and across saves, and one that ends): **Marten writes twelve streams and the JVM reads from them what Marten reads** (the live aggregate, the aggregate up to each version, from each version and up to the timestamp of each event, the last known aggregate alone, at each version and at each timestamp, the snapshot loaded by its id); **the JVM writes twelve of the same saves,** leaves the row Marten left after each save (the revision, the document's members, the form of the id in the JSON) and Marten reads from them what the JVM reads and what it read from its own; **and both write twenty-four streams in turn,** Marten first and the JVM first, a save each: after every save the snapshot's row is the one a single writer leaves, a snapshot one runtime deleted is started again by the other, and both read the stream the same. Written to `build/spike-results/aggregation-interop.md` |
| **Inline projections beyond a single stream, both directions** (#50) | `ProjectionInteropTests`, `SchemaParityTests` (the shapes `projections-interop` and `projections-interop-string`) | **Live** (`docs/marten/PROJECTIONS.md`), for Guid streams and string keys, each in a schema .NET created. The same six saves are made by Marten alone, by the JVM alone, and by both in turn, each way: after every save the rows of a multi-stream projection, of a fan-out and of an event projection are the same in all four (the id, the revision and the JSON as the server prints it), so each runtime goes on from the documents the other projected, and each save makes the same number of loads. An event whose data an enrichment changed has the same stored body from both. What differs or is recorded of Marten alone is finding 17. The run writes its rows to `build/spike-results/projections-interop.md` |
| **Flat tables, both directions** (#50) | `FlatTableInteropTests`, `SchemaParityTests` (the three shapes `flat-tables…`) | **Live** (`docs/marten/PROJECTIONS.md`), for Guid streams, string keys and enums held as names, each in a schema .NET created. The same seven saves are made by Marten alone, by the JVM alone, and by both in turn, each way: after every save the rows of both tables are the same in all four, as the server prints them, and no save makes a request beside its own. The tables, their index and every function are compared both ways by the schema checks. What Marten does with a name with upper-case letters, with two event types of one simple name and under `AutoCreate.None` is finding 18. The run writes its rows to `build/spike-results/flat-tables-interop.md` |
| **The reads under conjoined tenancy, both directions** (#44) | `EventReadTenancyInteropTests` | **Live** (`docs/marten/EVENTS.md`, "Reads"), in two store configurations (`event-conjoined-guid`, `event-conjoined-string`: the events conjoined by tenant, Guid ids and string keys), each in a schema .NET created. Marten starts one stream id under the tenant `red` (three events) and under `blue` (two), and the JVM does the same with a second id. **Then a session of `red`, of `blue` and of the default tenant, on both runtimes, makes the same reads of the same rows:** `FetchStreamAsync` and `fetchStream` within three bounds and `FetchStreamStateAsync` and `fetchStreamState` (the session's tenant's stream of that id, and nothing for the default tenant); `LoadAsync(Guid)` and `load(id)` for each of the ten events and `LoadAsync<TripLeg>` and `load(TripLeg, id)` for each of the four legs, **the one read that differs, on purpose (#47):** Marten finds each whatever the session's tenant, carrying the tenant it was written under (JasperFx/marten#6464), and the JVM finds it for a session of the event's own tenant only, and the test asserts both; the same in one batch, with the same difference in its loads; and ten queries by an `EventQuery` (the session's tenant's events when the query names no tenant, the named tenant's whatever the session's). The console's `start`, `append`, `reads` and `query` steps take a `tenant`. Recorded in `build/spike-results/event-read-tenancy-interop.md` |
| **Events by their tags, call by call** (#51) | `TagScriptInteropTests`, `SchemaParityTests` (the ten shapes `tags…`) | **Live** (`docs/marten/DCB.md`), each shape in a schema .NET created. The same scripts of starts, appends, saves, deletes and reads by tags run on Marten, on the JVM and on both in turn: the same events, tags, aggregates, answers and refusals, the same rows of the tag tables and of `mt_dcb_tag_version`, and the round trips of each call side by side. What Marten answers otherwise is asserted by name, so the release that changes it fails the test (finding 20). The boundaries run the same way: decisions over tags that are saved, lost, given up and made again, against the other session's appends and deletions. So do the listing of each tag type's values, a page at a time and by tenant, and decisions whose tag names the stream |
| **Sessions of several tenants, call by call** (#49) | `TenantScriptInteropTests`, `SchemaParityTests` (the shapes `event-tenants-…`) | **Live** (`docs/marten/EVENTS.md`, "Conjoined tenancy"), through the console's step `tenant-script` (`Program.TenantScript.cs`), on the four conjoined shapes and on `event-slice` and `event-slice-string`, where a tenant names nothing. Thirty-four lists of calls (appends of every kind, reads, aggregations, fetches for writing, saves), each by the session's own tenant or by a session nested in it, with saves that hold one stream id for two tenants and saves that are refused, on streams Marten wrote and on streams the JVM wrote. **Equal, call by call:** the answers with their tenants, the kind of the refusal and the cost (the JVM's never more round trips than Marten's commands). **Equal afterwards:** the rows of the streams, the events and the snapshots, and the tombstones of a save that failed for two tenants. One difference, asserted by name, on the single-tenancy shapes only (finding 19). Recorded in `build/spike-results/tenant-script-interop.md` |
| **The event slice, both directions** (#8) | `SchemaParityTests`, `EventSliceInteropTests`, `EventSliceMartenRowsTests` | **Live** (`docs/marten/EVENTS.md`), through the store's public `session.events` and the console's `event-calls`, for Guid stream ids and for string keys, in one schema .NET created. **Each way:** a stream one runtime starts is read event by event, aggregated live and appended to by the other, and the first then reads what both wrote. **The rows:** for a typed start, an untyped start and an append that starts a stream, every column of the `mt_streams` row and of each `mt_events` row is the same from either runtime, but the ids, the sequence, the times and `mt_dotnet_type`. **Both at once:** .NET and the JVM appending to one stream leave every append in it once, in one version sequence with no gap, and neither is refused. **A failed save:** the stream row at version 0 a refused start on Marten's side leaves is read by the JVM as a stream with no events, and a refused start on the JVM leaves no row. **What Marten writes** for the slice is recorded from Marten itself (finding 11) |
| **Every supported member type, both directions** (#31) | `MemberTypeRoundTripTests` | **Live**, under four pairs of settings that give both sides the same names (`MemberTypeShapes`: a default JVM store with a .NET store on camel case, with enums as integers and as strings; both on camel case; both on snake case with enums as strings), for a Kotlin class and a Java record with no annotation on a member. The enums carry their .NET names (declared so in Kotlin, `@JsonProperty` on each constant in Java), because .NET stores `InProgress` for a string enum and for a dictionary key. Then: the raw JSON of the two serializers is the same token for token; the JVM reads what .NET wrote into both twins and writes it back the same; .NET reads what the JVM wrote and finds its own fixture's values; and `data::text` of the event and document rows the JVM wrote equals that of the rows .NET wrote. Two probes of values only the JVM can hold: nine fraction digits in a date-time, and nesting deeper than 64 |

The fifteen document tables are the store's own (#34, #36, #37, #39; `docs/marten/DOCUMENTS.md`). Marten 10 creates no
per-document function (marten#4404), and neither does the store, so the "nothing .NET created is unknown" half of the
check holds for every table and function.

**Marten's metadata for an id two tenants hold.** Marten 10.6.0's `MetadataForAsync` in the second tenant's session
answered with the first tenant's row (its tenant id and revision), while `LoadAsync` returned the right document:
JasperFx/marten#6417, fixed in Marten 10.7.0. The harness recorded it and read such rows directly. On 10.7.0 the
work-around is gone: `DocumentInteropTests` asserts that the metadata is each tenant's own row.

**The baseline is Marten 10.7.0** (the owner's decision, 2026-12-23): parity is held against 10.7.0 and later, and
10.6.0 is not a target. The table structure is the hard requirement. A later release that changes a function's
source and no table is a routine update of the store's copy, reported by the node that raises the pin
(`docs/marten/STORE_OPTIONS.md`).

**What raising the pin from 10.6.0 to 10.7.0 took** (#36, measured: the harness failed until each was done).

- Marten changed two of its function sources, `mt_jsonb_patch` and `mt_jsonb_remove` (a removal by a predicate
  honours the remove action, marten GH-6406; `mt_jsonb_remove` no longer answers null when the array is absent).
  The store's copies under `marten/src/main/resources/net/jasperfx/marten/schema/sql` are Marten 10.7.0's now; with
  10.6.0's, schema parity failed in both directions on every shape.
- The kept answers under `marten-10-json/` carry Marten's version. The JSON in them is unchanged from 10.6.0.
- Marten 10.7.0 also changed `mt_quick_append_events`, for the server-clock append modes only (marten#6418). The
  store appends with the application's timestamps, whose function text is unchanged.

## Extension points for later nodes

Each is marked `EXTENSION POINT (issue #24)` in the code.

- **A feature's shape**: add it to `Shapes.All` in `Shapes.cs`, add its name to `InteropShapes` (and to
  `InteropShapes.parity` so the schema checks cover it), and add its fixtures to `Fixtures.cs`.
- **The JVM store's settings for a shape**: `JvmStoreSchema.optionsFor(shape, schema)` maps a shape's name to the
  store's `StoreOptions`. A node that adds a store setting adds its shape there.
- **A test's own store settings**: `JvmStoreSchema.optionsFor` and `storeFor` take a callback on the builder, applied
  after the shape's settings (a clock, an observer, `AutoCreate.NONE`). Every JVM write in the harness goes through
  a store and its sessions: the harness's own append operation of the first nodes (`MartenQuickAppend`) is gone
  (#43), and the tests that used it (`JvmWritesDotnetReadsTests`, `RichAppendCoexistenceTests`,
  `MemberTypeRoundTripTests`) run on `session.events` and `session.store`.
- **A new supported member type** (#31, `docs/marten/JSON.md`): add the member to `MemberTypesRecorded` in
  `MemberTypes.cs` and to both JVM twins (marten's test fixtures, `net.jasperfx.marten.testing.membertypes`:
  `MemberTypes.kt` and `JavaMemberTypes.java`), with the same value in all three. Then run the harness: the test
  `the answers kept for the tests that run without dotnet are what Marten answers today` fails and says so. Copy
  the console's new `serialize-matrix` answers (`interop/build/interop/*-serialize-matrix.out.json`, one per .NET
  shape) over `marten/src/testFixtures/resources/marten-10-json/<shape>.json`, which `:marten:test` reads where there is no
  .NET SDK. `naming.json` there is the `naming` command's answer for the names it lists.
- **A query of the query DSL spike** (#28): add it under the same name to the console's `LinqQueries`
  (`Program.Linq.cs`) and to the JVM's catalogue (`QueryFixtures.queries()` in marten's test fixtures,
  `net.jasperfx.marten.testing.queries`). Then run the harness: `QueryDslInteropTests`' test
  `the kept answers are what Marten answers` fails. Copy the console's new answer for that test
  (`interop/build/interop/*-linq-calls.out.json`, the one whose `schema` is `interop_query_dsl_kept`) over
  `marten/src/testFixtures/resources/marten-10-linq/queries.json`, which `:marten:test` compares the JVM's
  statements with where there is no .NET SDK.
- **The aggregate alias**: Marten stores `task_summary` in `mt_streams.type` for `StartStream<TaskSummary>`. jasperfx's
  `EventRegistry.aliasFor` is the store's to supply; the value is pinned in `DotnetWritesJvmReadsTests`.

## Findings

All sixteen are **measured** by tests in this module, against Marten 10.7.0 on PostgreSQL latest and 15, and regenerated
into `build/spike-results/` on every run. Anything not measured is marked *(inferred)*.

### 1. Can a JVM store in the default append mode run beside a .NET store in Rich append mode?

**Measured: the appends can, the schema cannot, unless one store never migrates it.**
`RichAppendCoexistenceTests`, written to `build/spike-results/interop-rich-append.md`. The JVM appends through a
store with the default event settings that migrates nothing (`AutoCreate.NONE`). Numbers are from one run on
PostgreSQL 18, made with the harness's own append operation before the store had one; the counts in step 3 depend
on timing, and the JVM's are lower through a session.

1. **"Rich never calls the quick-append function" holds, but a Rich store still creates the function**, in the form
   without `timestamps`: `mt_quick_append_events(…, bdatas bytea[], expected_version bigint)`. The JVM's default-mode
   call sends `timestamps timestamptz[]`, and on a schema a Rich store created it fails with SQLSTATE `42883`
   (undefined function).
2. **The two stores disagree about that one object, and each one's migration breaks the other.** Marten's migration
   replaces the function (one overload, never two). After a default-mode store migrates the schema, the Rich store sees
   `mt_quick_append_events: Update`; when the Rich store migrates (`AutoCreate.CreateOrUpdate` or `All`), it puts its
   own form back and the JVM's call fails again. Nothing else in the schema differs between the two modes.
3. **With the function left in the JVM's form and the Rich store not migrating, both stores append to one database:**
   - taking turns on one stream (JVM, Rich, JVM with an expected version, Rich): versions 1 to 4 with no gap, and the
     Rich store reads and aggregates all four;
   - at once on separate streams: 150 Rich appends and 2,141 JVM appends, none failed, no `seq_id` handed out twice;
   - at once on one stream, neither application retrying and the JVM pausing 4 ms between appends: the JVM's 518
     appends all succeeded; 46 of the Rich store's 300 succeeded and 254 failed with Marten's
     `EventStreamUnexpectedMaxEventIdException` (no SQLSTATE in its cause chain). No deadlock (`40P01`) on either
     side, and no attempt was re-run by the JVM executor's retry policy. Afterwards the stream is whole: versions 1
     to 565, `mt_streams.version` equal to the last, every success stored once. Without the pause the JVM won every
     race and all 300 Rich attempts failed the same way: the loser fails cleanly, and under contention the loser is
     the Rich store.

**What that means for a deployment.** A JVM store and a Rich .NET store can share a database only if the function is
in the JVM's form and stays there: the .NET store runs with `AutoCreate.None` (or its migrations are otherwise kept
from that function), and the JVM store or a script owns the schema. Two stores that both migrate will take turns
breaking each other. The other way round, adapting the JVM's call to the function it finds, is *(inferred, not
built)*: the form a Rich store creates takes no timestamps, so the JVM's events would carry the server's `now()`.
The owner's decision since (#43): the JVM store migrates the function to its own form, as Marten does, and does not
adapt its call ([finding 12](#12-what-happens-when-two-stores-with-different-event-settings-share-a-schema)).

*Not measured:* the async daemon and its high-water mark with two writers, conjoined tenancy, archived streams, and
any append shape other than a plain append with or without an expected version. Until the JVM store has schema
objects, "the JVM makes the function its own" was done by a .NET store with the default settings migrating the
shared schema: the same DDL, since it is Marten's.

### 2. Which of Marten 10's default-on event features change the schema?

**Measured: of the five, only `EnableBigIntEvents`, and only the append function.**
`DefaultOnFeatureSchemaTests`, written to `build/spike-results/interop-default-on-features.md`. .NET Marten creates
one schema per shape; weasel's diff of the default schema's model against each other schema says what differs, and
Marten's own migration (the default configuration against that schema) is recorded beside it. The two agree on every
row.

| Setting on the .NET store | Changes the schema | What differs from the default |
|---|---|---|
| `Events.EnableBigIntEvents = false` | **yes** | `mt_quick_append_events` only: `expected_version integer` and it returns `integer[]`, where the default has `bigint` and `bigint[]`. No table changes: `mt_events.seq_id`, `mt_events.version` and `mt_streams.version` are `bigint` either way |
| `Events.EnableAdvancedAsyncTracking = false` | no | nothing |
| `Events.EnableExtendedProgressionTracking = false` | no | nothing |
| `Events.EnableEventSkippingInProjectionsOrSubscriptions = false` | no | nothing |
| `Events.EnableSideEffectsOnInlineProjections = false` | no | nothing |
| `Events.AppendMode = Rich` or `Quick` | **yes** | `mt_quick_append_events` only: no `timestamps` parameter |
| `Events.MetadataConfig.EnableAll()` | **yes** | `mt_quick_append_events` only: four more array parameters. The four columns are in `mt_events` either way |
| `Events.StreamIdentity = AsString` (the control) | **yes** | `mt_events`, `mt_streams`, `mt_quick_append_events`, `mt_archive_stream`, `mt_unarchive_stream` |

**What the documentation can say.** A .NET store that shares a schema with the JVM store:

- **must not turn off `Events.EnableBigIntEvents`**;
- **must keep `Events.AppendMode = QuickWithServerTimestamps`** (the default), or never migrate the schema (finding 1);
- **must have the same `Events.MetadataConfig` as the JVM store**: the append function's parameter list follows it.

Every one of these lands on the same object, `mt_quick_append_events`: it is the one place where two stores with
different settings collide in an otherwise identical event store schema.

The other four default-on features leave the schema the same by both diffs, so the schema does not stop a .NET
store from turning them off. *Not measured:* whether a .NET store with one of them off behaves in a way the JVM
store's daemon or projections would trip over. That belongs to the nodes that build those.

### 3. Does Marten's schema hold `mt_hilo` for every id it assigns from a sequence?

**Measured: no. For a strong-typed numeric id it does not, and a .NET store on `AutoCreate.None` then fails.**
`NumericIdInteropTests`, on the shape `numeric-ids-outside-the-schema` (`InteropStub`, an `int` id with no setter,
and `InteropParcel`, a strong-typed id around a `long`, with no plain numeric id beside them), written to
`build/spike-results/interop-documents.md`.

- `ApplyAllConfiguredChangesToDatabaseAsync` on that shape creates neither `mt_hilo` nor `mt_get_next_hi`. Marten
  includes them when a mapped type's id strategy is numeric (`StorageFeatures.SequenceIsRequired`), and neither
  `NoOpIdGeneration` (an id it cannot write) nor `ValueTypeIdGeneration` (a strong-typed id) says it is.
- A strong-typed numeric id is still assigned from a HiLo sequence. A .NET store with `AutoCreate.None` in that
  schema fails its first `Store` of an `InteropParcel` with
  `42883: function <schema>.mt_get_next_hi(text) does not exist`. With `AutoCreate` on, Marten creates the two objects
  at the first id *(inferred from `MartenDatabase.resetSequences`; the harness runs .NET with `AutoCreate.None`)*.
- The JVM store defines both objects for every numeric id, strong-typed and read-only ones included, so its schema
  for this shape has exactly those two objects more than Marten's (weasel's diff names them and nothing else).
  After the JVM store applied its schema, both stores drew blocks from the one `InteropParcel` row with no id
  twice, and Marten's own migration against a schema the JVM store created for this shape is empty.

**What the documentation can say.** A .NET store whose only numeric ids are strong-typed, sharing a schema with a
JVM store, gets `mt_hilo` and `mt_get_next_hi` from the JVM store's migration. On its own, and migrated from
Marten's schema with `AutoCreate.None`, it has no sequence to draw from. That is a question for Marten, not
something the JVM store works around.

### 4. What does a patch do when the stored document does not fit it?

**Measured: two cases where Marten 10.7.0's patch does something a caller would not expect.**
`PatchingInteropTests`, written to `build/spike-results/interop-documents.md`.

- **`Rename` of a name the stored document does not hold fails the save.** `mt_jsonb_move` reads the value at the
  old name and writes what it read; with no such member it answers SQL null, the statement would set `data` to null,
  and PostgreSQL refuses the row (SQLSTATE 23502, a `MartenCommandException` in .NET). The unit of work rolls back.
  `Duplicate` of an absent source fails the same way through `mt_jsonb_copy`, in .NET and on the JVM. A member
  stored as a JSON null counts as held. The JVM store behaves the same, because it has Marten's functions unchanged.
- **A dictionary key that holds a `.` is silently missed.** `Increment(x => x.Scores["north.east"])` becomes the
  path `Scores.north.east`, which `mt_jsonb_patch` splits at every `.`. With `Scores` holding the entry `north.east`,
  Marten raises no error and the document is unchanged. The JVM store refuses such a path when the action is added
  (`a key that holds a '.' cannot be named in a path`).

**What the documentation can say.** A JVM path cannot name a map key that holds a `.`, and that refusal is
deliberate. Renaming or duplicating a member that some stored documents do not hold needs those documents fixed
first, in Marten and here. Whether Marten's functions should treat an absent source as nothing to do is a question
for Marten.

### 5. What does Marten's bulk insert do outside its plain inserts-only path?

**Measured: four cases where Marten 10.7.0's bulk insert does something a caller would not expect.**
`BulkInsertInteropTests`, written to `build/spike-results/interop-documents.md`.

- **A Guid id left unassigned is assigned only in `InsertsOnly`.** In `IgnoreDuplicates`, `OverwriteExisting` and
  `OverwriteIfVersionMatches` the document keeps the empty id and is stored under
  `00000000-0000-0000-0000-000000000000`: one row for the first such document, and every later one is a duplicate of
  it. The JVM store assigns the id in every mode.
- **A bulk-written row is at revision 1, an overwritten one included.** A document stored at revision 3 and then
  written by `OverwriteExisting` is at revision 1, and `IRevisioned.Version` then loads as 1. The JVM store does the
  same, on the lead's decision to keep Marten's rule.
- **Two classes of one hierarchy in one `BulkInsertDocumentsAsync` fail in the temporary-table modes.** A truck and
  a bus in `IgnoreDuplicates`: SQLSTATE 42P07, and neither is stored. The list is grouped by class, and the second
  class creates the temporary table of the same document table again. `InsertsOnly` stores both. The JVM store
  groups by table.
- **The JSON keeps what the document carried in a member a session fills.** A document with a correlation id in its
  member: the `correlation_id` column is null and the JSON holds the value. The JVM store empties such a member
  first, as its `store` does.

**What the documentation can say.** On a schema both runtimes write, the rows are the same apart from these. A
document meant for a temporary-table mode of Marten's needs its id set by the caller. Whether the first and the third
are defects is a question for Marten.

### 6. What does a query by SQL filter?

**Measured: nothing.** `RawSqlInteropTests`, on a lightweight, an identity-map and a query session.

- **No tenant filter.** `QueryAsync<T>("order by d.id")` in a session opened for the tenant `red` returns the
  documents of the tenant `blue` too, from a conjoined-tenancy table. The session's tenant reaches a query by SQL
  only where the SQL says `d.tenant_id = ?`.
- **No soft-delete filter.** A fragment on a soft-deleted type returns the deleted documents, each with its deleted
  member set from the column.
- **No class filter.** A fragment on a hierarchy's root returns every class, each built as its own. A sub-class
  asked for with a fragment that matches another class's row fails with an `InvalidCastException`; the fragment has
  to say `d.mt_doc_type = ?`.

The JVM store does the same in all three, by the maintainer's decision to follow Marten here; the last case is a
`ClassCastException` whose message names `mt_doc_type`.

**What the documentation can say.** `docs/marten/RAW_SQL.md` opens with the tenancy consequence. The columns
advanced SQL reads a document from differ by the kind of session in Marten (`id, data, …`, and `data, …` on a query
session), which is Marten's documented rule; the harness pins it because the JVM reads either list on every kind.

### 7. What does an index need for both runtimes to leave it alone?

**Measured**, `SchemaParityTests` on the shapes `indexes` and `indexes-string-enums` and `IndexInteropTests`.

- **The same definition, for every kind of member.** The 51 indexes of the two shapes produce no difference in
  either direction: the JVM store's objects against a schema .NET created, and Marten's own migration against a
  schema the JVM created or applied. The kinds are in `docs/marten/INDEXES.md`.
- **A predicate in PostgreSQL's words.** The fixture first declared `(data ->> 'Number')::int > 10`, on both sides.
  Every check then reported that one index as changed, Marten's own check of a schema .NET created included:
  PostgreSQL stores the cast as `::integer`, and Weasel's comparison (and weasel's, which is the same) removes the
  parentheses, the spacing and `::text` and nothing else. With `::integer` on both sides nothing is reported. So a
  predicate that PostgreSQL rewrites is an index dropped and created again at every migration, in either runtime
  (JasperFx/weasel#965).
- **A primary key name over 63 characters.** Marten 10.7.0 ends it in a hash of the whole name
  (`PostgresqlIdentifier.Shorten`), where PostgreSQL would clip it. The shapes hold two such types (65 characters,
  and 73 under conjoined tenancy), and the names agree.
- **Two documents of one save that share a unique value.** Both runtimes refuse the save. Marten's
  `DocumentAlreadyExistsException` names the id of the second document; the JVM's names the type and the index
  and no id (`docs/marten/INDEXES.md`, "Where the JVM differs").
- **Weasel cannot write an expression index again from what it read** (the check "a schema weasel writes from that
  model" leaves the two shapes out). An index read from the catalog is held in the comparison's form, without the
  parentheses PostgreSQL wants around an expression. That form is only compared, except in the rollback half of a
  migration that drops such an index *(inferred from the code; not run; JasperFx/weasel#967, to check)*.

### 8. What does a duplicated field need for both runtimes to keep it the same?

**Measured: the same stored names, and Npgsql's values for dates and times. And Marten 10.7.0's own parts
disagree with each other in the cases listed here.** `SchemaParityTests` on the four `duplicated*` shapes,
`DuplicatedFieldInteropTests` (its lines are in `build/spike-results/interop-duplicated-fields.md`), and a console
on Marten 10.7.0 that printed the table, the index and the fill expression (`DuplicatedField.UpdateSqlFragment()`)
of each declaration below. The JVM's side of each is in `docs/marten/INDEXES.md`, "Where the JVM differs".

- **The column is named from the stored names.** Marten's column name is the table alias of the JSON names joined
  with nothing: `Part.Name` is `part_name` under Pascal-case names and `partname` under camel-case ones. The JVM
  follows the same rule, so the two agree whenever the stored names do, which the `data` column needs anyway.
- **Every write path leaves the same values**, in every duplicated column of the fixture (25, and 24 under
  `duplicated-other-settings`), under each of the four shapes and in a schema either runtime created: 42 pairs of
  documents, one written by Marten 10.7.0 and one by the JVM, through `Store`, `Insert`, `Update` and a bulk insert
  in three modes. The documents are a full one, one with nothing set, and five at the dates and times of the next
  point. One column is apart: `tags`, in the rows a bulk insert copies (below).
- **Dates and times are what Npgsql sends, not what the document says.** Measured on every path above, and for 28
  more times through `Store`:
  - `DateOnly.MinValue`, `DateTime.MinValue` and `DateTimeOffset.MinValue` are stored as `-infinity`, and the three
    `MaxValue`s as `infinity`. `DateOnly.MinValue` is what a member nobody set holds, so a document with nothing
    set has `-infinity` in its `date` column.
  - A time's ticks are cut to microseconds by a division toward zero from 2000-01-01: `05:06:07.1234567` on
    2026-03-04 is stored as `.123456`, `23:59:59.1234567` on 1999-12-31 as `.123457`, and `09:10:11.1234561` on
    1985-07-08 as `.123457`. A `TimeOnly` of `23:59:59.9999999` is `23:59:59.999999`; a `TimeSpan` of
    `-01:00:00.0000015` is `-01:00:00.000001`.
  The JVM sends the same values on each path (pgJDBC alone would send 0001-01-01 and round to the nearest
  microsecond), so the pairs above are equal.
- **A null array.** A document with no array (`Tags` null) has a null column after a write from either runtime
  and `{}` after the fill of a new column from either: Marten's expression builds an array from the elements, and
  a null member has none (measured for the JVM's fill, which is Marten's expression; Marten's own migration was not
  run on such a table).

**Four declarations Marten 10.7.0 accepts and builds broken** (JasperFx/marten#6443). Each was printed by Marten 10.7.0 for a document
`Probe` in schema `probe`.

| Configuration | What Marten 10.7.0 builds |
|---|---|
| `Schema.For<Probe>().Duplicate(x => x.Id)` | a second column in the table's definition, `id uuid NULL`, beside the primary key's `id`, with `mt_doc_probe_idx_id` on it; `create table` then fails on the repeated column *(inferred from the DDL; not applied)* |
| `.Index(x => x.Name)` and then `.Duplicate(x => x.Name)` | two indexes named `mt_doc_probe_idx_name`: `… USING btree ((name))` (the computed index, now over the column) and `… USING btree (name)`. In the other order Marten refuses the second declaration with `InvalidOperationException` ("already has an index named …", marten#6019); in this order nothing does |
| `.Duplicate(x => x.Payload)` on a `byte[]` | `payload smallint[] NULL`, filled with `CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'Payload' as jsonb))) as smallint[])`. System.Text.Json stores a `byte[]` as one Base64 string, so the fill casts a string that is not JSON |
| `.Duplicate(x => x.Part.Name)` and `.GinIndexJsonDataMember(x => x.Part.Name)` | `CREATE INDEX mt_doc_probe_idx_part_partname_gin ON probe.mt_doc_probe USING gin ((data -> 'Part' -> 'PartName') jsonb_path_ops)`: the last step is the duplicated field's member name (`PartName`), not the JSON name (`Name`), so the path is in no document. Without the duplicate the same declaration gives `data -> 'Part' -> 'Name'` |

**Declarations where Marten 10.7.0's fill disagrees with its write** (JasperFx/marten#6444). The fill is what a migration runs when
it adds the column to a table with rows (`DuplicatedFieldColumn.AddColumnSql`) and what follows a patch
(marten#5295).

| Configuration | The column | Marten 10.7.0's fill | What Marten's `Store` writes |
|---|---|---|---|
| the serializer's enums as integers (the default), `Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsString`, `.Duplicate(x => x.Color)` | `color varchar` | `"color" = CAST(data ->> 'Color' as varchar)`, the integer as text: `'1'` | `'Green'` (measured, on `duplicated-other-settings`: a `Store` of Blue leaves `Blue`, and a patch that sets the member to Blue, which runs the fill, leaves `2`) |
| `UseSystemTextJsonForSerialization(EnumStorage.AsString)`, `Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsInteger`, `.Duplicate(x => x.Color)` | `color integer` | `"color" = data ->> 'Color'`: text assigned to an `integer` column, which PostgreSQL refuses (42804) | `1` (measured, on `duplicated-integers-under-string-enums`: a `Store` of Blue leaves `2`, and a patch that sets the member fails with `MartenCommandException`, 42804) |
| `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false`, `.Duplicate(x => x.Moment)` on a `DateTime` | `moment timestamp with time zone` | `"moment" = probe.mt_immutable_timestamp(data ->> 'Moment')`: a `timestamp without time zone` that drops the stored offset, then read in the session's time zone on assignment | the instant (measured in a session at UTC-6: after a `Store` of 05:06:07.1234567 UTC the column holds `2026-03-03 23:06:07.123456-06`, and the expression gives `2026-03-04 05:06:07.123457` with no zone, which that session reads as six hours later) |
| `.Duplicate(x => x.Numbers)` on a `List<int>`, no `pgType` | `numbers jsonb` | `"numbers" = CAST(data ->> 'Numbers' as jsonb)`, the member's JSON | nothing: the `Store` fails with `MartenCommandException`, `42804: column "numbers" is of type jsonb but expression is of type integer[]` (measured, under each shape). The binder sends an array |

**Dates and times where Marten 10.7.0's fill disagrees with its write.** Each line is a document Marten 10.7.0
stored, then the column, then what Marten's own fill expression for that column reads out of the stored document
(`duplicated`; the other shapes gave the same, in a session at UTC-6).

| The document | The column after `Store` | Marten's fill expression gives |
|---|---|---|
| `Day` = `DateOnly.MinValue` | `-infinity` | `mt_immutable_date(data ->> 'Day')`: `0001-01-01` |
| `CreatedOn` = `DateTime.MinValue` | `-infinity` | `mt_immutable_timestamp(data ->> 'CreatedOn')`: `0001-01-01 00:00:00` |
| `SeenAt` = `DateTimeOffset.MinValue` | `-infinity` | `mt_immutable_timestamptz(data ->> 'SeenAt')`: `0001-12-31 18:09:24-05:50:36 BC` |
| `Day` = `DateOnly.MaxValue` | `infinity` | `9999-12-31` |
| `CreatedOn` = `DateTime.MaxValue` | `infinity` | `10000-01-01 00:00:00`: the seventh digit rounds up |
| `SeenAt` = `DateTimeOffset.MaxValue` | `infinity` | `9999-12-31 18:00:00-06`, the first instant of the year 10000 |
| `OpensAt` = `TimeOnly.MaxValue` | `23:59:59.999999` | `mt_immutable_time(data ->> 'OpensAt')`: `24:00:00` |
| `CreatedOn` = 2026-03-04 05:06:07.1234567 | `2026-03-04 05:06:07.123456` | `2026-03-04 05:06:07.123457` |
| `OpensAt` = 05:06:07.1234567 | `05:06:07.123456` | `05:06:07.123457` |
| `OpensAt` = 00:00:00.0000009 | `00:00:00` | `00:00:00.000001` |
| `Elapsed` = -01:00:00.0000015 | `-01:00:00.000001` | `CAST(data ->> 'Elapsed' as interval)`: `-01:00:00.000002` |
| `Elapsed` = 00:00:00.0000019 | `00:00:00.000001` | `00:00:00.000002` |
| `CreatedOn` = 1985-07-08 09:10:11.1234561 | `1985-07-08 09:10:11.123457`: before 2000 the cut goes up | `1985-07-08 09:10:11.123456` |

So a column Marten filled and a column Marten wrote differ for a member nobody set, and by a microsecond for
about half of the times a clock gives (a seventh digit of five or more after 2000, under five before). The JVM's
fill gives the written value in each case: Marten's function over the text cut to six digits, inside a `CASE`
for the two infinities and for a time before 2000 that had a seventh digit.

**Writes Marten 10.7.0 refuses.** Each is a declaration Marten accepts and builds a schema for. The JVM's side is
in `docs/marten/INDEXES.md`. Upstream, the three date and time rows are JasperFx/marten#6446 and the `string[]` row
is JasperFx/marten#6447; the `List<int>` row is part of JasperFx/marten#6444.

| Configuration | The write | Marten 10.7.0 |
|---|---|---|
| `.Duplicate(x => x.Numbers)` on a `List<int>`, no `pgType` (the `jsonb` column above) | `Store` | `MartenCommandException`: `42804: column "numbers" is of type jsonb but expression is of type integer[]` |
| `.Duplicate(x => x.HappenedAt)` on a `DateTime`, the default setting (`timestamp without time zone`) | `Store` of a value of Kind Utc, which is what System.Text.Json reads from a stored `…Z` | `Marten.Exceptions.InvalidUtcDateTimeUsageException`: "Could not bind parameter '' of CLR type 'System.DateTime' to PostgreSQL type 'timestamp without time zone'. See the inner exception for details." |
| `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false`, `.Duplicate(x => x.CreatedOn)` on a `DateTime` (`timestamp with time zone`; the console's shape `duplicated-local-time-with-zone`) | `Store` of a value of Kind Unspecified, which is what System.Text.Json reads from a stored time with no zone | `System.InvalidCastException`: "Cannot write DateTime with Kind=Unspecified, only UTC is supported. Note that it's not possible to mix DateTimes with different Kinds in an array, range, or multirange. (Parameter 'value')" |
| `.Duplicate(x => x.SeenAt)` on a `DateTimeOffset` | `Store` of a value at +02:00 | `System.InvalidCastException`: "Cannot write DateTimeOffset with Offset=02:00:00, only offset 0 (UTC) is supported. (Parameter 'value')" |
| `.Duplicate(x => x.Tags)` on a `string[]` (`varchar[]`) | `BulkInsertAsync` in `InsertsOnly`, `IgnoreDuplicates` and `OverwriteExisting`, under each shape; `Store` writes the same document | `Npgsql.PostgresException`: `42804: binary data has array element type 25 (text) instead of expected 1043 (character varying)` |

The first three time rows leave a .NET application one kind of value per column: a `DateTime` of Kind Unspecified
or Local for a column with no zone, of Kind Utc for a column with one, and a `DateTimeOffset` at offset zero.
The JVM writes a UTC time into a column with no zone as its UTC wall clock and an offset time as its instant
(each is what Marten's fill gives for the stored document), and refuses a time with no zone in a column with one
when the store is built.

**What the documentation can say.** A .NET store and a JVM store keep a duplicated field the same when they store
the same names; the JVM sends a date and a time as Npgsql does, so no setting is needed for that. The four broken
declarations above are not ones to share: the JVM refuses them when the store is built. Where Marten's fill
disagrees with Marten's write, the JVM's fill gives the written value, so a column the JVM filled and one Marten
filled differ until the documents are written again.

### 9. What does a foreign key need for both runtimes to build the same constraint and refuse the same writes?

Measured by `SchemaParityTests` on the shape `foreign-keys` and by `ForeignKeyInteropTests` (#42), against Marten
10.7.0, on PostgreSQL latest and 15.

**The same stored names and the same aliases.** A key's column is the member's duplicated field, so it is named
from the stored names (finding 8), and the constraint is named after the table and that column:
`<table>_<column>_fkey`. The referenced table is the referenced type's alias. With both the same, the fourteen keys
of the shape (a plain key; cascade actions, a name of its own and a hash index; a string id; a nested member; a
table no store owns, in another schema; a key on the id; a key to the type itself; a key by attribute; conjoined
types; a hierarchy referenced by its root, whose root holds a key) are the same constraints in a schema either
runtime created, with the same columns and the same indexes: each runtime's migration against the other's schema is
empty.

**A key's tenancy is decided where it is declared.** Marten builds the key inside `ForeignKey<T>()`, with the
referencing mapping's tenancy at that moment. Between two conjoined types the key is
`(tenant_id, <column>) → (tenant_id, id)`, named `<table>_tenant_id_<column>_fkey`. Declared **before**
`MultiTenanted()` in the same `Schema.For<T>()` chain, the key keeps the name with no tenant in it, and Weasel
widens it to the referenced table's whole primary key when the tables are put together:
`(<column>, tenant_id) → (id, tenant_id)`. The JVM does both the same (`InteropFkLateTenantChild` in the shape), so
the order of the two calls must be the same on both sides, or the two stores rename the constraint at every
migration. A generated name over 63 characters ends in the same hash on both sides.

**The same writes are refused, by an exception neither runtime names.** A reference to a document that is not
there (stored, inserted, or moved there by an update), a delete of a referenced document, a reference to another
tenant's document between conjoined types and a reference to a missing row of an outside table fail the save in
both: Marten with `Marten.Exceptions.MartenCommandException`, the JVM with weasel's `CommandException`, each over
PostgreSQL's 23503 naming the same constraint. A cascading delete made by either removes the other's documents.

**Both order a save by the keys.** A save that stores a document before the one it references, deletes a
referenced document before the ones that reference it, or stores a sub-class before the document its root's key
names is saved by both runtimes, in a schema either created. The JVM orders by table where Marten orders by class
(`docs/marten/INDEXES.md`, "Where the JVM differs"); no save in the checks tells the two apart.

**A fifth declaration Marten 10.7.0 accepts and builds broken: a key to a sub-class of a hierarchy.**
`Schema.For<InteropFkAnimal>().AddSubClass<InteropFkDog>()` and
`Schema.For<InteropFkTag>().ForeignKey<InteropFkDog>(x => x.DogId)` (the console's shape
`foreign-key-to-sub-class`), measured:

| | Marten 10.7.0 |
|---|---|
| The constraint | `mt_doc_interopfktag_dog_id_fkey`: `FOREIGN KEY (dog_id) REFERENCES mt_doc_interopfkdog(id)` |
| The referenced table | `mt_doc_interopfkdog` is created, a table of the sub-class's own. No document is stored in it: a dog is stored in `mt_doc_interopfkanimal` |
| `Store` of a dog | accepted |
| `Store` of a tag that references that dog | `Marten.Exceptions.MartenCommandException`, 23503 on `mt_doc_interopfktag_dog_id_fkey` |
| `Store` of a tag with no reference | accepted |

So every write with the key set is refused. The JVM refuses the declaration when the store is built
(`InvalidDocumentException` naming the member, the sub-class and the root to reference in its place), whichever of
the two types is registered first; a key to the root is Marten's, and a sub-class's document is referenced through
it.

**The same key declared twice is one constraint, which Marten 10.7.0 can create once and never look at again.**
`Schema.For<T>().ForeignKey<Author>(x => x.AuthorId).ForeignKey<Author>(x => x.AuthorId)`, and `[ForeignKey]` on a
member with `ForeignKey<Author>(…)` of the same member through the registry (the console's shapes
`foreign-key-declared-twice` and `foreign-key-attribute-and-registry`), measured:

| | Marten 10.7.0 |
|---|---|
| Applied to an empty database | applied. The script has the `ADD CONSTRAINT` twice, each behind Weasel's `duplicate_object` guard (weasel#681), and PostgreSQL holds one constraint, `<table>_author_id_fkey: FOREIGN KEY (author_id) REFERENCES mt_doc_interopfkauthor(id)` |
| Writes (the harness's console runs with `AutoCreate.None`) | a document that references an author is stored; one that references none fails with `MartenCommandException`, 23503 on the key |
| Marten's own check right after (`CreateMigrationAsync`), and `AssertDatabaseMatchesConfiguration` | `System.ArgumentException`: "An item with the same key has already been added. Key: `<table>_author_id_fkey`", from Weasel's `ItemDelta`, which keys the expected constraints by name |
| Applied to tables that exist without the key (`foreign-key-not-yet-declared` first) | the same `ArgumentException` at apply, and the key is never added |
| Marten's check of a schema the JVM created | the same `ArgumentException`: the two declarations are in the .NET configuration |

The JVM keeps one declaration (the lead's call on the node, 2026-12-25): it builds the same constraint, its check of
the schema Marten created finds no difference, and its migration adds the key to tables that exist. "The same" is
the whole definition: the columns, the referenced table and columns, the actions and the name. With a second
declaration that differs (`foreign-key-declared-twice-differently`, the second with a cascading delete), Marten
creates the first one's constraint on an empty database (a delete of a referenced document is refused over 23503,
so there is no cascade) and then throws the same `ArgumentException` at its own check; the JVM refuses that
configuration when the store is built, naming both declarations.

**Two more declarations, measured before the JVM's refusal was kept.**

| The console's shape | Marten 10.7.0 | The JVM |
|---|---|---|
| `foreign-key-outside-on-id`: a key to a table no store owns, on the id member | stopped at apply: `Marten.Exceptions.MartenSchemaException` over 42701, `column "id" specified more than once`; the table's definition has `id` twice, and no table is created | `InvalidDocumentException` when the store is built |
| `foreign-key-single-to-conjoined`: a single-tenanted type with a key to a conjoined one | stopped when the script is written: `Weasel.Postgresql.Tables.InvalidForeignKeyException`, "Cannot make a foreign key relationship from …(parent_id) to …(id, tenant_id)"; no table | weasel's `InvalidForeignKeyException` with the same message, at the migration |

**What the documentation can say.** A .NET store and a JVM store keep a foreign key the same when they store the
same names, give the referenced type the same alias and declare the key and the tenancy in the same order. A key to
a sub-class is not a declaration to share: reference the root. A key is declared once: a .NET store that declares
one twice cannot check or migrate its schema, whichever runtime created it.

### 10. What does a search index need for both runtimes to leave it alone?

Measured by `SchemaParityTests` on the shapes `search-indexes` and `search-indexes-unaccent` and by
`SearchIndexInteropTests` (#42), against Marten 10.7.0, on PostgreSQL latest and 15.

**The same stored names, the same order of declarations and the same unaccent setting.** A full-text index is named
after the table and the text search configuration, and its definition is written from the stored names; an ngram
index's name is derived from the stored names too. A member duplicated before a search index is declared is indexed
through its column, and one duplicated after through the document, in both runtimes. With those the same, the 23
indexes of each shape (full-text over the whole document and over members, weighted, ngram, by annotation, on a
conjoined type) are the same in a schema either runtime created, and each runtime's migration against the other's
schema is empty. Under `UseNGramSearchWithUnaccent` every ngram index takes `TRUE` as its second argument and both
stores have the `unaccent` extension.

**Marten's search operators find both runtimes' documents through either runtime's indexes.** `Search`,
`PlainTextSearch` and `NgramSearch` on the .NET side find the documents the JVM wrote and the ones .NET wrote, in a
schema either created; `creme` finds `Crème` only under the unaccent setting.

**A weighted full-text index over a duplicated `varchar` member is read as changed at every migration, by both
runtimes** (the console's shape `search-weighted-on-varchar-column`). Marten writes
`setweight(to_tsvector('english', coalesce(name, '')), 'A') || …`; PostgreSQL holds
`setweight(to_tsvector('english'::regconfig, (COALESCE(name, ''::character varying))::text), 'A'::"char") || …`.
In a schema .NET created and in one the JVM created alike, Marten's check says `Update` for the index and the JVM's
says the same, so every migration drops the index and creates it again. Over a `text` column
(`Duplicate(x => x.Label, pgType: "text")`) the definition is read back as written, and the parity shapes declare
it so.

**Two search indexes given one name cannot be applied by Marten** (`search-two-indexes-of-one-name`: a full-text
index and an ngram index named `interop_search_same` in their callbacks): the migration stops with
`Marten.Exceptions.MartenSchemaException` over 42P07 and nothing is created. The JVM refuses the configuration when
the store is built (`InvalidDocumentException` naming the index).

**What the documentation can say.** A .NET store and a JVM store keep a search index the same when they store the
same names, declare a type's duplicated fields and search indexes in the same order and set the unaccent setting
alike. A weighted index over a duplicated member wants that member in a `text` column.

### 11. What does Marten write for a stream, and what do two runtimes need to share one?

Measured by `EventSliceMartenRowsTests` (Marten alone, on the console's four event slice shapes) and by
`EventSliceInteropTests` (#8), against Marten 10.7.0, on PostgreSQL latest and 15. The first is regenerated into
`build/spike-results/event-slice-marten-rows.md`, the second into `build/spike-results/event-slice-interop.md`.

**What Marten writes.**

- **`mt_streams.type`** is the aggregate's alias (`InteropTripLog` is `interop_trip_log`) for a typed start, and
  for a stream that `FetchForWritingAsync<T>` starts; it is null for an untyped start and for a plain `Append` that
  starts the stream.
- **The events of one save carry one timestamp,** the store's `TimeProvider` at the save, cut to microseconds. The
  stream's `timestamp` and `created` are the server's `now()`.
- **`mt_dotnet_type`** is `"<FullName>, <Assembly>"` (`MartenInterop.TripStarted, MartenInterop`). The JVM writes
  its own class name there. Each runtime reads the other's events by the alias in `type`.
- **A save with events that failed leaves a tombstone stream,** written apart from the caller's transaction: a
  stream row at version 0 with no type, under an id of the process's own (a random Guid per process; the key
  `mt_tombstone` for string keys). Marten 10.7.0 queues the write off the failing save's path (marten#5688), and
  a process that ends right after the failed save can end without it: `DocumentStore.DisposeAsync` disposes the
  data source before the event graph waits for the queued write, which then fails with
  `ObjectDisposedException` (`Npgsql.UnpooledDataSource`) and is not made again. Measured, each save in a
  console process of its own that ends its store with `await using`: 3 of 40 refused starts left no row on
  PostgreSQL 15 and 3 of 40 on PostgreSQL latest; of 40 saves that failed behind an append, none on PostgreSQL
  15 and 3 on PostgreSQL latest lost both tombstone events and left their sequences unused. The console
  therefore waits for Marten's pending writes before it disposes its store (`WaitForPendingTombstonesAsync`,
  internal, called by reflection; a request with `"tombstones": "unawaited"` leaves the wait out and logs what
  is thrown): 20 of 20 written in each of the four cases. What is under the row depends on where the save
  failed:
  - **Before the function drew a sequence** (seen after a start of a stream that is stored): no event, a
    tombstone stream row with nothing under it (reported upstream as JasperFx/marten#6451). The JVM's
    failed save leaves nothing (the lead's answer on the slice's node), and the JVM reads a row Marten left as a
    stream with no events, and builds nothing from it.
  - **After the function drew sequences** (seen with an append followed, in the same save, by an insert of a
    document whose id is stored: the console's step `append-then-fail`): Marten had copied the sequences the
    function answered onto the events, and wrote, under the tombstone stream, one event of type `tombstone` for
    each (`mt_dotnet_type` `JasperFx.Events.Tombstone, JasperFx.Events`, data `{}`), with the failed event's
    `seq_id`, and that number again as its `version` (4 and 5, where the failed events would have been versions 3
    and 4 of their stream). The stream itself stays at version 2, the tombstone stream's row at version 0, the
    next append takes `seq_id` 6 and version 3, and `seq_id` has no gap.
  - **The JVM writes the same tombstones for every sequence it knows** (#43, `EventTombstoneInteropTests`). The
    rows of both runtimes are compared as JSON of every column but the ones that differ row by row, under Guid
    ids, string keys, the full naming style and every metadata column for both identities: one value from both.
    Under the full naming style the alias is `JasperFx.Events.Tombstone`, the .NET type's full name, from both
    (measured). The tombstone stream's row is the same too. A .NET process that has had no failed save, so has no
    mapping for the alias, reads the JVM's tombstone stream as `JasperFx.Events.Tombstone` events (it resolves the
    row by its `mt_dotnet_type`, which is why the JVM writes Marten's literal there and not a Java class name),
    and a JVM store that wrote none reads Marten's; each appends to the stream the other's failed save was for,
    at the next version, and `seq_id` runs from 1 with no gap. The JVM's store waits for its tombstone writes
    when it is closed, which Marten's disposal does not (JasperFx/marten#6453).
  - **A save the server refuses in a statement behind its append** (the console's step `append-then-refused-sql`: an
    append of two events and queued SQL that divides by zero, `Marten.Exceptions.MartenCommandException` over 22012):
    Npgsql hands Marten the append's answer before the error, so Marten writes two tombstones and leaves no gap. pgJDBC
    drops the answers of a round trip that failed, and the JVM left the gap until #54; weasel's own result handler now
    keeps them, and the JVM writes the same two tombstones. On a connection that does not unwrap to pgJDBC's the
    numbers are still unknown and stay unfilled (`seq_id` 11 and 12 of the test's schema), the JVM's observer is told
    the count and the SQLSTATE, and Marten reads the stream untouched, at version 2, its next append version 3 at
    `seq_id` 13, one past the gap.
- **A stale expected version** is `JasperFx.ConcurrencyException` at the fetch ("Expected the existing version to
  be 2, but was 8") and `JasperFx.Events.EventStreamUnexpectedMaxEventIdException` at the save, when the other
  write came behind the handle; both are raised against a JVM append as against a .NET one. **A start of a stream
  that exists** is `JasperFx.Events.ExistingStreamIdCollisionException`.
- **An event the JVM's command pipeline appends has a NULL `mt_dotnet_type`** (a decider gives an alias and a
  body and no class; the column is nullable in Marten's table), where `session.events` writes the Java class name
  for the same event; every other column of the two rows is the same. Marten 10.7.0 reads the stream (each event
  under its .NET class, found by the alias), aggregates it live and appends behind it
  (`EventSliceInteropTests.an_event_the_command_pipeline_appends_has_no_type_name_and_is_read_and_aggregated_by_dotnet`).
  **With the alias not registered on the .NET side the read fails with `System.InvalidCastException`, "Column
  'mt_dotnet_type' is null."**, not with `UnknownEventTypeException` (measured in #43 with a throwaway console on
  Marten 10.7.0 and JasperFx.Events 3.38.1: `FetchStreamAsync`, `AggregateStreamAsync<T>` and `FetchForWriting<T>`
  alike; filed upstream as JasperFx/marten#6457). `EventDocumentStorage.ResolveAsync` reads the column as a
  non-null string once the alias has no mapping.
  With the column holding a Java class name or a .NET name that does not load, the same read is
  `UnknownEventTypeException` naming the column's value; with an empty string, naming the alias. With the alias
  mapped to a type, all four read, aggregate and fetch for writing.
- **An event whose alias the reader has not registered** is resolved by neither runtime from the other's
  `mt_dotnet_type`. Marten's read of a stream with a JVM event of an alias it has no type for fails with
  `JasperFx.Events.UnknownEventTypeException`, "Unknown event type name alias '<the Java class name>'" (it tries
  the column as a .NET type name and names it); the JVM's read of a stream with such an event of Marten's fails
  with `net.jasperfx.events.UnknownEventTypeException`, naming the alias. With the alias registered on the
  reader's side, each reads the other's events whatever the column holds.
- **An inline snapshot:** its table has `mt_version bigint NOT NULL DEFAULT
  0` (`integer` for an `IRevisioned` type) holding the stream's version; the JSON of a snapshot written by a plain
  `Append` holds `"version": 0`, since the projection runs before the function has given the events their
  versions; a snapshot none of whose events are in a save is not written; an untyped start and a plain append
  write the snapshot all the same. **The JVM writes the same rows** (`EventSnapshotInteropTests`, regenerated into
  `build/spike-results/event-snapshot-interop.md`): after a start, a plain append and an append none of whose
  events a snapshot takes, `data` (the `"version": 0` included), `mt_version` and every other column are the same
  from either runtime but the times and `mt_dotnet_type`; a snapshot either wrote is loaded by the other as a
  document, and the next append of either goes on from it. `mt_dotnet_type` holds the Java class name or
  `MartenInterop.InteropTrip`, and neither runtime resolves it for a document outside a hierarchy: each reads the
  row as the type that was asked for.
- **What a before-save listener sets on the session is not on that save's events.** Measured with the console's
  `listener-metadata` on the shape `metadata`: a stream started in a session whose correlation id, causation id,
  user name and header were set before the append has all four on its event (`trace-1`, `span-9`, `pat`,
  `{"region": "eu"}`); a stream started in a session whose `DocumentSessionListenerBase` sets the causation id,
  the user name and the header in `BeforeSaveChangesAsync` (called once) has the correlation id that was set
  before the append and nulls for the other three. Marten copies the session's values onto the events in
  `ProcessEventsAsync`, ahead of the listeners. The same on PostgreSQL latest and 15. The JVM store does the
  same, and so does its command pipeline.
- **An event a before-save listener appends is written unprepared or lost.** The same command, a session with
  `CorrelationId` `trace-2` and `LastModifiedBy` `cy` that starts a stream with one event, and a listener that, in
  `BeforeSaveChangesAsync`, appends an event to that stream, starts another stream and stores a document. After
  `SaveChangesAsync`: the first stream is at version 2 with both events, the session's own with `trace-2`, `cy` and
  the time of the save, the listener's with `timestamp` = `-infinity` and no correlation id, causation id, user
  name or header; the other stream has no `mt_streams` row and no event, and a second `SaveChangesAsync` on the
  same session succeeds and writes nothing; the document is stored. The same on PostgreSQL latest and 15, pinned
  in `EventSliceMartenRowsTests`. The JVM refuses an append made from a before-save listener
  (`IllegalStateException`; the lead's call on the node), and stores the document.
- **A snapshot type stored before any event, in a schema Marten creates as it goes, is refused.** Measured with the
  console's `snapshot-before-events` (the shape `event-slice`, the schema dropped, a store with `AutoCreate.All`):
  `LoadAsync<InteropTrip>(id)` answers null and creates `mt_doc_interoptrip` alone; `Store` and `SaveChangesAsync`
  of an `InteropTrip` then fail with `Marten.Exceptions.MartenCommandException` over SQLSTATE 42P01, because the
  snapshot's insert reads `mt_streams` (`UseVersionFromMatchingStream`) and nothing made the event tables; no
  event table exists afterwards. The same on PostgreSQL latest and 15. The JVM store creates the event tables
  ahead of a snapshot type's own storage (the lead's call on the node), and the row is at revision 1.

**What two runtimes need.** The same alias for each event type, the same member names in the events' data (a .NET
store on `Casing.CamelCase` beside a JVM store on its default names), each runtime registering the event types it
reads, and aggregate classes of the same short name where the stream's `type` is read. With those, a stream is one
stream to both: the rows are the same column by column, and both appending at once, or in turn, give one version
sequence. A
plain append takes the stream's row `for no key update` inside `mt_quick_append_events`, so the second waits for
the first and is not refused.

**Metadata, names and indexes (#43, measured).**

- **The two stores need the same metadata settings.** Each combination is another parameter list of
  `mt_quick_append_events`, and each store's migration replaces a function in another form with its own, so the
  other store's appends fail until it migrates back ([finding 12](#12-what-happens-when-two-stores-with-different-event-settings-share-a-schema),
  `SharedDatabaseCheckTests`). With the same settings both write the same four columns for the same calls.
- **Marten keeps an event's own timestamp** in `QuickWithServerTimestamps` (`IEvent.Timestamp` set before the
  save), as the JVM does, and an event's own id; a session with the headers on and no header set writes NULL, not
  an empty object, on both sides.
- **`EventNamingStyle.FullTypeName` writes `MartenInterop.CargoEvents.Loaded` for a nested type** (a dot, not the
  `+` of `Type.FullName`), and the JVM's full style writes the Java canonical name: under that style the JVM maps
  each shared type to the .NET name. Under the classic and the smarter style the two give the same names.
- **Marten names a type by the style in force when the type is added**: `AddEventType<CargoEvents.Unloaded>()`
  ahead of `EventNamingStyle = SmarterTypeName` stores `unloaded`, and `cargo_events.loaded` for the type added
  after. The JVM's builder does the same.
- **A second event of one id under the unique index** is `Marten.Exceptions.MartenCommandException` on Marten and
  weasel's `CommandException` on the JVM, both over 23505 on `idx_mt_events_event_id`.
- **An index made outside the stores is dropped by either runtime's migration** unless both name it in
  `IgnoreIndex` / `ignoreIndex`.

**What the documentation can say.** A .NET service and a JVM service can append to the same streams. Each must
register the event types it reads, under the same aliases, and store the same member names; both keep the same
metadata settings, and an index either side adds by hand is ignored by name on both.

### 12. What happens when two stores with different event settings share a schema?

**Measured: each store's migration replaces the other's `mt_quick_append_events`, the other's appends then fail over
`42883`, and nothing else is touched.** Marten 10.7.0 on PostgreSQL latest and 15, through the console's
`create-schema`, `apply-schema`, `assert-schema`, `event-calls` and `two-store-apply`; the JVM's side is
`SharedDatabaseCheckTests` and marten's `EventMetadataTests` and `StoreStartupCheckTests`, written to
`build/spike-results/interop-shared-database-check.md`. The JVM store migrated nothing here before #43: it refused a
function in another form. The owner's decision replaced that ("the jvm should migrate the metadata changes. In all
cases, all database schema objects should be created or migrated by the jvm version of weasel").

**What Marten's migration does for a changed event setting.**

| From, to | Marten's delta | The DDL | Rows and columns |
|---|---|---|---|
| no metadata, to headers on (`Bug_2103`'s change) | `mt_quick_append_events: Update`, nothing else | `DROP FUNCTION IF EXISTS <schema>.mt_quick_append_events(<the catalog's identity arguments>) cascade;` then `CREATE OR REPLACE FUNCTION …` in the new form | unchanged: the four metadata columns are on `mt_events` whatever the settings |
| all four on, to none | the same | the same, to the form without the four arrays | unchanged; the values the columns held stay |
| none, to all four, to none | the same each time | one function of the name after each | unchanged |
| `Quick` to the default mode | the same | the function gains `timestamps timestamp with time zone[]` | unchanged |
| Guid stream ids to string keys | `mt_streams`, `mt_events`, `mt_archive_stream`, `mt_unarchive_stream`, `mt_quick_append_events`: all `Update` | **the apply fails**: `Marten.Exceptions.MartenSchemaException: DDL Execution for 'All Configured Changes' Failed!` over `42804: foreign key constraint "fkey_mt_events_stream_id" cannot be implemented` | the schema is left as it was |

The JVM's weasel writes the same statements for the function (`FunctionDelta`: each drop the catalog reports, with
`cascade`, then the create), and its migration of each of those schemas is compared with Marten's by both runtimes'
own diffs, and so are the function as the catalog holds it (`pg_get_function_identity_arguments`,
`pg_get_function_result`, `pg_get_functiondef`) and every column of the rows that were there, for five moves between
metadata settings over a stream of two events, on both stream identities. The stream identity change fails on the
JVM over the same SQLSTATE, with nothing half applied; the JVM's failure is the driver's `SQLException`, since it
has no twin of `MartenSchemaException`.

**What the store whose form was replaced is left with.**

- Its assert, for a store with an event type registered: `Weasel.Core.Migrations.DatabaseValidationException`, "Configuration to Schema Validation for Database
  'Main' Failed! These changes detected:" and the drop and create of the function. The JVM's is weasel's
  `DatabaseValidationException` with the same text for its database, and after it the form found, the form
  expected, and the .NET settings that give the JVM's form.
- Its next append, when it does not migrate first (a store checks its storage once per process):
  `Marten.Exceptions.MartenCommandException` over `42883`, "function <schema>.mt_quick_append_events(uuid, character
  varying, …) does not exist". On the JVM: weasel's `CommandException` with the driver's `SQLException` (`42883`) as
  its cause. Nothing is written by the failed save. A Marten store that appends this way and fails leaves its empty
  tombstone stream row, as after any failed save.
- An apply by that store puts its own form back, and breaks the other in turn.

**Marten's own two-store test, step by step.**
`always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created` (Marten 10.7.0)
builds a store with all four metadata settings on, ensures its event storage and applies; builds a second store on
the same schema with the metadata settings left at their default, which is off; ensures, applies and asserts the
second; and ends with the first store's assert ("and the original store still matches"). The test is green in
Marten's CI. The console's `two-store-apply` runs those steps in one process with the test's own options (the first
store as the test harness builds it, the second a plain `StoreOptions` with the schema name, neither with an event
type registered) and prints the function's parameters as the catalog holds them after each step
(`SharedDatabaseCheckTests`):

| Step | With the test's options | With one event type registered in both stores |
|---|---|---|
| the first store ensures its event storage and applies | pass; the function has `causation_ids`, `correlation_ids`, `headers`, `user_names` | the same |
| the second store ensures its event storage | passes; **the function is now the second store's**, without the four | the same |
| the second store applies and asserts | pass | pass |
| the first store asserts | **passes**, with the function still in the second store's form | **fails**: `Weasel.Core.Migrations.DatabaseValidationException` over `mt_quick_append_events` |

The same on PostgreSQL 15, and the same with the second store on `AutoCreate.All` or with its metadata settings set
off explicitly. The reason is in Marten's `StorageFeatures.AllActiveFeatures`: a store's migration and assert
hold the event store only while it is active (`EventGraph.IsActive`: an event type other than `Archived` is
registered, or a projection). The test's stores register none, so their asserts cover no event object, and the test shows what it
is named for: the second store drops no table, no column and no row of the first. A store that uses its event
store has its types registered, and its assert then reports the function, as in the table before this one.
Reported upstream as JasperFx/marten#6459.

**The JVM store always holds the event store in an apply and an assert** (`docs/marten/STORE_OPTIONS.md`, a
difference since #32). So the JVM's twin of the test asserts everything up to the last step, and a test beside it
pins what the first store is left with, which is what Marten's store is left with once a type is registered.

**What the documentation can say.** Stores that share a schema keep the same event settings. A store whose settings
change migrates the function on its next apply or first use; a second store still running on the old settings fails
its appends from that moment, so change the settings of every store on the schema together. A JVM store's observer
hears each replacement (`StoreObserver.eventAppendFunctionReplaced`), which is the signal that two stores disagree.

### 13. What does the `Quick` append mode change, and what does a failed `Quick` start leave?

**Measured: the function, the route of a start and whose clock stamps an append; the tables, the columns and the
rows of a stream are the same as under the default mode, and a failed start leaves no gap on Marten.** Marten 10.7.0
on PostgreSQL latest and 15, through the console's `create-schema`, `assert-schema`, `apply-schema` and
`event-calls` (the step `start-then-fail` is new); the JVM's side is `EventQuickAppendInteropTests`, marten's
`EventQuickAppendTests` and `SharedDatabaseCheckTests`, written to
`build/spike-results/event-quick-append-interop.md`.

**What the mode and the lock change in the schema: one object.**

| Setting | `mt_quick_append_events` | Everything else |
|---|---|---|
| `Events.AppendMode = Quick` | no `timestamps timestamp with time zone[]` parameter; the insert writes `now()` where the default mode's writes `timestamps[index]` | the same tables, columns, indexes, sequence and functions |
| `Events.UseExclusiveLockOnConcurrentAppends = true` | the same parameters; the body locks the stream's row `for update` where the default is `for no key update` | the same |

So a schema of one mode is migrated to the other by replacing the function, and to the other lock by replacing its
body; Marten's migration and the JVM's leave the same catalog entry and every row as it was
(`SharedDatabaseCheckTests`).

**What the mode changes in a save.**

| Call | Statements, both runtimes | The event's timestamp |
|---|---|---|
| a start | `insert into mt_streams (id, type, version, tenant_id)`, then one `insert into mt_events (…) values (…, nextval(…)) returning seq_id` per event | the application's, when it set one; else the writer's clock |
| an append, an append that starts its stream, a handle's events on a stored stream | one call of `mt_quick_append_events`, with no timestamps | the server's `now()`, **whatever the application set** |

Both runtimes were given the same timestamp of the application's on one event of a start and one of an append: both
keep it on the start and both store the server's time on the append, the same for every event of the call.

**What a failed start leaves, on Marten.** Six steps, each a process of its own that waits for its pending
tombstones, for Guid ids and string keys:

| Step | Marten 10.7.0 under `Quick` | The JVM under `Quick` |
|---|---|---|
| a start of a stored stream | `ExistingStreamIdCollisionException` (23505 on `mt_streams`); **the sequence does not move**; a tombstone stream row at version 0 with nothing under it (JasperFx/marten#6451) | the same exception, the sequence does not move, and no row at all |
| a start of two events, then SQL the server refuses (22012) | the session's events hold the two numbers the inserts returned; **two tombstones** | two tombstones, the same rows (#54) |
| a start of two events beside a start of a stored stream | **two tombstones** for the first start's numbers | two tombstones, the same rows (#54) |
| a start whose answers were read, refused afterwards by an operation of the save | (no such case through Marten's public calls) | two tombstones, the same rows as Marten's in every column but the ids and the numbers |
| the next start | one past the last number, no gap in `mt_events` | Marten's next start is one past the JVM's last tombstone |

The reason for Marten's column is marten#5454: the per-event insert ends in `returning seq_id`, and Npgsql hands
each answer over as it arrives. pgJDBC drops the answers of a round trip the server refused, so the JVM left a gap in the
second and third rows until #54, when weasel's own result handler began to keep them (`docs/marten/EVENTS.md`, "A
refusal behind the append").

**The lock.** With a transaction holding `for key share` on a stream's row (what an insert into `mt_events` takes
through its foreign key), an append by Marten and one by the JVM are both stored at once under the default lock and
both wait until the lock is released under the exclusive one. Two appends to one stream wait for each other under
either.

**What the documentation can say.** `Quick` trades the application's control of an appended event's timestamp for
the server's clock; a start is not affected. A .NET store and a JVM store on one schema hold the same mode and the
same lock setting, or each one's migration replaces the other's function (finding 12).

### 14. What does a read of events return on Marten, and where does it not filter?

**Measured: each read is one command, and a query by an `EventQuery` two; a stream read leaves out archived and
skipped events and nothing else, a stream's state and an event by its id filter nothing, and a query leaves out
archived events only; a store finds a stream's aggregate type only if it started such a stream or has a projection
for the type.** Marten 10.7.0 on PostgreSQL latest and 15, through the console's
`event-calls` (the steps `reads` and `query` are new, and a step may name a `tenant`); the statements' text and the store with no event
tables through a throwaway console on PostgreSQL latest only; the JVM's side is `EventReadInteropTests`, `EventReadTenancyInteropTests` and marten's `EventStreamReadTests`, written to
`build/spike-results/event-read-interop.md` and `build/spike-results/event-read-tenancy-interop.md`.

| Call | Marten 10.7.0's statement | What it leaves out |
|---|---|---|
| `FetchStreamAsync(id, version, timestamp, fromVersion)` | `<the event select> where d.is_archived = FALSE and d.is_skipped = FALSE [and d.version <= $] [and d.version >= $] [and d.timestamp <= $] [and d.tenant_id = $] and d.stream_id = $ order by d.seq_id` | archived and skipped events; the tenant filter is on a conjoined store only |
| `FetchStreamStateAsync(id)` | `select id, version, type, timestamp, created, is_archived, compacted_version from mt_streams where id = $ [and tenant_id = $]` | nothing: an archived stream has a state, with `IsArchived` true |
| `LoadAsync(eventId)`, `LoadAsync<T>(eventId)` | `<the event select> where id = $` | nothing: an archived or a skipped event is returned, and on a conjoined store an event of any tenant (JasperFx/marten#6464). **The JVM differs there on purpose** (#47): `[and d.tenant_id = $]` on a conjoined store, the session's tenant |
| `QueryEventsAsync(EventQuery)` | two commands: `select count(*) as number from mt_events as d where …`, then `<the event select> where … order by d.seq_id OFFSET $ LIMIT $`, the `where` of both being `[tenant_id = ANY($) and] [d.seq_id <= $ and] [d.seq_id >= $ and] [d.timestamp <= $ and] [d.timestamp >= $ and] [d.user_name = $ and] [d.causation_id = $ and] [d.correlation_id = $ and] [d.stream_id = $ and] [d.type = $ \| d.type = ANY($) and] d.is_archived = FALSE [and d.tenant_id = $]` | archived events; a skipped event and a tombstone are returned. The first tenant filter is the query's `TenantId`, the last the session's on a conjoined store when the query names none |

**The bounds.** Zero and null are no bound; any other value is compared as it is, so a `version` of -1 reads
nothing and a `fromVersion` of -1 everything. The timestamp bound is inclusive and is a filter, not a cut: of a
stream whose second event was stamped years ahead, a bound at the third event's time reads the first and the third.
A `DateTimeOffset` bound with an offset that is not zero fails in Npgsql (`InvalidCastException`); the JVM takes an
`Instant`.

**The aggregate type of a stream's state.** `mt_streams.type` holds the aggregate's alias, and Marten resolves it
through `EventRegistry.TryResolveAggregateType`: the aliases this store has written, then the aggregate types of
its projections. Measured on both runtimes: a process that started no stream of the type reads `AggregateType` as
null on a shape with no projection for it, and as the type on a shape that keeps it as an inline snapshot; the
version and the times are read either way. So `aggregateType` is a hint to a store that knows the type, not a
property of the row.

**The other identity's id.** `FetchStreamAsync` refuses it (`InvalidOperationException`, naming the setting) and
sends nothing. `FetchStreamStateAsync` has no guard: a string against a store of Guid ids binds the empty Guid and
answers null, and a Guid against a store of string keys fails in the driver (`InvalidOperationException`:
"Parameter '' cannot be null"). The JVM has the same two results; whether it should refuse both is a question on
the node (#44).

**In a batch.** `IBatchedQuery.Events` (`Load`, `FetchStreamState`, `FetchStream`) and the two stream plans
(`FetchStreamStatePlan`, `FetchStreamPlan`, alone through `QueryByPlanAsync` or in a batch through `QueryByPlan`)
send the same statements, a batch as one command with its document reads, and answer what the single calls answer.
A batched `FetchStream` has no guard on the stream's identity: with the other identity's id the statement goes out
and the server refuses the whole batch (42883, `operator does not exist: uuid = text`); the JVM refuses the call. A
batch under `AutoCreate.None` on a store with no event tables fails over 42P01 like the single reads, and under the
other settings creates the tables.

**A query by an `EventQuery`.** The filters are combined with AND and the page is ordered by sequence. A page
number of 0 or below is page 1 and is reported as 1; a page past the end and a page of size 0 are empty with the
total kept; a page size of -1 runs the count and then fails the page over 2201W (`MartenCommandException`), which
the JVM refuses at the call. `EventTypeName` and `EventTypeNames` are one filter, their union with each name once.
A filter on the correlation id, the causation id or the user name of a store that does not write the column is
`NotSupportedException` naming `EventQuery.<Member>` before anything is sent (`UnsupportedOperationException` on
the JVM, naming the same filters). `TenantId` replaces the session's tenant: on a single-tenanted store
`*DEFAULT*` matches every event and any other value none. A `TimestampFrom` or `TimestampTo` with an offset that
is not zero fails in Npgsql; the JVM takes an `Instant`.

**The stream filter of a query is text, read by its shape.** Marten parses `StreamId` with `Guid.TryParse`: a text
that parses is compared as a Guid with the stream's id, any other text as a stream key. So on a store of Guid ids
a Guid in any form .NET reads names the stream (upper case, braces, 32 digits), and a text that is no Guid matches
nothing: Marten compares it with `d.data ->> 'StreamKey'`, a member of the event's body, since a key is no column
of that store. **On a store of string keys a key that is a Guid's text matches nothing either** (Marten compares
`CAST(d.data ->> 'StreamId' as uuid)`), and that is the key `StartStream` with no key gives a stream. The JVM
answers the same two empty pages and sends nothing for them. The owner's answer on the node (#44) is to follow
Marten; that a store of string keys does not compare such a text as the key it is is JasperFx/marten#6461.

**Under conjoined tenancy** (two shapes, both identities, both PostgreSQL versions). One stream id may be a stream
of each tenant. A session of a tenant reads that tenant's stream and state of the id, and a session of the default
tenant reads none. **`LoadAsync(eventId)` has no tenant filter:** a session of `blue`, and one of the default
tenant, loads an event `red` wrote, and the event says `red`; `LoadAsync<T>` and `batch.Events.Load` do the same
(30 of 30 loads, and 12 of 12 by type, in each shape). A query with no `TenantId` matches the session's
tenant's events; with one it matches that tenant's, whatever the session's, so a session of `red` reads `blue`'s
events by naming it. The JVM answers the stream, the state and the queries the same over the rows of both runtimes.

**The JVM does not answer the load the same, on purpose** (#47, the owner's ruling: a bug in both runtimes).
Under conjoined tenancy its `load(id)`, `load(type, id)` and batched `load(id)` add the session's tenant
(`and d.tenant_id = ?`, bound), so of the same thirty loads ten answer, each to a session of the event's own
tenant, and twenty are null, the default tenant's ten among them. Marten's is JasperFx/marten#6464.
`EventReadTenancyInteropTests` asserts both halves by name
(`Marten loads another tenant's event by its id and the JVM does not`), so it fails when a Marten release has the
fix: make the answers equal again then.

**A typed load.** `LoadAsync<T>` adds `T` to the event types, then reads the row and casts: an event of another
type is `InvalidCastException` on Marten and `ClassCastException` on the JVM.

**No event tables.** Under `AutoCreate.None` each of the three reads fails over 42P01 with Npgsql's
`PostgresException` as it comes (no exception of Marten's around it); under `CreateOnly`, `CreateOrUpdate` and
`All` the read creates the tables and finds nothing. The JVM does the same, with the driver's `SQLException`.

### 15. Which conventional method does an event reach, and what does an ending event leave?

**Measured: the most specific handled type wins and a class comes before an interface; a `Create` and an `Apply`
of related event types are answered differently by a self-aggregating type and by a projection class; an ending
event ends the aggregate where it stands and the events behind it go on, live and inline; a soft-deleted snapshot
is marked and a later event brings it back with what it held.** Marten 10.7.0 (with the JasperFx source generator
it ships) on PostgreSQL latest and 15, through the console's `aggregation-calls` on the shape `aggregation-edges`;
the JVM's side is `AggregationEdgeInteropTests`, written to `build/spike-results/aggregation-edge-interop.md`.

**Which method** (65 streams). With `Apply(Base)` and `Apply(Derived)` a derived event reaches the second only.
An event that is a class with an `Apply` and an interface with one reaches the class's, whichever is declared
first, on every path. An event with a `Create` and no `Apply`, arriving when the aggregate exists, calls nothing.
An event with an `Apply` and no `Create`, arriving first, is applied to an aggregate built by the constructor.
Where a `Create` and an `Apply` take a class and its base, the generator has two answers:

| The handlers | The events | A self-aggregating type (with or without `ShouldDelete`) | A projection class (plain, with `ShouldDelete`, with `DeleteEvent<T>()`) |
|---|---|---|---|
| `Create(Derived)`, `Apply(Base)` | derived, derived | `Created` 1, `BaseApplied` 0 | 1, 1 |
| | base, derived | 0, 1 | 0, 2 |
| `Create(Base)`, `Apply(Derived)` | derived | `Created` 0, `DerivedApplied` 1 | 1, 0 |
| | derived, derived | 0, 2 | 1, 1 |

The KSP processor's evolvers give each (`jasperfx-ksp`); before #46 they gave the projection class's answers for
both, and an interface declared ahead of a class took the event that was both.

**An ending event** (70 streams: `ShouldDelete` on the aggregate, live, inline and inline on a soft-deleted type;
`DeleteEvent<T>()` on a projection, live and inline; an explicit `Evolve` returning null, live and inline). The
three forms answer alike. Live: `[a, b, c]` is null and its last known aggregate the one at version 2;
`[a, b, c, a, b]` is a new aggregate with nothing of the first. Inline: a save that ends with the ending event
deletes the row; `[a, b] [c, a]` leaves a row at revision 4 holding the new aggregate; a start writes the stream's
version into the document's version member and an append 0, as #8 measured. With conventional methods an event
that has an `Apply` alone builds a new aggregate behind the ending event (`[a, b] [c] [b]`: one bump and no
start); an explicit `Evolve` that applies only to an existing aggregate gives null there.

**A soft-deleted snapshot type.** Marten 10.7.0 takes a soft-deleted type with conventional methods (its check
of that is of the reflection path the generator replaced). An ending event marks the row and leaves it at the
revision of the last event applied; `LoadAsync` by id returns the marked document. A later event is applied onto
what the marked row held and the row is live again: after `[a, b] [c] [a, b]` the row says one start and two
bumps at revision 5, where the live aggregate says one and one. The JVM does the same; it refused such a type
when the store was built until this was measured.

### 16. What do two runtimes need to aggregate one another's streams?

**Measured: nothing beyond what sharing a stream needs (finding 11).** Marten 10.7.0 on PostgreSQL latest and
15, through the console's `aggregation-calls` on the four shapes `aggregation-interop…`; the JVM's side is
`AggregationInteropTests`, written to `build/spike-results/aggregation-interop.md`.

**The answers are the same.** For Guid ids and string keys, under both append modes, over streams written by
Marten, by the JVM and by both in turn, both runtimes give the same live aggregate, the same aggregate up to each
version, from each version and up to each event's timestamp, and the same last known aggregate, alone and within
a bound. An aggregate read from a version on is built by whatever handles the first event read: from version 2
of `[a, b] [b, b]` it holds three bumps and no start, and from any version of a stream that ends there is none.

**The snapshot rows are the same** after each save, whoever wrote the earlier ones: the revision is the stream's
version, the JSON's version member holds the stream's version after a start and 0 after an append, a save whose
last event ends the aggregate deletes the row, and the next save that starts it again writes a row at the
stream's version. A snapshot one runtime deleted is started again by the other.

**A strong-typed id is stored as the value it wraps** in the `id` column by both, and as an object in the JSON by
both: `"id": {"value": "…"}` from a .NET `record struct EdgeTypedId(Guid Value)` under camel casing and from a
JVM class or record with the one member `value`. Each loads the other's snapshot by its own wrapped id.

**A strong-typed id is a tag type** of both stores unless the setting is off (`Events.AutoDiscoverTagTypes`, on by
default in both since #51): for `EdgeTypedId` the schema has `mt_event_tag_edge_typed_id`, `mt_dcb_tag_version`,
`mt_dcb_tag_version_sequence` and a parameter `tag_edge_typed_id_values varchar[]` of `mt_quick_append_events`, the same
from either runtime. Until #51 the .NET store had to turn the setting off.

### 17. What do two runtimes need to project one another's events inline?

**Measured: nothing beyond what sharing a stream needs (finding 11).** Marten 10.7.0 on PostgreSQL latest and 15, for
Guid stream ids and string keys, through the console's `projection-calls`; the JVM's side is `ProjectionInteropTests`.

**The rows are the same** after each of six saves, whoever made the earlier ones. A multi-stream document's revision
goes up by one at each write, its version member holds 0 in the JSON, and a delete event removes the row; what an event
projection stores is an ordinary document with a Guid version. **So are the loads:** one for each multi-stream
projection that takes an event of the save, and none for the event projection.

**What an enrichment changes in an event is stored.** An event projection's `EnrichEventsAsync` runs before the save's
batch is written, so the member it set is in `mt_events.data`, for a start and for an append. The JVM wrote the body
before its projections ran until this was measured.

**A multi-stream projection's `EnrichEventsAsync` is never called inline** (0 calls in the six saves).

**Four things of Marten 10.7.0's own:**

- **Fanned-out children are lost** (JasperFx/jasperfx#1521): of the children 1, 1, 2 of one event, fanned out before the
  grouping, the document holds `[1]`. The JVM's holds `[1, 1, 2]`. The test asserts both by name, so it fails on the
  release that fixes it.
- **An inline event projection that starts a stream loses the event:** the save succeeds, the projection's document is
  stored, and `mt_events` has no such event. No error says so. The JVM refuses the append.
- **A delete event with events of the same document behind it in one save has two answers:** with an explicit `Evolve`
  the document is deleted, and with conventional methods a new document is made of the events behind it
  (`{"id": "b", "items": 9}` at revision 2). The JVM has the explicit form only, and its answer.
- **A document stored by a `Project` method has no table** after `ApplyAllConfiguredChangesToDatabaseAsync` unless the
  projection calls `RegisterPublishedType`: the first save fails with 42P01. The JVM has the same rule.

### 18. What do two runtimes need to write one flat table?

**Measured: the same declaration, and a table name in lower case.** Marten 10.7.0 on PostgreSQL latest and 15, for Guid
stream ids, string keys and enums held as names, through the console's `flat-table-calls`; the JVM's side is
`FlatTableInteropTests`.

**The schema is the same both ways:** the table, its key and index, and one function per projected event type with
Marten's name and text. **The rows are the same** after each of seven saves, whoever made the earlier ones, for a column
of each kind of value, and neither runtime makes a request beside the save's own. An event type that maps only some of
the columns makes no row where there is none. Under Marten an enum's and a wrapped value's column is declared on the
table and the wrapped type registered (`RegisterValueType`); the JVM needs neither.

**A `setValue` text with a quote or a backslash** gives the two functions different texts, since the JVM escapes it and
Marten does not (JasperFx/marten#6466).

**Three things of Marten 10.7.0's own** (JasperFx/marten#6468), each pinned by a test that fails on the release that
fixes it:

- **A table with upper-case letters in its name takes no event.** The function names the key's constraint and the table
  of a count without quotes: 42704, `constraint "pkey_flatnotes_account" for table "FlatNotes" does not exist`, for an
  event that maps every column, and 42P01 for one that counts. The JVM quotes both, so its function's text is another
  one and each migration replaces the other's.
- **Two event types of one simple name share one function.** One function replaces the other, and both event types are
  written with the mapping that is left, with no error. Which one is left differs from process to process: Marten
  creates the functions in the order of a map keyed by the event's `Type`, not in the order declared. Of 100 processes
  that created the schema, 95 kept the second mapping and 5 the first. The JVM refuses the pair when the store is built.
- **Under `AutoCreate.None` a flat table takes no event until something lists the schema objects**, since Marten builds
  the statements only then: `InvalidOperationException` for an upsert and `IndexOutOfRangeException` for a delete, on a
  complete schema. The console therefore lists them first.

### 19. What does a session of several tenants do on Marten, and what does the JVM do otherwise?

**Measured: one stream id under two tenants is two streams on every path of both runtimes, with the same rows.** Marten
10.7.0 on PostgreSQL latest and 15, for Guid stream ids and string keys under both append modes, through the console's
`tenant-script`; the JVM's side is `TenantScriptInteropTests`.

**A failed save's tombstones are the saving session's tenant's,** on both runtimes, whichever tenants the lost events
had: the root session's two events and its nested tenant's fill the numbers under the root's tenant.

**Three things of Marten 10.7.0's own:**

- **A nested session's lock blocks the save it belongs to.** `session.ForTenant(x).Events.AppendExclusive(…)` and
  `FetchForExclusiveWriting(…)` lock the stream on a connection of the nested session, and `session.SaveChangesAsync()`
  writes on the root's. The save waits for that lock and fails with `MartenCommandException` when the command times out.
  In a session opened for the tenant both work. The JVM's nested sessions share the connection, and the save goes
  through (`a_nested_tenants_exclusive_append_and_fetch_are_saved_by_the_session_they_came_from`).
- **After a refused save the nested session still holds the aggregate** of the events that were refused: its
  `FetchLatest` sends nothing. The JVM has let go of it and reads.
- **With single tenancy,** one stream fetched for writing through two nested tenants and written by both is one stream.
  After the save Marten's `FetchLatest` through the second answers the aggregate from before the save (version 2), and
  the JVM's the stream as stored (version 5). The test asserts both by name.

### 20. What do two runtimes need to share tags?

**Measured: the same tag types, named in both stores, in one order, with suffixes in lower case.** Marten 10.7.0 on
PostgreSQL latest and 15, on ten shapes, through the console's `tag-calls`; the JVM's side is `TagScriptInteropTests`.

**The schema is the same both ways**, tag tables, version table, sequence and function. **The rows are the same**
whichever runtime saves: the tag tables, and the rows of `mt_dcb_tag_version` but for their numbers, which come from one
sequence. Each finds the other's events by their tags, folds them to the same aggregate, and reads the same tags.

**Round trips.** Marten sends one command for `QueryByTagsAsync`, `AggregateByTagsAsync`, `EventsExistAsync`, a batch of
them and `FetchForWritingByTags`, two for `QueryByTagsAsync` with the tags, two for `QueryEventsAsync` and three with the
tags, and for a tagged save one and the commit. The JVM sends one for each read, and the same for a save. A save that lost a
boundary has one more read on both, of what moved it.

**The boundaries are the same**, in fourteen scripts of decisions and what they lose to, and two with a session of each
tenant: which save is refused, the tags, the sequence and the event type its `DcbConcurrencyException` names, its message but for Marten's link
at the end, and the rows afterwards. **With single tenancy the version rows carry the tenant of the session** on both,
so two sessions that name different tenants of such a store both commit on one boundary (JasperFx/marten#6485).

**The values of a tag type are listed the same**, for each kind of value and by tenant: the text, the order, the counts, the
first and last sequence and the next page. **A tag that is the stream's identity puts the event into the same stream** on
both, one either runtime started, and an event with two such values is refused by both.

**What Marten 10.7.0 does on its own** (told to the lead on #51, who filed them):

- **`EventsExistAsync` with conditions over two tag types answers false** for an event that has one of the two tags,
  alone and in a batch, where `QueryByTagsAsync` with the same query returns that event. The JVM answers true.
  JasperFx/marten#6487.
- **A day tag of 0001-01-01 or 9999-12-31 is stored and never found** by a read by tags; `EventQuery.TagValues` finds it.
  Both runtimes store the day itself. Marten asks for it with a parameter that Npgsql sends as `-infinity` or `infinity`;
  the JVM finds it. JasperFx/marten#6488.
- **A second tag of one type on an event appended through `ForTenant` of a tenantless session is written nowhere**
  under conjoined tenancy, and under the `Quick` append mode so is every tag of an event that starts a stream. The JVM
  writes them. JasperFx/marten#6486.
- **That save moves the version rows of the outer session's tenant,** `*DEFAULT*`, and not of the event's. So an
  append through `ForTenant("red")` does not conflict with a boundary a session of `red` read, and two boundaries read
  through `ForTenant` of two sessions both commit. The JVM refuses the second save in both cases. JasperFx/marten#6484.
- **A save that failed and is made again on the same session sends the first attempt's event operations once more,**
  beside the new ones: an appended event is stored twice, as versions 1 and 2, and a stream that was to be started
  collides with itself (`ExistingStreamIdCollisionException`, also where the first failure was a lost boundary). It
  needs no tags. The JVM makes the same save again and stores the event once.
- **A table suffix with an upper-case letter fails every tagged append and read** over 42P01: the table is created under
  a quoted name and used under an unquoted one. JasperFx/marten#6489.
- **Tag types found from `[DcbTag]` members are registered in no order a second store can work out:** for events added as
  Moved, Priced, Aired the order was term, ledger, student, course, room, day, the same in six processes. The order is
  that of the function's parameters, so both stores name their tag types. JasperFx/marten#6490.
