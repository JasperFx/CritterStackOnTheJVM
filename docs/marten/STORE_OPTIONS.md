# Store options, `DocumentStore` and the schema (issue #32)

`StoreOptions` holds a store's settings, and `DocumentStore` is the singleton built from them. The store creates the
event store's schema as weasel objects with Marten 10's names and layouts, so a .NET Marten 10 store with the same
settings and a JVM store can share a database. This replaced the spikes' fixed `spike-schema.sql`: since #33 the
command pipeline runs on a store's schema objects too ([SESSIONS.md](SESSIONS.md)), and #43 deleted the file with
the spike's event operations. Every schema object of a store is made or migrated by weasel's migration.

```java
DocumentStore store = StoreOptions.builder(dataSource)
    .storeName("orders")
    .databaseSchemaName("orders")
    .events(events -> events.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED))
    .resilience(resilience -> resilience.writeMaxAttempts(5))
    .buildStore();

store.getStorage().applyAllConfiguredChangesToDatabase();
```

- **Java and Kotlin use the same builder.** Every setting is a builder member, and a new setting is a new member,
  never a new constructor parameter (#10). `marten-javac-it` configures a store from plain Java.
- **Options are immutable** once built. `options.toBuilder()` gives a builder with the same settings, for a second
  store that differs in a few.
- **Building a store opens no connection.** The first schema call or first use does.
- **The `DataSource` is the application's.** A store takes a `javax.sql.DataSource`, never a connection string, and
  `close()` never closes it. **Close the store before the data source:** `close()` waits for the store's
  background work, the HiLo prefetches and the tombstone writes of failed saves ([events](EVENTS.md#tombstones)),
  which need their connections.

## Settings

### Connection and schema

| Setting | Default | Notes |
|---|---|---|
| `StoreOptions.builder(dataSource)` | required | Any `javax.sql.DataSource`. A data source per tenant database arrives with the node `partitioning-tenancy` |
| `storeName` | `Marten` | Names the store in messages, binds the observer (below) and derives the advisory lock id |
| `databaseSchemaName` | `public` | Lower-cased, and must be an identifier. Marten's `DatabaseSchemaName` |
| `events { databaseSchemaName }` | the store's | Marten's `Events.DatabaseSchemaName`. The dead letter events table follows the events, as in Marten; the system functions stay in the store's schema |
| `autoCreate` | `CREATE_OR_UPDATE` | The four modes, below |
| `commandTimeout` | 5 seconds | A `Duration`. The store's own statements (startup checks, cleaning, statistics) use it as their JDBC query timeout, rounded up to whole seconds. Sessions enforce it with the driver's query timer in milliseconds, and `SessionOptions.timeout` replaces it for one session ([SESSIONS.md](SESSIONS.md)) |
| `nameDataLength` | 64 | PostgreSQL's `NAMEDATALEN`. An object name of that many characters or more is refused before anything is created |
| `applyChangesLockId` | 4004, or derived | The advisory lock a full apply holds. See "Several stores" |
| `applyChangesLockTimeout` | 10 seconds | How long an apply waits for that lock: tried every 50 ms at first, doubling to 250 ms |
| `registerDocumentType(type)`, `document(type, configure)` | none | A document type and its mapping (alias, schema, id member, numeric revisions, tenancy): Marten's `RegisterDocumentType<T>()` and `Schema.For<T>()`. Its table is created and migrated with the store's objects; a type that is not registered is mapped with the defaults at its first use. See [DOCUMENTS.md](DOCUMENTS.md) (#34) |
| `addSchemaObject(object)` | none | A table, function or sequence of the application's own, created and migrated with the store's: Marten's `Storage.ExtendedSchemaObjects`. Write a function's body the way `pg_get_functiondef` prints it (`… RETURNS text LANGUAGE sql IMMUTABLE AS $function$ … $function$;`, as Marten's own sources are): weasel compares the two texts after a light canonicalization, and another spelling of the same function reads as a difference on every assert |
| `migrationLogger` | weasel's default | Sees each migration's DDL |

There is no page-size setting: paging at 255 statements and 65,535 parameters is the driver's limit, not a choice.

### Events

| Setting | Default | Marten's |
|---|---|---|
| `streamIdentity` | `AS_GUID` | `Events.StreamIdentity` |
| `tenancyStyle` | `SINGLE` | `Events.TenancyStyle`. `CONJOINED` puts `tenant_id` first in the key of `mt_streams` |
| `correlationIdEnabled`, `causationIdEnabled`, `headersEnabled`, `userNameEnabled`, `enableAllMetadata()` | off | `Events.MetadataConfig`. Opt-in, as in Marten 10. The columns are always on `mt_events`, as Marten creates the table; the flags add parameters to `mt_quick_append_events` |
| `enableUniqueIndexOnEventId` | off | `Events.EnableUniqueIndexOnEventId` |
| `enableEventTypeIndex` | off | `Events.EnableEventTypeIndex` |
| `useIdentityMapForAggregates` | on | `Events.UseIdentityMapForAggregates` ([sessions](SESSIONS.md)) |
| `cacheAggregatesForWriting(type)`, `…(type, sizeLimit)` | no type | `Events.CacheAggregatesForWriting<T>()`: aggregates of the type are kept between sessions for `fetchForWriting`, at most 1,000 of all types unless a limit is given ([events](EVENTS.md#keeping-aggregates-between-sessions)) |
| `aggregateWriteCache` | the store's own | `Events.AggregateWriteCaching.Cache`: the application's `AggregateWriteCache` in place of the store's |
| `useMandatoryStreamTypeDeclaration` | off | `Events.UseMandatoryStreamTypeDeclaration`: every new stream names its stream type ([events](EVENTS.md#a-store-that-asks-every-stream-for-its-type)) |
| `streamIdType(type)` | none | The JVM's own: a type of the application's that names a stream, wrapping one `UUID` or one `String` ([events](EVENTS.md#a-stream-id-of-the-applications-own-type)). Marten finds a strong-typed id by the aggregate's identity member |
| `ignoreIndex(name)` | none | `Events.IgnoreIndex`: an index on the event store's tables that a migration leaves alone ([events](EVENTS.md#indexes-on-the-event-tables)) |
| `addEventType`, `addEventTypes`, `mapEventType` | none | `Events.AddEventType`, `AddEventTypes`, `MapEventType`. A sealed type registers the concrete types it permits; two types may be mapped to one name ([events](EVENTS.md#event-type-names)) |
| `mapEventTypeWithNameSuffix`, `mapEventTypeWithSchemaVersion` | none | Marten's `MapEventTypeWithNameSuffix` and `MapEventTypeWithSchemaVersion`, each over the type's own name or a name given: `<name>_<suffix>`, `<name>_v<version>` |
| `namingStyle` | `CLASSIC_TYPE_NAME` | `Events.EventNamingStyle`: how a type with no name of its own gets one ([events](EVENTS.md#event-type-names)) |
| `clock` | the system's UTC clock | `Events.TimeProvider` |
| `appendMode` | `QUICK_WITH_SERVER_TIMESTAMPS` | `Events.AppendMode`: that mode or `QUICK`, under which the server stamps an append and a start is the stream's row and an insert per event ([events](EVENTS.md#the-quick-append-mode)). `RICH` is refused when the options are built: there is no rich append on the JVM |
| `useExclusiveLockOnConcurrentAppends` | off | `Events.UseExclusiveLockOnConcurrentAppends`: an append locks its stream's row `for update`, not `for no key update` ([events](EVENTS.md#the-exclusive-lock-on-concurrent-appends)) |

**No compatibility switches.** There is no `restoreV8Defaults` or `restoreV9Defaults`. The store always behaves as
Marten 10 does: bigint events, advanced async tracking, extended progression tracking, event skipping, side effects
on inline projections. The settings that Marten 10 keeps as settings (the aggregate identity map, `DcbConflictScope`,
projection error handling, strict stream identity enforcement) become builder members in the nodes that build those
features, each with Marten 10's default.

### Tenancy

| Setting | Default | Notes |
|---|---|---|
| `tenantIdStyle` | `CASE_SENSITIVE` | `FORCE_UPPER_CASE` or `FORCE_LOWER_CASE` convert every supplied tenant id, without regard to the machine's locale. Null, empty and `*DEFAULT*` are the default tenant in every style |
| `defaultTenantUsageEnabled` | on | Off, a call for the default tenant throws `DefaultTenantUsageDisabledException` |

`options.resolveTenantId(tenantId)` is the one place a supplied tenant id is corrected and checked. Every call that
takes a tenant id goes through it (today: `deleteSingleEventStream`), and so will sessions.

### Resilience

`resilience { … }` holds the retry settings. There is no Polly-style pipeline and no user-supplied classifier: the
classifiers are weasel's.

| Setting | Default | Notes |
|---|---|---|
| `readMaxAttempts`, `readRetryBaseDelay` | 4 attempts, 50 ms | Three retries with exponential back-off, as Marten's default. A timeout is never retried |
| `writeMaxAttempts`, `writeRetryBaseDelay` | 4 attempts, 50 ms | |
| `writeRetryRules` | `BEYOND_MARTEN` | Or `MARTEN_PARITY`. `BEYOND_MARTEN` also retries a unit of work whose connection died before the commit was sent, which is why the session timeout check below exists. A session on a Spring-managed transaction always uses `MARTEN_PARITY` |
| `conflictRerunEnabled` | on | Re-run the handler from a fresh read after an optimistic version conflict. Off, the conflict fails the command on its first attempt |
| `conflictRerunMaxAttempts`, `conflictRerunBaseDelay` | 12 attempts, 2 ms | The re-run's own budget and back-off |

`readRetryPolicy()`, `writeRetryPolicy()` and `pipelineOptions()` hand these to weasel's retry loop and to the command
pipeline. Batch replay and stale-snapshot replay stay test-only controls and are not settings.

### JSON

| Setting | Default | Notes |
|---|---|---|
| `serialization { enumStorage }` | `AS_INTEGER` | Marten's `EnumStorage`. `AS_STRING` stores the constant's name as declared (`IN_PROGRESS`) |
| `serialization { casing }` | `DEFAULT` | Marten's `Casing`, starting from the JVM name: `DEFAULT` stores `taskId` as declared, `SNAKE_CASE` `task_id`; `CAMEL_CASE` changes only a name that starts in upper case |
| `serialization { addModule }` | none | A Jackson module for a type the application does not own. It must not change naming |

JSON is not pluggable: the store builds its serializer from these (`store.serializer`) and uses no mapper of the
application's. Values are written in Marten's forms; names are the JVM's own, by the owner's decision, so **a .NET
store sharing the database sets `Casing.CamelCase`** (or both sides set snake case), and a JVM application joining a
.NET store on its default casing names its members with `@JsonProperty("TaskId")`. Enums stored as strings, and
dictionaries keyed by an enum, match a .NET store only when the constant carries the .NET name. The whole
configuration, the pairs of settings that were measured, and why Jackson 3, are in [JSON.md](JSON.md) (#31).

## Schema operations: `store.storage`

| Call | Marten's | |
|---|---|---|
| `applyAllConfiguredChangesToDatabase()` / `(AutoCreate override)` | `ApplyAllConfiguredChangesToDatabaseAsync` | Creates or updates everything, under the store's advisory lock. An explicit apply migrates even when the mode is `NONE`. Throws on a failed startup check, on a lock it could not get in time, and on a change the mode does not allow |
| `assertDatabaseMatchesConfiguration()` | `AssertDatabaseMatchesConfigurationAsync` | Throws `DatabaseValidationException` with the DDL that would close the difference |
| `createMigration()`, `writeMigrationFile(path)` | `CreateMigrationAsync`, `WriteMigrationFileAsync` | The difference, without applying it |
| `toDatabaseScript()`, `writeCreationScriptToFile(path)`, `writeScriptsByType(directory)` | the same names | The DDL for Flyway or Liquibase. These need no database |
| `allObjects()`, `allSchemaNames()` | the same names | |
| `ensureEventStorageExists()` | `EnsureStorageExistsAsync(typeof(IEvent))` | First use: checks and migrates the event store's objects once per store. Never migrates under `AutoCreate.NONE` |

Applying on startup and asserting on startup are these two methods, called by the application (or by the Spring Boot
starter, later). The core has no hosted service; a failed apply throws.

**AutoCreate.** `ALL` drops and recreates what differs; `CREATE_OR_UPDATE` creates what is missing and updates in
place; `CREATE_ONLY` creates what is missing and refuses to change what exists; `NONE` never touches the schema on
first use.

**The objects.** With Marten's names and layouts: `mt_streams`, `mt_events`, `mt_events_sequence`,
`mt_event_progression`, `mt_event_projection_floors`, `mt_event_range_marks`, `mt_rebuild_plan`, `mt_rebuild_queue`,
`mt_parked_identities`, `mt_high_water_skips`, `mt_high_water_late_events`, `mt_doc_deadletterevent`, the functions
`mt_quick_append_events`, `mt_archive_stream`, `mt_unarchive_stream`, `mt_mark_event_progression`,
`mt_mark_progression_with_skip`, and Marten's 21 system functions. The function sources are Marten 10's own, kept as
classpath resources. The interop harness (`interop/README.md`) compares them with what released .NET Marten creates,
both ways, for each shape.

**The interop baseline is Marten 10.7.0** (the owner's decision, 2026-12-23, with #36): parity is held against
10.7.0 and later, and 10.6.0 is not a target. The harness pins that release
(`interop/dotnet/MartenInterop/MartenInterop.csproj`), and the function sources here are 10.7.0's. The table
structure is the hard requirement: it is what lets a .NET store and a JVM store share a database. The function
sources are checked the same way, and when a later Marten release changes a function's source and no table,
taking the new source is a routine update, reported by the node that raises the pin.

One difference from Marten: a .NET store with no event types registered leaves the event store out of an apply. The
JVM store always includes it.

## Store-level calls: `store.advanced`

| Call | Marten's | |
|---|---|---|
| `fetchEventStoreStatistics()` | `FetchEventStoreStatistics` | Event count, stream count and the sequence's last value, in one round trip. All zero when the event tables are not there |
| `clean.deleteAllEventData()` | `DeleteAllEventDataAsync` | Empties the events, streams and the daemon's progress, and restarts the sequence at 1 |
| `clean.deleteSingleEventStream(id, tenantId?)` | `DeleteSingleEventStreamAsync` | A `UUID` or a `String`, matching the store's stream identity. Under conjoined tenancy with no tenant given, the stream is deleted in every tenant that has it |
| `clean.deleteAllDocuments()` | `DeleteAllDocumentsAsync` | Empties every `mt_` table in the store's schemas except `mt_event_projection_floors` and `mt_event_range_marks`, in one statement. As in Marten that includes the event tables, and the event sequence is not restarted (#35) |
| `clean.deleteDocumentsByType(type)` | `DeleteDocumentsByTypeAsync` | Maps the type and creates its table if need be, then empties it |
| `clean.deleteDocumentsExcept(types…)` | `DeleteDocumentsExceptAsync` | Empties every other mapped type; a mapped type with no table yet is passed over |
| `clean.completelyRemove(type)` | `CompletelyRemoveAsync` | Drops the type's table; its next use creates it again |
| `clean.completelyRemoveAll()` | `CompletelyRemoveAllAsync` | Drops every `mt_` table, function and sequence in the store's schemas, and the application's registered objects. The next use creates them again |

`store.options` is the read-only view of the settings (Marten's `IReadOnlyStoreOptions`).

The helpers an application's tests build on these (fixtures, the JUnit extension, the SQL logger) are in
`TEST_SUPPORT.md`.

## The startup check, and a function in another form

A store checks its database in one round trip before it applies, before it asserts, and once before its first use, in
every AutoCreate mode. A failed check throws a `StoreStartupCheckException` and changes nothing. There is one check
today: the session timeout. Until #43 there was a second, which refused an `mt_quick_append_events` in another form;
the store now migrates it (below).

### The session timeout

The default write retry rules (`BEYOND_MARTEN`) retry a unit of work whose connection died before its commit was
sent. After a network partition the old backend can sit idle in its transaction, holding row locks, until the server
ends it. So the rules need one of two settings:

- `idle_in_transaction_session_timeout` on the server, for the role the store connects as, or
- `tcp_user_timeout` on the connection.

TCP keepalives do not help (spike 1). With neither, `SessionTimeoutNotConfiguredException` names both settings and the
alternative, `writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY)`, under which the check is not made.

### The shared database: a changed event setting is migrated, not refused

The owner's decision (#43): "the jvm should migrate the metadata changes. In all cases, all database schema objects
should be created or migrated by the jvm version of weasel." So an `mt_quick_append_events` in another form than the
store's own, left by another store or by this store under earlier settings, stops nothing. The store's migration
replaces it, as Weasel on .NET does: every form of the function the catalog holds is dropped (`drop function if
exists <schema>.mt_quick_append_events(<the catalog's identity arguments>) cascade`) and the store's own is created,
in the migration's one transaction. Marten 10.7.0 was measured first on each change, and the JVM's result is compared
with Marten's object by object (`SharedDatabaseCheckTests`, `EventMetadataTests`):

| The change | What the migration does, on both runtimes |
|---|---|
| A metadata setting on or off (any of the sixteen combinations to any other) | The function is the one delta, and it is replaced. The four metadata columns of `mt_events` exist whatever the settings, so no column is added or dropped and every row stays, readable by both runtimes |
| The append mode, `Quick` to the default mode or back | The function is the one delta, and it is replaced (it gains or loses `timestamps`). No column or row changes; a row keeps the timestamp it was written with |
| `UseExclusiveLockOnConcurrentAppends` on or off | The function is the one delta: its parameters are the same and its body differs (`for update`), which weasel's diff reads, and it is replaced |
| Rich append to a quick mode, `EnableBigIntEvents` off to on | The function is replaced (it gains `timestamps`, or `bigint`); the other objects those settings change are migrated by their own deltas |
| Guid stream ids to string keys, or back | **Not migratable on either runtime.** The type of `mt_streams.id` cannot change under the foreign key from `mt_events`: PostgreSQL refuses with `42804` (`foreign key constraint "fkey_mt_events_stream_id" cannot be implemented`). Marten's apply fails with `MartenSchemaException` ("DDL Execution for 'All Configured Changes' Failed!"), the JVM's with the driver's `SQLException` over the same SQLSTATE (a failed statement of a migration is the driver's own exception on the JVM: there is no twin of `MartenSchemaException`), and the migration's transaction leaves the schema as it was |

When the migration runs is the store's `autoCreate`, as in Weasel:

| `autoCreate` | An apply (`applyAllConfiguredChangesToDatabase`) | The first use of the event storage |
|---|---|---|
| `ALL`, `CREATE_OR_UPDATE` | replaces the function | replaces the function |
| `CREATE_ONLY` | refused: weasel's `SchemaMigrationException`, naming the function; nothing changes | refused the same way |
| `NONE` | replaces the function (an explicit apply always applies) | nothing is migrated; the store's append then fails on the server (below) |

`assertDatabaseMatchesConfiguration()` changes nothing and reports the delta: weasel's `DatabaseValidationException`
with the DDL, Weasel's message. When the function it found is in another form, the store adds what it knows:

```
Store 'orders' found store_startup.mt_quick_append_events in another form than its own: another store with different event settings shares this schema, or this store's event settings changed.
  found:    (stream uuid, …, headers jsonb[], expected_version integer) returns integer[]
  expected: (stream uuid, …, timestamps timestamp with time zone[], expected_version bigint) returns bigint[]
This store's migration replaces the function (…). If a .NET Marten store shares this database, give it the same event settings:
  - Events.AppendMode = EventAppendMode.QuickWithServerTimestamps, Marten 10's default (the function found takes no timestamps parameter, as Rich and Quick append create it)
  - Events.EnableBigIntEvents = true, Marten 10's default (the function found has expected_version integer and returns integer[])
  - Events.MetadataConfig: HeadersEnabled = false (the event metadata settings must be the same in both stores)
```

| What was found | The .NET setting named |
|---|---|
| No `timestamps` parameter, by a store in the default mode | `Events.AppendMode = EventAppendMode.QuickWithServerTimestamps` (Rich and Quick append create the function without it) |
| A `timestamps` parameter, by a store in the `Quick` mode | `Events.AppendMode = EventAppendMode.Quick` (the default mode creates the function with it) |
| `expected_version integer`, returning `integer[]` | `Events.EnableBigIntEvents = true`, Marten 10's default |
| Metadata parameters that differ | each `Events.MetadataConfig` flag that differs, with the value it must have |
| `stream` of the other type | `Events.StreamIdentity` |
| Parameters the JVM store does not send | DCB tag types, per-tenant partitioning and strict stream identity, which the JVM does not support yet |

**The observer is told when a migration replaced another form:**
`StoreObserver.eventAppendFunctionReplaced(found, expected)`, once per migration that did it, with the parameter
lists as the catalog prints them (several forms found are separated by `"; "`). It is not called when the store
creates the function, or replaces one with its own parameters whose body differed. Nothing has failed when it is
called; it is how an operator learns that two stores with different event settings share a schema, because then it
is called at every start of either.

**The requirement stays: a .NET Marten store that shares a schema with a JVM store must use the same event
settings.** The JVM store does not adapt its append call to the function it finds, and neither does Marten. The
measured consequence of breaking it (Marten 10.7.0, PostgreSQL latest and 15; `SharedDatabaseCheckTests`):

- Each store's migration replaces the other's form of `mt_quick_append_events`. There is one function of the name
  afterwards, in the form of whichever store migrated last.
- The store whose form is gone fails its next append on the server, since no function of the name takes its
  parameters: `42883` (`function <schema>.mt_quick_append_events(uuid, …) does not exist`). On Marten that is
  `Marten.Exceptions.MartenCommandException`; on the JVM weasel's `CommandException`, its twin, with the driver's
  `SQLException` as the cause. Neither runtime names the failure further, and nothing is written.
- Its assert reports the function as the one change (`mt_quick_append_events: Update`), and an apply restores its
  own form, which breaks the first store in turn.
- No event, stream or column is lost at any point: only the function changes hands.

Marten's own test of two stores on one schema,
`always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created`, is green in
Marten's CI and ends with the first store's assert passing. Run step by step on Marten 10.7.0 with the test's own
options (the console's `two-store-apply`), every step passes, and the function is in the second store's form when
the first store's assert passes: neither store registers an event type, and a Marten store's migration and assert
hold the event store only while it is active (`StorageFeatures.AllActiveFeatures`: an event type or a projection
registered). With one event type registered in
both stores the first store's assert fails with `Weasel.Core.Migrations.DatabaseValidationException` over the
function (reported upstream as JasperFx/marten#6459). **The JVM store always holds the event store in an apply and an assert** (the difference noted under
"Schema operations" above), so its assert reports the function in both cases; the twin of Marten's test asserts
everything up to that last step (`EventMetadataTests`).

## Several stores in one JVM

An application can run several stores, over several databases or several schemas of one.

- **A store keeps no global or static mutable state.** Its schema objects, its record of which features it has
  checked and its migrator belong to the instance. `NoSharedMutableStateTests` scans the main sources of `jasperfx`,
  `jasperfx-kotlin`, `weasel` and `marten` for a `var` or a mutable holder in a Kotlin `object`, a `companion object`
  or at the top level of a file, and for mutable Java statics. An exception carries `// shared-state: <reason>` and
  is listed in that test. Today there are five: two `ClassValue` caches and the lookups' empty table in `jasperfx`,
  and the text cache of the upsert the command pipeline writes a snapshot with. Each is derived from its key alone, so it is the same for every store.
- **`storeName` reaches the observer by binding.** `StoreObserver.forStore(storeName)` is called once when the options
  are built, and the observer it returns receives that store's callbacks. An observer that reports per store (a
  metrics registry, say) returns an instance that carries the name as a tag. The callbacks themselves take no name, so
  they stay allocation-free. The default returns the observer unchanged.
- **Advisory lock ids.** The default store name takes Marten's id, 4004, so a JVM store and a .NET store on one
  database apply one after the other. A named store derives its id from its name (FNV-1a, in the range from
  `0x40000000` up), the same in every process, so two named stores on one database do not wait on each other. Two
  stores that both keep the default name share 4004 and take turns, as two .NET stores do. `applyChangesLockId(n)`
  sets an id outright.
- **`TwoStoresTests`** runs two stores side by side over two schemas of one database (different stream identity,
  tenancy, metadata and AutoCreate, applied at the same time) and over two databases.

## Internal lookups

By the rule in `docs/core/INTERNAL_LOOKUPS.md`: the record of checked features is weasel's `ClassLookup`, owned by the
store's database. The store's own features are a fixed list of three or four, read once per feature type, so they
stay a list. Function sources are read from the classpath when a store is built and are not cached.

## Left for other nodes

- The store's append operation is `session.events` ([EVENTS.md](EVENTS.md), #8 and #43). Sessions and the
  pipeline's use of the store are #33 ([SESSIONS.md](SESSIONS.md)). The spike's `QuickAppendEvents` is gone (#43).
- Document tables are the store's own since #34 ([DOCUMENTS.md](DOCUMENTS.md)): one feature per document type,
  between the application's own objects and the event store. The dead letter events' table is still built apart
  from a mapping.
- Tenant-bound sessions and snapshot documents under conjoined tenancy: with sessions and documents.
- Marten's `EventSequenceOwnershipRelease` (a one-time fix for sequences an older Marten created as owned by
  `mt_events`) is not ported: a JVM store never created such a sequence.
