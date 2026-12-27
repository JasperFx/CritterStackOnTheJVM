# Events: start a stream, append, read it, aggregate it, snapshot it and fetch it for writing (#8, #43, #44, #46)

The first event slice on the real store. A session starts a stream or appends to one through `session.events`; the
save writes each stream's events with one call of the store's own `mt_quick_append_events`, in the same composite and
the same round trip as the session's documents. A stream is read back whole, and aggregated live; an inline
single-stream projection keeps its aggregate as a document, written by the same commit; and a command handler
fetches a stream for writing, with its aggregate and the version it decides on.

The reference is Marten 10.7.0 (`src/Marten/Events`: `EventStore.Operations.cs`, `EventGraph.Actions.cs`,
`QuickEventAppender.cs`, `Operations/QuickAppendEventsOperationBase.cs`, `LockStreamsForAppend.cs`,
`EventStatement.cs`) with JasperFx 3.38.1, which it pins. The database side is Marten's exactly: the same function
with the same source, the same parameters in the same order, and the same rows. The names of the API are the JVM's.

```java
try (DocumentSession session = store.lightweightSession()) {
    session.getEvents().startStream(Trip.class, tripId, new TripStarted("ann", 3), new TripLeg(5));
    session.store(invoice);
    session.saveChanges();            // one round trip: the events first, then the document
}

try (QuerySession session = store.querySession()) {
    List<EventEnvelope<?>> events = session.getEvents().fetchStream(tripId);
    Trip trip = session.getEvents().aggregateStream(Trip.class, tripId);
}
```

Kotlin has the same calls, `session.events`, and the reified `startStream<Trip>(tripId, …)` and
`aggregateStream<Trip>(tripId)`.

**Scope.** This page grows with the slice. Built so far: starting a stream, appending, reading a whole stream,
live aggregation, inline single-stream snapshots, `fetchForWriting` and `fetchForExclusiveWriting` for live and
inline aggregates, and the command pipeline on these statements, for Guid stream ids and for string keys. That is
the slice (#8). The whole append contract (#43) is being added in pushes; so far the appends that name a version or
a lock ([below](#appends-that-name-a-version-or-a-lock)), the guard on what is handed over as an event, the guards
on a stream's identity and type, the read failures, stream ids of the application's own type, and event
[metadata](#metadata), [event type names](#event-type-names) and the
[indexes on the event tables](#indexes-on-the-event-tables), the [tombstones](#tombstones) of a failed save, and
the [`Quick` append mode](#the-quick-append-mode) with the exclusive lock on concurrent appends.
The spike is retired (#43, [below](#the-command-pipeline)). The reads (#44) are
[a stream within its bounds, a stream's state and one event by its id](#reads), the same
[in a batch](#in-a-batch), the [stream query plans](#query-plans) and
[a query over the events of every stream](#a-query-over-the-events-of-every-stream) by a criteria object. Aggregation
(#46): [live aggregation within bounds, onto a state and to the last known
aggregate](#live-aggregation), aggregates whose id is a
[strong-typed id](#an-aggregate-with-a-strong-typed-id), [the handlers of an
aggregation](#handlers-the-wrapper-the-session-and-asynchronous-code), [which method an event
reaches](#which-method-an-event-reaches) and [what an ending event does](#an-ending-event). The nodes after them own
the rest: archiving, async projections, natural keys. What a [tenant](#conjoined-tenancy) of a session changes
is one section (#49). The
fetches (#48): [for writing](#fetch-for-writing), [several streams at once and in a
batch](#several-streams-and-a-batch), [with a lambda](#with-a-lambda), and [the latest
aggregate](#the-latest-aggregate) with and without what the session has pending. Inline projections beyond a single
stream (#50) have a page of their own, [`PROJECTIONS.md`](PROJECTIONS.md), and so have tags and dynamic consistency
boundaries (#51), [`DCB.md`](DCB.md).

## Configuration

```java
StoreOptions.builder(dataSource)
    .events(events -> events
        .streamIdentity(StreamIdentity.AS_STRING)      // AS_GUID by default
        .addEventType(TripStarted.class)               // or addEventTypes(collection)
        .mapEventType(TripEnded.class, "trip_closed")  // another alias than the class's own
        .enableAllMetadata()                           // correlation id, causation id, headers, user name: off by default
        .enableEventTypeIndex(true)                    // and enableUniqueIndexOnEventId, ignoreIndex
        .appendMode(EventAppendMode.QUICK)             // QUICK_WITH_SERVER_TIMESTAMPS by default
        .useExclusiveLockOnConcurrentAppends(true)     // off by default
        .clock(clock))                                 // where event timestamps come from; the system's UTC clock by default
    .projections(projections -> projections
        .add(new TripProjection(), ProjectionLifecycle.LIVE))
    .buildStore();
```

- **Event types.** An event is any object. Its class is registered at its first append; `addEventType` registers it
  up front, which a store needs for a type it only reads (an event another service or runtime appended). A sealed
  type registers what it permits. The alias (the `type` column) is the cross-runtime key
  ([the event model](../core/EVENT_MODEL.md)): the class's short name in snake case (`TripStarted` is
  `trip_started`), `@EventTypeName`, or `mapEventType`; the naming styles and the other mapping calls are under
  [event type names](#event-type-names).
- **Metadata** (the correlation id, the causation id, the headers and the user name of an event) is off by default,
  each a setting of its own ([metadata](#metadata)). The two optional indexes and `ignoreIndex` are under
  [indexes on the event tables](#indexes-on-the-event-tables).
- **The clock** is `java.time.Clock`. Marten's default append mode, `QuickWithServerTimestamps`, takes each event's
  timestamp from the store's `TimeProvider`; this is its twin, and the JVM's default too.
- **The append mode** is `QUICK_WITH_SERVER_TIMESTAMPS` or `QUICK` ([below](#the-quick-append-mode)); `RICH` is
  refused when the options are built (the owner's scope decisions: no rich append).
  **`useExclusiveLockOnConcurrentAppends(true)`** makes an append take `for update` on its stream's row where the
  default is `for no key update` ([below](#the-exclusive-lock-on-concurrent-appends)). Both are Marten's settings,
  and a .NET store on the same schema must hold the same values, because both are in the append function.
- **`useMandatoryStreamTypeDeclaration(true)`** (off by default, as in Marten) asks every new stream for its
  stream type ([below](#a-store-that-asks-every-stream-for-its-type)).
- **Projections.** `add(projection, LIVE)` registers a `SingleStreamProjection` with an explicit `evolve`, the path
  every language has: plain `javac`, no annotation processor. The aggregate type is read from the projection's
  first type argument, or named with `add(aggregateType, projection, LIVE)`. An aggregate with conventional
  `create` / `apply` methods needs no registration: its evolver is the one the KSP processor generated
  (`jasperfx-ksp`, Kotlin). `liveStreamAggregation(type)` names such a type so that the store knows it as an
  aggregate type. `add(projection, INLINE)` and `snapshot(type, SnapshotLifecycle.INLINE)` keep the aggregate as a
  document ([inline snapshots](#inline-snapshots)); the asynchronous lifecycle is refused until the daemon is built.

## The calls

`session.events` is a `QueryEventStore` on a query session and an `EventStoreOperations` on a document session
(`net.jasperfx.marten.events`).

| JVM | Marten |
|---|---|
| `startStream(aggregateType, id, events…)` | `StartStream<T>(Guid, …)`, `StartStream(Type, Guid, …)` |
| `startStream(aggregateType, key, events…)` | `StartStream<T>(string, …)`, `StartStream(Type, string, …)` |
| `startStream(id, events…)`, `startStream(key, events…)` | `StartStream(Guid, …)`, `StartStream(string, …)` |
| `startNewStream(aggregateType, events…)` | `StartStream<T>(…)`, `StartStream(Type, …)`: the store makes the id |
| `append(id, events…)`, `append(key, events…)` | `Append(Guid, …)`, `Append(string, …)` |
| `appendExpectingVersion(id \| key, expectedVersion, events…)` | `Append(Guid \| string, long expectedVersion, …)`: a name of its own ([why](#appends-that-name-a-version-or-a-lock)) |
| `appendOptimistic(id \| key, events…)` | `AppendOptimistic(Guid \| string, …)` |
| `appendExclusive(id \| key, events…)` | `AppendExclusive(Guid \| string, …)` |
| `fetchStream(id \| key)`, `fetchStream(id \| key, version)`, `fetchStream(id \| key, version, timestamp, fromVersion)` | `FetchStreamAsync(Guid \| string, long version = 0, DateTimeOffset? timestamp = null, long fromVersion = 0)` ([reads](#reads)). The id may be a value of a declared stream id type ([reads](#a-read-by-a-declared-stream-id-type)) |
| `fetchStreamState(id \| key)` | `FetchStreamStateAsync(Guid \| string)`; the id may be a value of a declared stream id type |
| `load(eventId)`, `load(eventType, eventId)` | `LoadAsync(Guid)`, `LoadAsync<T>(Guid)` |
| `queryEvents(EventQuery)` | `QueryEventsAsync(EventQuery)` (JasperFx's `IReadOnlyEventStore`; [a query over the events of every stream](#a-query-over-the-events-of-every-stream)) |
| `batch.events`: `load(eventId)`, `fetchStreamState(id \| key)`, `fetchStream(id \| key[, version[, timestamp, fromVersion]])` | `IBatchedQuery.Events`: `Load`, `FetchStreamState`, `FetchStream` ([in a batch](#in-a-batch)) |
| `session.queryByPlan(plan)`, `batch.queryByPlan(plan)`, `FetchStreamPlan`, `FetchStreamStatePlan` | `QueryByPlanAsync`, `IBatchedQuery.QueryByPlan`, `FetchStreamPlan`, `FetchStreamStatePlan` ([query plans](#query-plans)) |
| `aggregateStream(aggregateType, id \| key)`, `aggregateStream(aggregateType, id \| key, version)`, `aggregateStream(aggregateType, id \| key, version, timestamp, state, fromVersion)` | `AggregateStreamAsync<T>(Guid \| string, long version = 0, DateTimeOffset? timestamp = null, T? state = null, long fromVersion = 0)` ([live aggregation](#live-aggregation)); the id may be a value of a declared stream id type |
| `aggregateStreamToLastKnown(aggregateType, id \| key)`, `aggregateStreamToLastKnown(aggregateType, id \| key, version, timestamp)` | `AggregateStreamToLastKnownAsync<T>(Guid \| string, long version = 0, DateTimeOffset? timestamp = null)`; the id may be a value of a declared stream id type |
| `fetchForWriting(aggregateType, id \| key)`, the same with an expected version | `FetchForWriting<T>(Guid \| string)`, `FetchForWriting<T>(…, long)` ([fetch for writing](#fetch-for-writing)) |
| `fetchForExclusiveWriting(aggregateType, id \| key)` | `FetchForExclusiveWriting<T>(Guid \| string)` |
| `fetchManyForWriting(aggregateType, ids)` | `FetchManyForWriting<T>(IReadOnlyList<Guid \| string>)` ([several streams](#several-streams-and-a-batch)) |
| `fetchLatest(aggregateType, id \| key)` | `FetchLatest<T>(Guid \| string)` ([the latest aggregate](#the-latest-aggregate)) |
| `projectLatest(aggregateType, id \| key)`, `projectLatestForCommit(aggregateType, id \| key)` | `ProjectLatest<T>`, `ProjectLatestForCommit<T>` |
| `writeToAggregate(aggregateType, id \| key[, expectedVersion], stream -> …)`, `writeExclusivelyToAggregate(aggregateType, id \| key, stream -> …)` | `WriteToAggregate<T>`, `WriteExclusivelyToAggregate<T>` ([with a lambda](#with-a-lambda)) |
| `batch.events`: `fetchForWriting` with and without an expected version, `fetchForExclusiveWriting`, `fetchLatest` | `IBatchedQuery.Events`: `FetchForWriting<T>`, `FetchForExclusiveWriting<T>`, `FetchLatest<T>` |

- **Every call that takes events comes twice:** with the events one by one, and with a collection
  (`Iterable`). Java and Kotlin pick the collection form for a `List`; a collection handed to the first form would
  be one event.
- **Each write call returns the `StreamAction`** (`net.jasperfx.events`), which holds the events. After the save
  each event has its version, its sequence and its timestamp.
- **`startNewStream`** is Marten's `StartStream<T>(params object[] events)`. It has a name of its own because, on
  the JVM, a first event that is a `UUID` or a `String` would otherwise pick the overload that takes an id. The id
  is a sequential Guid (`SequentialGuid`, as Marten's `StreamIdGenerator`), or a random Guid as text for a store
  with string keys, as in Marten.
- **A stream id of the application's own type** (`OrderId`) is taken by the calls that write, once the type is
  declared ([below](#a-stream-id-of-the-applications-own-type)).
- **`fetchStream`** reads a stream, whole or within Marten's three bounds, **`fetchStreamState`** the stream's row
  and **`load`** one event by its id ([reads](#reads)), alone, as items of a batch or through a query plan.
  **`queryEvents`** pages through the events of every stream that an `EventQuery` matches
  ([below](#a-query-over-the-events-of-every-stream)).
- **An event the application wrapped itself** (`Event.of(data)`, with its own id, timestamp or headers) is taken as
  it is, as in Marten's `BuildEvent`.

### What is refused at the call

| Call | Refusal |
|---|---|
| a call with a `UUID` on a store with string keys, or with a key on a store with Guid ids | `IllegalStateException` (Marten: `InvalidOperationException`) |
| a start or an append with the empty `UUID`, or an empty key | `IllegalArgumentException` (Marten: `ArgumentOutOfRangeException`) |
| a start with no event | `EmptyEventStreamException` |
| a start that names no aggregate type, in a store with `useMandatoryStreamTypeDeclaration` | `StreamTypeMissingException` (`net.jasperfx.marten.events`, Marten's); nothing is queued |
| an event that is a `Number`, a `String`, a `UUID`, a `Boolean`, a `Character` or a collection (an `Iterable`, a `Map`, an array), on every call that takes events and through a handle | `IllegalArgumentException`, naming the value's class and what was probably meant, never the value ([the guard](#what-is-handed-over-as-an-event)) |
| `appendExpectingVersion` with a version lower than the number of events the session has for the stream | `IllegalArgumentException` (Marten: `ArgumentOutOfRangeException`), with Marten's message; nothing of the call stays in the session |
| `appendOptimistic` or `appendExclusive` to a stream that is not stored | `NonExistentStreamException` (`net.jasperfx.events`), with the id; nothing is queued |
| `appendExclusive` that waited for the stream's row longer than the session's command timeout | `StreamLockedException`; nothing is queued |
| a write on a query session, or on a closed one | as every session write |
| a start or an append from a before-save listener, also through a handle | `IllegalStateException`: the save's events are prepared before its listeners run ([where the JVM differs](#where-the-jvm-differs-from-marten-1070)) |

An append with no event is taken, as in Marten, and writes nothing.

## The save

`saveChanges()` writes the session's streams with its documents, in one composite and one round trip:

1. **When two or more streams have events,** Marten's lock statement first (marten#6083), so that two sessions
   appending to the same streams in opposite orders wait for each other and neither deadlocks:
   `select 1 from <schema>.mt_streams where id = any(?) order by id for no key update`.
2. **One statement per stream that has events,** in the order the session saw the streams, for a start and for an
   append alike:
   `select <schema>.mt_quick_append_events(?, ?::varchar, ?::varchar, ?, ?::varchar[], ?::varchar[], ?::jsonb[], null::bytea[], [metadata,] ?::timestamptz[], <expected version>)`.
3. **Then the session's other operations,** in the order the session's foreign keys give them
   ([Indexes](INDEXES.md)). Marten writes a save's events first too.

Two appends to one stream in one session are one `StreamAction` and one statement, as in Marten (a start is always
its own).

**The events are written as they are when the composite is built,** after the save's inline projections and its
before-save listeners have run (#50): what either changed in an event's data is what `mt_events.data` holds, as in
Marten 10.7.0 (measured with an event projection's enrichment). The save's metadata and timestamps are set before.

### What the statement binds

| Parameter | Value |
|---|---|
| `stream` | the `UUID`, or the key (`::varchar`) |
| `stream_type` | the aggregate type's alias (`QuestParty` is `quest_party`: the class's short name as a table alias, as Marten's), or null for a start with no aggregate type and for an append |
| `tenantid` | the session's tenant |
| `event_ids` | each event's id: a random `UUID` unless the application set one |
| `event_types` | each event's alias |
| `dotnet_types` | each event's Java class name (see "Where the JVM differs") |
| `bodies` | each event's data as the store's serializer writes it ([JSON](JSON.md)) |
| `bdatas` | null: binary serialization is a later phase. Marten sends an array of nulls; the rows are the same |
| `causation_ids`, `correlation_ids`, `headers`, `user_names` | only for the metadata the store keeps, in this order, which is Marten's: the session's ids and headers, or what the application set on the event. An event with no header is a SQL null in the array |
| `timestamps` | each event's timestamp: the store's clock at the save, once for all the events of the stream, unless the application set one. Cut to microseconds as Npgsql cuts a `DateTimeOffset`, through `NpgsqlMoments`. A time outside the years 1 to 9999, which .NET cannot hold, is refused |
| `expected_version` | 0 for a start, so that a stream that exists refuses it; null for an append |

The function answers `[the stream's version, seq_1 … seq_n]`. The last event takes the stream's version and the
others count down from it, as in Marten's `PostprocessAsync`; each takes its sequence.

**Nothing a stream or an event carries is spliced into SQL** (#1): the stream key, the tenant id, the aliases and
the class names are bound parameters, and the function's and tables' names go through `DbObjectName`.

### The `Quick` append mode

`events.appendMode(EventAppendMode.QUICK)` is Marten's `Events.AppendMode = EventAppendMode.Quick`. It changes
three things, each as Marten 10.7.0 has it:

| | `QUICK_WITH_SERVER_TIMESTAMPS` (the default) | `QUICK` |
|---|---|---|
| `mt_quick_append_events` | takes `timestamps timestamp with time zone[]` and writes `timestamps[index]` | has no such parameter and writes `now()` |
| A start (`startStream`, `startNewStream`) | one call of the function, `expected_version` 0 | the stream's row, then one insert per event (below) |
| An append, and a handle's events | one call of the function | one call of the function, with no timestamps |
| An event's timestamp | the store's clock, or what the application set | for a start the store's clock, or what the application set; for an append the server's `now()`, whatever the application set |

A start under `Quick` is Marten's routing (`QuickEventAppender`: an action of the type `Start` takes a dedicated
stream insert), two kinds of statement in the same composite and round trip as everything else:

```sql
insert into <schema>.mt_streams (id, type, version, tenant_id) values (?, ?, ?, ?);
insert into <schema>.mt_events (data, type, mt_dotnet_type, bdata, id, stream_id, version, timestamp, tenant_id,
                                [causation_id,] [correlation_id,] [headers,] [user_name,] seq_id)
values (?::jsonb, ?, ?, null, ?, ?, ?, ?::timestamptz, ?, […,] nextval('<schema>.mt_events_sequence'))
returning seq_id;   -- once per event
```

- **Only an action that is a start takes this route.** A plain `append` to a stream that is not stored is an
  append: the function inserts the stream's row.
- **Each insert hands its sequence back** (marten#5454), so the events of a start know their numbers as after a
  call of the function, and a save that fails behind a start whose answers were read gets its
  [tombstones](#tombstones).
- **A start of a stored stream is refused by the streams' key** (23505 on `mt_streams`), where the default mode's
  is refused by the function (`MT003`). Both are `ExistingStreamIdCollisionException`, and neither draws a
  sequence: the stream's row is inserted ahead of its events.
- **The metadata columns** are written by the insert as the function writes them: the session's values, or the
  event's own, and SQL NULL for an event with no headers.
- **The timestamp of an append is the server's.** An application that sets one on an event (`Event.atTimestamp`,
  `buildEvent`) keeps it on a start and loses it on an append, as in Marten, whose compliance fixture says so
  (`SupportsEventTimestampOverrides => AppendMode != Quick`). The value is `now()`, the start of the transaction,
  so the events of one save's appends share it; it is a `timestamptz`, so the session's time zone does not move it
  (marten#6418).
- **The mode is in the function's parameters,** so changing it on a schema that has the function is a
  [migration](STORE_OPTIONS.md): the function is replaced, and no column or row changes. A .NET store on the same
  schema needs the same mode, or each store's migration replaces the other's function.

### The exclusive lock on concurrent appends

`events.useExclusiveLockOnConcurrentAppends(true)` is Marten's `Events.UseExclusiveLockOnConcurrentAppends`. It is
used in two places, Marten's two: the append function locks its stream's row `for update` where the default is
`for no key update`, and so does the lock statement of a save with two or more streams. Under either lock two
appends to one stream wait for each other; the exclusive lock also conflicts with the key-share lock a foreign key
from `mt_events` takes, so an insert into a stream's events waits for an append in flight. The setting is in the
function's body, so turning it on or off on a schema that has the function is a migration that replaces the
function (weasel's diff reads the body).

### What a save refuses

| Refusal | Exception |
|---|---|
| a start of a stream that is stored (the function's `MT003`, or the streams' key when two starts race) | `ExistingStreamIdCollisionException` (`net.jasperfx.events`), with the id and the aggregate type |
| two appends that could not see each other (the key of `mt_events` on the stream and the version) | `EventStreamUnexpectedMaxEventIdException`, a `ConcurrencyException` |
| an append to a stream that is archived (the function's `MT001`) | `ArchivedStreamException` (`net.jasperfx.events`), with the id; not a `ConcurrencyException`, as in JasperFx |
| a plain append that would start its stream with no stream type, in a store with `useMandatoryStreamTypeDeclaration` | `MandatoryStreamTypeAppendException` (`net.jasperfx.marten.events`), a `NonExistentStreamException` |

All are Marten's, from the same conditions (`QuickAppendEventsOperationBase.TryTransform` and its
`PostprocessAsync`, `EventStreamUnexpectedMaxEventIdExceptionTransform`). **A start is the action's type and nothing else,** as in
Marten: an append that expects version 0 (`appendExpectingVersion(id, 3, three events)`) of a stream that is stored
is `EventStreamUnexpectedMaxEventIdException`, not a collision (Marten's `ScenarioAggregateAndRepository.CanGuardVersion`).
Until #43 the JVM took any action whose first event is version 1 for a start there, which no call of #8 could
reach with a stored stream. `ConcurrencyException` is now in `jasperfx`
(`net.jasperfx.ConcurrencyException`), where JasperFx has it, so that the event exceptions and the document ones
derive from one type; it was in `weasel`. `weasel` had a class of its own called
`EventStreamUnexpectedMaxEventIdException` for the spike-era event operations: it is gone, and so are those
operations (#43), so a catch or an assertion names one class.

pgJDBC does not say which statement of a composite failed, so an error is given to the operation that the
server's message singles out: the function names the stream, and, when two operations of one save are on one stream
(an append to it and a start of it), the version it was given, which only one of them sent. Marten is told the
statement by Npgsql and gives the error to the same operation.

**An archived stream.** The append function checks the version it was given before it looks at the archive, so a
plain append and an append that names the stream's version get `ArchivedStreamException`, an append that names
another version `EventStreamUnexpectedMaxEventIdException`, and a start of the archived id
`ExistingStreamIdCollisionException`, as for any stored stream. The function is Marten's, so Marten gives the same
three. Archiving and
reopening a stream are a later node's; until then a stream is archived by a .NET store on the same schema
(`EventLockedAppendInteropTests` has Marten archive one and the JVM's appends refused). The same translation will
be needed where the JVM writes the `Archived` event itself: that event, like the tombstone, is a JasperFx type
with a .NET name of its own, so its row's `mt_dotnet_type` is Marten's literal and not a Java class name.

### A store that asks every stream for its type

`events.useMandatoryStreamTypeDeclaration(true)` is Marten's `Events.UseMandatoryStreamTypeDeclaration`, with its
two refusals:

- **A start with no aggregate type is refused at the call** (`StreamTypeMissingException`): `startStream(id, …)`
  and `startStream(key, …)`. The typed starts and `startNewStream(type, …)` are taken.
- **A plain append that would start its stream is refused by the save** (`MandatoryStreamTypeAppendException`,
  marten#6325). An append does not know whether its stream is stored; the function answers with the versions it
  gave, and an append whose first event is version 1 started the stream. The exception is a
  `NonExistentStreamException`, so one catch sees it and the refusals of `appendOptimistic` and `appendExclusive`;
  its message says what happened and names neither of those calls. **An append that declares its stream type
  starts the stream:** `append(id, events).aggregateType(type)` before the save, as Marten's
  `StreamAction.AggregateType`.

The second refusal comes after the function ran, so the stream's row and the events are rolled back and the
sequence numbers the function drew are not. The store refused on reading the function's answer, so the session
knows the numbers, and **a [tombstone](#tombstones) fills each,** as on Marten 10.7.0
(`MandatoryStreamTypeBehaviorTests.the_refused_append_leaves_no_gap_in_the_sequence`).

**A refused save writes nothing and keeps the session's streams,** as it keeps the session's documents: the next
`saveChanges()` sends them again, each once, and `ejectAllPendingChanges()` drops them.
`pendingChanges.streams()` lists them, and a commit's `ChangeSet.streams()` is what a listener is told.

### Tombstones

A sequence is not transactional. A save that drew sequence numbers for its events and then failed has rolled the
events back and kept the numbers, and a reader that walks `mt_events` by `seq_id` (an async daemon's high-water
mark) waits at each hole until it gives up on it. So for every number a failed save is **known** to have drawn, the
store writes a tombstone, as Marten does (`EventGraph.TryCreateTombstoneBatch`, marten#5454):

| | The row, Marten 10.7.0's, column by column (`EventTombstoneInteropTests`) |
|---|---|
| `mt_events` | `seq_id` the number the failed event drew; `version` the same number (not the version the event would have had: "to avoid clashes on the id/version constraint"); `stream_id` the tombstone stream; `type` `tombstone`; `mt_dotnet_type` `JasperFx.Events.Tombstone, JasperFx.Events`; `data` `{}`; `timestamp` `-infinity` (nobody sets a tombstone's time, and Npgsql sends .NET's first instant so); `tenant_id` the session's; `id` a sequential Guid; the metadata columns NULL whatever the session holds; `is_archived` false |
| `mt_streams` | one row for the tombstone stream: `version` 0 however many tombstones it holds, `type` NULL, `tenant_id` the session's |

- **The tombstone stream** is one per store under Guid ids, under an id picked when the store is built (JasperFx's
  `Tombstone.StreamId` is one per .NET process), and `mt_tombstone` for every store under string keys.
- **The names are .NET's, not the JVM's.** `Tombstone` (`net.jasperfx.events`) is a JasperFx type both runtimes
  have, so its row equals Marten's whole: the alias is `tombstone` (under `FULL_TYPE_NAME` the .NET type's full
  name, `JasperFx.Events.Tombstone`), and `mt_dotnet_type` is Marten's literal where every other event holds a Java
  class name. The same rule will hold for `Archived` on the archiving node. A store registers the type when it
  first writes or reads one, not when it is built.
- **Read as a tombstone by either runtime.** A store that never wrote one has no mapping for the alias, and reads
  the row by its stored .NET name: a type name that ends in `.Tombstone` is the tombstone, Marten's rule
  (`EventGraph.LoadEventType`), which also reads the names older Martens wrote
  (`Marten.Events.Operations.Tombstone, Marten`). The `-infinity` timestamp is read as .NET reads it,
  0001-01-01T00:00Z. A .NET process that has had no failed save reads a JVM-written tombstone stream as
  `JasperFx.Events.Tombstone` events, and the JVM Marten's (`EventTombstoneInteropTests`).
- **Which failed saves.** Every one that read the answer of the statement that drew its numbers, whatever failed
  behind it: an insert of a stored id, an update of a missing document, a version or revision check (all decided by
  the affected-row count), a queued operation that refuses its own answer, the refusal of an untyped append by a store
  that asks every stream for its type, a failure on a later page of a paged save, a failed `COMMIT`, a participant,
  **and a later statement of the same round trip that the server refuses** (#54, [below](#a-refusal-behind-the-append)).
  The events keep the numbers afterwards, as in Marten; the session's next save clears them before it sends anything,
  so no number is written twice.
- **In the background, never awaited** (marten#5688). The failed save's caller gets its exception at once. The
  write runs on a virtual thread of its own (`marten-tombstones`), on a connection and in a transaction of its
  own: the tombstone stream's row and all the tombstones in one composite, one round trip. A save that failed
  inside a transaction somebody else still holds (a caller-owned transaction) does not wait on that transaction;
  its tombstones land once the transaction ends. The write itself waits behind that transaction's uncommitted
  rows, each attempt for the command timeout at most, so a transaction held open longer than the four attempts
  last loses its tombstones, and the observer is told *(inferred from the statement and the timer; the test ends
  the transaction at once)*.
- **Attempted four times,** as JasperFx's `RetryBlock` attempts it: once, then after 50, 100 and 250 milliseconds.
  A write that fails for good leaves the hole, fails nothing else and is told to the store's observer
  (`StoreObserver.tombstoneWriteFailed(count, failure)`).
- **`DocumentStore.close()` waits for the writes in flight** (marten#6453 is the bug not copied: Marten's disposal
  can end with tombstones still queued). It waits with the HiLo prefetches, all together for at most the command
  timeout, then interrupts what is left, so it returns within twice that with no thread of the store's running.
  The store does not own its data source, so the application closes the store first. A store that is closed
  writes no tombstone for a save that fails afterwards: the hole stays, and the observer is told.
- **The cleaners wait too.** `deleteAllEventData()`, `completelyRemoveAll()` and `deleteAllDocuments()` wait for
  the writes in flight before they empty the tables and restart the sequence, so no tombstone lands on a number
  about to be handed out again (Marten's first two; the third because the JVM's empties the event tables as well).
- **Never a guessed number.** A number the save never read stays unfilled, and the observer is told
  (`StoreObserver.eventSequencesUnfilled(events, sqlState)`): how many events of the save may have drawn a number,
  and the SQLSTATE, never data. A refusal by the append function itself that comes ahead of its draws (another
  version than expected, an archived stream, a start of a stored stream) tells nothing for that stream or the ones
  behind it, because nothing was drawn. [What still leaves a gap](#what-still-leaves-a-gap) is listed below.

#### A refusal behind the append

Another stream's append refused by the function, a start of a stored stream, a unique index, a foreign key, queued SQL,
a deadlock, a statement that runs out of time: the server has answered the append by then and refuses a statement behind
it. pgJDBC hands over no answer of a round trip that failed (`PreparedStatement.execute()` throws and drops the results
it had), so the store of #43 did not know the numbers and left a gap. **The owner's decision on #54 (2026-12-27): keep the
answers through a result handler of weasel's own, and only where a statement stands behind the save's first append.** The
measurements behind it are [spike 6](../spikes/06-unknown-sequences/FINDINGS.md).

- **The rule** (`SequenceAnswers`): a page takes the handler when a statement stands behind its first one that draws
  sequence numbers, which is a call of `mt_quick_append_events` or, for a start under the `Quick` mode, the insert of an
  event. A save that appends to one stream and writes nothing else never does: it is sent as it was, with the same
  messages and the same bytes (measured against the commit before: 353 bytes for one event and 1,298 for ten).
  **A later page does not matter:** a page's answers are read before the next page is sent, so what fails there finds the
  numbers known.
- **The handler** (`AnswerKeeper` in `weasel`, not an API) calls pgJDBC's own `QueryExecutor` with the driver's statement
  cache, and gives it a handler that keeps each answer as it arrives. The bytes sent are the same as the ordinary path's
  for every kind of value and every setting of the driver it is used under (`AnswerKeeperTests` compares them), and so are
  the command timeout, the server-prepared statements, the answers each operation reads and the exception the caller sees.
- **When it cannot, the save takes the ordinary path,** decided before anything is sent: a connection that does not
  unwrap to pgJDBC's (HikariCP's and Spring's proxies do), a driver whose internal classes are not the ones weasel was
  built against (any `LinkageError`), `binaryTransfer` forced or a negative `prepareThreshold`, a value of a type the
  store does not bind itself. A connection that does not unwrap, or a driver that does not link, is remembered for the
  store. Such a save works as before; only a refusal behind its append leaves the gap.
- **A tool that watches JDBC statements does not see such a page.** A wrapper in the style of p6spy or datasource-proxy
  that does unwrap reports the statements prepared through it, and this one is not. Use the store's own reports, which
  cover every page: `StoreObserver.executing(sql)` and the store's SQL log. The server's log and `pg_stat_statements`
  see no difference.

#### What still leaves a gap

- A connection or a driver the handler cannot be used on (above).
- **An attempt the retry rules replaced.** A save that fails on one attempt and succeeds on the next leaves the first
  attempt's numbers unfilled, as Marten does *(read, for Marten)*. The observer is told, once for each such attempt, when
  the save has ended.
- **An append refused inside its own statement after it drew:** two plain appends that could not see each other, 23505 on
  the stream-and-version key. The number is in no answer, on either runtime.
- A connection that died before the answers arrived.
- A save that succeeded inside a transaction somebody else then rolls back: neither runtime knows of it, and no observer
  is told.

## Appends that name a version or a lock

Three more ways to append (#43), each Marten's, for Guid ids and for string keys, with the events one by one or as a
collection. Each returns the `StreamAction`, whose `expectedVersionOnServer()` is the version the save will ask the
stream to be at.

| Call | What it reads | What the save checks |
|---|---|---|
| `appendExpectingVersion(stream, expectedVersion, events…)` | nothing | the stream is at `expectedVersion` less the events the session has for it |
| `appendOptimistic(stream, events…)` | the stream's version, in one round trip | the stream is still at the version read |
| `appendExclusive(stream, events…)` | the stream's version ` for update`, in one round trip, in a transaction the session keeps | the same, and no other writer can have moved it |

- **`expectedVersion` is the version the stream is to be at after the append,** as in Marten: an append of one
  event to a stream at version 2 names 3. The version sent to `mt_quick_append_events` is that less the events of
  the stream's action (JasperFx's `expecting`), so a second `appendExpectingVersion` to one stream in one session
  counts both calls' events. A version lower than the number of events (the session's for the stream and
  the call's) is refused at the call with `IllegalArgumentException`, **before the events join the session's
  action: a refused call leaves the session exactly as it was,** and a later save writes nothing of it. This is a
  difference from Marten 10.7.0 ([below](#where-the-jvm-differs)); for a call both runtimes accept the version
  sent is the same.
- **A mismatch fails the save** with `EventStreamUnexpectedMaxEventIdException` (the function's own
  version check, `MT003`), and the save writes nothing. With the default append mode a version of 1 for a stream that is
  not stored starts the stream, as in Marten: the function reads a missing stream as version 0.
- **`appendOptimistic` and `appendExclusive` need the stream to be stored.** A stream that is not (version 0) is
  `NonExistentStreamException`, Marten's, at the call. The read is Marten's version statement, bound by the
  session's tenant.
- **`appendExclusive` holds a connection,** exactly as an exclusive fetch does ([below](#the-exclusive-fetch),
  [Sessions](SESSIONS.md)): the row is locked from the call until `saveChanges()` or `close()`, also at read
  committed; another writer's plain append waits for the row; a second exclusive append or exclusive fetch waits for
  at most its command timeout and is then refused with `StreamLockedException`, and its connection goes back clean.
  A plain append whose save times out behind the lock is weasel's `CommandException`, the twin of Marten's
  `MartenCommandException`.
- **A plain `append` after `appendExclusive` or `appendOptimistic` to the same stream** joins the same action and
  keeps its expected version (Marten's `Bug_2143`).

**Why the first has a name of its own.** Marten's is an overload of `Append`. On the JVM an overload
`append(stream, expectedVersion: Long, vararg events)` beside `append(stream, vararg events)` binds some calls to the
wrong one: in Kotlin, which does not widen an `Int` to a `Long`, `append(id, version, event)` with an `Int` variable,
an `Int` member read from Java, an `Int` expression or a `Short` compiles, runs the plain append and stores the number
as an event; in Java every such call with the events one by one is refused as ambiguous. Measured with a throwaway
of both shapes (86 call shapes with the shared name, 43 with a name of its own): under `appendExpectingVersion` no
shape binds to another method, the Kotlin `Int` shapes do not compile, and every Java shape (an `int`, an `Integer`,
a `long`, a `Long`, a literal) compiles and binds as meant. `startNewStream` has its own name for the same class of
reason.

### What is handed over as an event

An event is an object of the application's own. A `java.lang.Number`, a `String`, a `UUID`, a `Boolean` or a
`Character` handed over as one is refused with `IllegalArgumentException` at the call, on every call that takes
events (`startStream`, `startNewStream`, `append`, `appendExpectingVersion`, `appendOptimistic`, `appendExclusive`,
a handle's `appendOne` and `appendMany`), and also when it is the data of an `Event` the application wrapped itself.
The check is `EventRegistry.assertEventData` in `jasperfx`. The message names the value's class and what was
probably meant (a version or an id in the wrong place), never the value. No event type is registered for a refused
value, and nothing is queued.

**A collection is refused the same way:** a value among the events that is an `Iterable`, a `Map` or an array
("An event cannot be a collection: pass the events one by one, or use the call that takes a collection of
events"). `append(id, event, listOf(event2))` compiles in Kotlin and in Java, binds to the call that takes the
events one by one, and would store the list as one event; so would a Kotlin array that is not spread. The calls
that take a collection of events are unchanged: they unpack it first, so the check sees each event and never the
collection, and a collection inside a collection is refused. **Marten 10.7.0 stores the collection as one event**
(measured in all three append modes, on `StartStream` and `Append`): a `List<object>`, a `List<T>`, an `object[]`,
a `T[]`, a `Dictionary<string, object>` or a `HashSet<object>` among the events becomes one row of `mt_events`
whose `type` is `List<object>`, `object_[]`, `ev_[]`, … and whose `data` is the JSON array or object, and
`FetchStreamAsync` reads it back as that collection. The JVM refuses where Marten stores, by the lead's call.
Filed upstream as JasperFx/marten#6456.

### A stream id of the application's own type

```java
record OrderId(UUID value) {}

StoreOptions.builder(dataSource)
    .events(events -> events.streamIdType(OrderId.class))
    .buildStore();

session.getEvents().startStream(Order.class, new OrderId(id), new OrderPlaced(…));
session.getEvents().append(new OrderId(id), new OrderShipped(…));
```

`startStream`, `append`, `appendExpectingVersion`, `appendOptimistic` and `appendExclusive` each take the stream id
as a value of **a declared stream id type**: a type wrapping exactly one `UUID` (in a store whose streams are named
by a Guid) or one `String`, by the document id rule (a record with one component, or a class with one field; a
Kotlin `@JvmInline value class` is one). The stream is the one the wrapped value names: the rows are those of the
same call with the value itself (`WrappedStreamIdTests`, a row comparison), and a wrapper gets its value's refusals
(the empty `UUID`, the empty key). A `UUID` or a `String` held in a variable of a wider type is taken as what it
is. This is the JVM's form of Marten's strong-typed stream ids, and of the "one generic id parameter" the owner
accepted for the port.

**Only a declared type is taken, and nothing is scanned.** The reason is measured (kotlinc 2.5.0, javac 25, a stub
of these overloads): once a call takes a stream id of any type, **a call that leaves the stream id out compiles**,
in Kotlin and in Java, and its first event stands where the id is expected:

| The call | What it binds to |
|---|---|
| `append(event, event2)` | `append(streamId = event, event2)` |
| `append(event)` | `append(streamId = event)` with no events |
| `append(listOf(event))` | `append(streamId = the list)` with no events |
| `startStream(Order.class, event)` | the typed start, `streamId = event`, no events |
| `startStream(Order.class, event, event2)` | the typed start, `streamId = event`, `event2` |
| `startStream(event, event2)` | the untyped start, `streamId = event`, `event2` |

By the document id rule alone, an event that is a record or a value class over one `UUID` or one `String`
(`OrderShipped(orderId)`) is a valid wrapper: `append(OrderShipped(orderId), other)` would write `other` to the
stream the event's member names and lose the event, with no error. So the store takes a type as a stream id only
when it was told so:

- **A value of any other type where the stream id is expected is refused at the call** (`IllegalArgumentException`),
  with nothing queued: "A com.example.OrderShipped was given where the stream id is expected. The stream id is
  probably missing from this call: it comes first, and the events follow it. If … is the type of a stream id,
  declare it where the store is configured, with events.streamIdType(...)". The message names the argument's type,
  never its value.
- **Checked when the store is built** (`IllegalArgumentException`): a declared type that wraps no single value,
  one that wraps anything but the store's kind of stream identity (a `String` wrapper in a store with Guid ids and
  the reverse; the message names `events.streamIdentity`, as the calls' own refusal does), and one that is also
  registered as an event type.
- **A value of a declared type among the events is refused at the call:** it is the id in the place of an event.
- **An aggregate's id member does not declare its type.** An aggregate's id member is a `UUID` or a `String`
  today; once it may be a wrapper, the member's type will count as declared. Until then a stream id type is
  declared by hand.

**The reads take a declared type too** (#44, [below](#a-read-by-a-declared-stream-id-type)): what the writes
take, the reads take, and so does every fetch (#48), which also takes the aggregate's own strong-typed id without
a declaration ([below](#a-stream-named-by-the-aggregates-id)).

## Metadata

```java
StoreOptions.builder(dataSource)
    .events(events -> events
        .correlationIdEnabled(true)   // each is a setting of its own, off by default as in Marten 10
        .causationIdEnabled(true)
        .headersEnabled(true)
        .userNameEnabled(true))       // or enableAllMetadata()
    .buildStore();
```

Marten's `Events.MetadataConfig`. The four columns (`correlation_id`, `causation_id`, `headers`, `user_name`) are on
`mt_events` whatever is on, as Marten creates the table; a setting adds its parameter to `mt_quick_append_events`
(`correlation_ids varchar[]`, `causation_ids varchar[]`, `headers jsonb[]`, `user_names varchar[]`, in Marten's
order: causation, correlation, headers, user names) and its array to what an append sends. Each of the sixteen
combinations is a function signature of its own, and each is checked against Marten's by the interop harness, for
both stream identities.

**A change of these settings on a schema that has the function is migrated** (#43, the owner's decision: "the jvm
should migrate the metadata changes"), as Marten migrates it: the function is the one delta, the store's migration
drops the form it found and creates its own, by an apply or at the first use of the event storage under the store's
`autoCreate`, and no column and no row changes (`EventMetadataTests`: every move between combinations on a schema
with events, and the twins of Marten's `Bug_2103…should_add_new_metadata_table` and
`always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created`). The observer is
told (`StoreObserver.eventAppendFunctionReplaced`). **Two stores on one schema must have the same settings:** the
one whose form was replaced fails its appends over `42883` until it migrates again
([store options](STORE_OPTIONS.md#the-shared-database-a-changed-event-setting-is-migrated-not-refused)). A changed
stream identity is not migratable, on either runtime (`42804`).

- **The session's values go on every event** of a save: `session.correlationId`, `session.causationId`,
  `session.lastModifiedBy` (the `user_name`) and the headers of `session.setHeader(name, value)`. They are read
  when the save begins, before its listeners run ([below](#where-the-jvm-differs-from-marten-1070)).
- **An event carries its own** when the application set them: `session.events.buildEvent(data)` (Marten's
  `BuildEvent`) or `Event.of(data)` wraps an event, and the `StreamAction` a call returns holds the wrapped events
  (`action.events()`), each with `id(…)`, `timestamp(…)` / `atTimestamp(…)`, `correlationId(…)`, `causationId(…)`,
  `userName(…)` and `withHeader(name, value)`. An id, a timestamp, a correlation id, a causation id and a user name
  set on an event are kept over the session's and the store's. A header of the session is set on every event, so
  for a name both carry the session's value is the one stored (JasperFx's `ProcessMetadata`).
- **A setting that is off writes nothing**: the column stays NULL whatever the session or the event carries, and a
  read gives null (`correlationId()`, `causationId()`, `userName()`, `header(name)`).
- **A header's value is JSON**: a text, a number, a boolean, a list or a map, written by the store's serializer and
  read back as the serializer reads a JSON value. A header nobody set reads null.
- **The timestamp** is `events.clock` at the save unless the event carries one, in both cases cut to microseconds
  as Npgsql cuts it. Marten keeps an event's own timestamp in this append mode too (measured).

Measured against Marten 10.7.0 for each of the thirty-two configurations (`EventMetadataInteropTests`): the same
values in the four columns for the same calls, the session's header winning a name both carry, an event's own id
and timestamp kept, NULL in all four for a session that set nothing (with the headers on too, not `{}`), and each
runtime reading the other's events with their metadata.

## Event type names

The `type` column holds an event type's name (its alias), and both runtimes read a row by it.

| How a type gets its name | Marten |
|---|---|
| `namingStyle(CLASSIC_TYPE_NAME)`, the default: the class's simple name in snake case (`TripStarted` is `trip_started`) | `EventNamingStyle.ClassicTypeName` |
| `namingStyle(SMARTER_TYPE_NAME)`: a nested class carries its outer class (`UserEvents.Created` is `user_events.created`) | `EventNamingStyle.SmarterTypeName` |
| `namingStyle(FULL_TYPE_NAME)`: the class's canonical name (`com.acme.UserEvents.Created`) | `EventNamingStyle.FullTypeName`, which writes the .NET full name |
| `@EventTypeName("…")` on the class, or `mapEventType(type, name)` | `MapEventType<T>(name)` |
| `mapEventTypeWithNameSuffix(type, suffix)` / `(type, name, suffix)`: `<name>_<suffix>` | `MapEventTypeWithNameSuffix` |
| `mapEventTypeWithSchemaVersion(type, version)` / `(type, name, version)`: `<name>_v<version>` | `MapEventTypeWithSchemaVersion` |

- **A name given by hand wins over the style**, and the suffix and version forms without a name build on the
  classic name whatever the style is, as Marten's do.
- **The style names a type where the type is registered,** as in Marten, which builds a type's mapping at
  `AddEventType`: set `namingStyle` before the types are added. A type registered before that call keeps the
  earlier style's name, and a type first seen at an append takes the style the store was built with. (Measured on
  Marten by the interop shape `event-names-smarter`, which adds one nested type ahead of the style.)
- **Nothing is scanned.** A type is registered by `addEventType` / `addEventTypes`, by a mapping call, or at its
  first append. `addEventType` of a sealed interface or an abstract sealed class registers the concrete types it
  permits, at every depth, and never the root.
- **Two types may carry one name**, as in Marten: two nested classes of one simple name under the classic style, or
  two types mapped to one name. Each is written under the name, and a row is read as the class its `mt_dotnet_type`
  names when this store has registered that class (Marten's swap in `EventDocumentStorage.Resolve`), else as the
  type that took the name first. A row another runtime wrote names no class the JVM knows, so it is read as the
  type that took the name first.
- **A renamed class** keeps reading its events when it is mapped to the name they were stored under.
- **A generic event type.** .NET tells `Envelope<Created>` from `Envelope<Updated>` and names each
  (`Envelope<Created>`); the JVM erases the type argument. An event type that carries one is a class of its own that
  fixes it (`class CreatedEnvelope extends Envelope<Created>`), mapped to Marten's name when a .NET store shares the
  stream. An event of the generic class itself is stored under the class's name and its value is read back as plain
  JSON.

With a .NET store on the schema, both sides need the same name for a type: the classic and the smarter style give
the same name when the classes carry the same simple names (and the same outer class, for the smarter style); the
full style never does, so under it the JVM maps each shared type to the .NET full name.

## Indexes on the event tables

| Setting | Index |
|---|---|
| `enableUniqueIndexOnEventId(true)` | `idx_mt_events_event_id`, unique, on `mt_events (id)`: a second event of one id is refused by the save |
| `enableEventTypeIndex(true)` | `idx_mt_events_event_type_seq_id` on `mt_events (type, seq_id)` |
| `ignoreIndex(name)` | none: an index of that name on an event table is left alone by a migration |

Marten's `Events.EnableUniqueIndexOnEventId`, `EnableEventTypeIndex` and `IgnoreIndex`. Without the unique index an
event's id is the application's to keep unique, as in Marten. `ignoreIndex` is for an index made outside the store
(a GIN index on `headers`, say), which a migration would otherwise drop; the list goes to the tables Marten 10.7.0
hands it to: the streams and events tables and the daemon's progression, floor, range mark, rebuild plan, rebuild
queue and parked identity tables. A blank name is refused, and naming an index twice is naming it once.

A save the unique index refuses is weasel's `CommandException` over SQLSTATE 23505 on `idx_mt_events_event_id`,
the twin of Marten's `MartenCommandException`; neither runtime gives it a name of its own, and neither stores
anything of the refused save (`EventIndexInteropTests`). The same test makes a GIN index on `mt_events (headers)`
outside both stores: with the name ignored neither migration changes anything, and without it both would drop the
index.

## Reads

Every read is on `session.events` of a query session and of a document session alike, is one round trip, and at
read committed leaves the session holding no connection. A stream, a state and an event are one statement each
(Marten 10.7.0 sends one command for each too, measured); a query is two statements in one composite, where Marten
sends two commands. A read sees the stored rows: what the session has queued and not saved is not in it.

Under conjoined tenancy a stream, a stream's state and an event loaded by its id are the session's tenant's, and a
query is the session's tenant's unless it names one. The stream, the state and the query are Marten 10.7.0's
statements, and each answer is compared with Marten's over rows of both runtimes (`EventReadTenancyInteropTests`).
**The load of one event is not Marten's** (#47): Marten 10.7.0's statement is `where id = ?` and nothing else, so
it loads an event of any tenant (JasperFx/marten#6464), and the JVM adds the session's tenant
([below](#one-event-by-its-id)).

### A stream, whole or within bounds

```java
List<EventEnvelope<?>> all = events.fetchStream(tripId);
List<EventEnvelope<?>> firstTwo = events.fetchStream(tripId, 2);                 // up to version 2
List<EventEnvelope<?>> window = events.fetchStream(tripId, 4, asOf, 2);          // versions 2 to 4, stamped no later than asOf
```

```sql
select d.id, d.type, d.version, d.data, d.seq_id, d.stream_id, d.timestamp, d.tenant_id, d.mt_dotnet_type,
       d.correlation_id, d.causation_id, d.headers, d.user_name, d.is_archived
from <schema>.mt_events as d
where d.is_archived = FALSE and d.is_skipped = FALSE
  [and d.version <= ?] [and d.version >= ?] [and d.timestamp <= ?::timestamptz] and d.stream_id = ?
order by d.seq_id
```

Marten's `EventStatement` for a stream, with its filters in its order: archived and skipped events are left out,
and the order is by sequence. An event's class is found by its alias among the registered types, then by the row's
`mt_dotnet_type` when that names a class this JVM can load (an event this store appended, of a type a new process
has not registered yet). When two registered types carry the alias, the row's `mt_dotnet_type` picks between them
([event type names](#event-type-names)).

**The bounds are Marten's three, in Marten's order:** `version` (the last version read), `timestamp` (events
stamped no later, inclusive) and `fromVersion` (the first version read). Kotlin names them
(`fetchStream(id, fromVersion = 3)`); Java has the three overloads above and passes `0` and `null` for a bound it
does not set. Each as Marten 10.7.0 was measured to read it:

| The bound | What is read |
|---|---|
| `version` or `fromVersion` of 0, `timestamp` of null | no bound |
| `version` past the stream's end | the whole stream |
| `fromVersion` past the stream's end, or a window that ends before it starts | nothing |
| a negative `version` | nothing: any bound that is not zero is compared as it is (`version <= -1`) |
| a negative `fromVersion` | everything (`version >= -1`) |
| a `timestamp` | a filter, not a cut: an event stamped later is left out wherever it is in the stream |
| a stream that is not stored, or archived | no events |

**A timestamp bound is an `Instant`,** bound as text for `?::timestamptz` and cut to microseconds as Npgsql cuts
the `DateTimeOffset` it binds (toward the earlier microsecond), so the bound and the stored time are compared at
the precision the column has. A bound before the year 1 or from the year 10000 on, which no event of either runtime
is stamped with, is `-infinity` or `infinity`; every [tombstone](#tombstones) is at `-infinity`, so every bound
reads them.

### A stream's state

```java
StreamState state = events.fetchStreamState(tripId);     // null when the stream is not stored
long version = state.version();
```

```sql
select id, version, type, timestamp, created, is_archived, compacted_version
from <schema>.mt_streams where id = ?
```

Marten's `StreamStateSql` and its handler. `StreamState` (`net.jasperfx.events`, a Java record) is JasperFx's:
`id()` in a store of Guid ids and `key()` in a store of string keys (the other is null), `version()`,
`aggregateType()`, `lastTimestamp()` (the stream's `timestamp`, the server's time of its last append), `created()`,
`isArchived()` and `compactedVersion()`. JasperFx's `TenantId` and `ColdVersion` are not in the record: Marten
10.7.0's read fills neither.

- **An archived stream has a state,** which says so: there is no filter on `is_archived`, as in Marten (measured).
- **The aggregate type is found, never demanded.** The stream's `type` column holds the aggregate's alias. A store
  that started a stream of the type knows the alias from then on; one that did not finds the type among the
  aggregates of its projections (`projections.add`, `snapshot`, `liveStreamAggregation`), as Marten's
  `FindAggregateType` does. A stream with no type, or with an alias this store cannot place, has an
  `aggregateType()` of null, and its version and times are read all the same.
- **The tombstone stream** has a state like any stream: version 0 and no type, whatever is under it.

### One event by its id

```java
EventEnvelope<?> event = events.load(eventId);                          // null when no event has the id
EventEnvelope<TripLeg> leg = events.load(TripLeg.class, eventId);       // the same event, its data typed
```

```sql
select <the event columns> from <schema>.mt_events as d where d.id = ?                        -- single tenancy
select <the event columns> from <schema>.mt_events as d where d.id = ? and d.tenant_id = ?    -- conjoined tenancy
```

Marten's `SingleEventQueryHandler`, with no filter on the event's flags: **an id names one row, archived or
skipped or not**, of any stream. Kotlin also has `events.load<TripLeg>(eventId)`.

- **Under conjoined tenancy the event is the session's tenant's** (#47, the owner's ruling). The statement adds
  the session's tenant, bound as a parameter, as the document `load` does (Marten's own loader for a conjoined
  document is `where id = $1 and d.tenant_id = $2` with the session's tenant). An event of another tenant is not
  found: the answer is null, as for an id no event has, with or without the type, alone and in a batch, on a query
  session and on a document session, for both stream identities. A session opened with no tenant is the default
  tenant's (`*DEFAULT*`) and loads the default tenant's events only; a session made with `forTenant` reads as the
  tenant it names. With single tenancy the statement is unchanged and takes no tenant.
  **Marten 10.7.0 has no such filter** and loads an event of any tenant from a session of any other
  (JasperFx/marten#6464; [where the JVM differs](#where-the-jvm-differs-from-marten-1070)).

- **`load(eventType, eventId)` adds `eventType` to the store's event types before it reads,** as Marten's
  `LoadAsync<T>` does, so a store that never appended one reads a row written under the type's alias. A supertype
  (an interface, an abstract class, `Object`) names no alias and registers nothing; the event is returned when its
  data is an instance of it.
- **An event of another type is refused** with `ClassCastException`, whose message names both classes and the
  event's id, never its data: Marten's `As<IEvent<T>>()` fails with `InvalidCastException` (measured).

### A read by a declared stream id type

```java
List<EventEnvelope<?>> events = session.getEvents().fetchStream(new OrderId(id));
StreamState state = session.getEvents().fetchStreamState(new OrderId(id));
Order order = session.getEvents().aggregateStream(Order.class, new OrderId(id));
```

`fetchStream` with every bound, `fetchStreamState` and `aggregateStream`, the same reads in a batch
(`batch.events`), and the two stream query plans take the stream id as a `UUID`, a `String` or a value of
[a declared stream id type](#a-stream-id-of-the-applications-own-type) (`events.streamIdType(OrderId.class)`), by
the lead's answer on the node: what the writes take, the reads take, through the same unwrapping
(`EventStorage.streamIdOf`). The stream read is the one the wrapped value names, in the one round trip of the read
by that value, and a wrapper gets its value's answers (a wrapper of null is `IllegalArgumentException`; a plain id
of the other identity held in a wider type gets that call's answer). `WrappedStreamIdReadTests` compares each read
with the read by the plain value.

**Any other value where the stream id is expected is refused at the call** (`IllegalArgumentException`), before
anything is sent: "A com.example.OrderShipped was given where the stream id is expected. A stream is read by its
UUID or its String key, or by a value of a declared stream id type. If … is the type of a stream id, declare it
where the store is configured, with events.streamIdType(...)". The message names the argument's type, never its
value. A plan holds no store, so it is built with any value and refused where it is run, alone or in a batch.

The price is measured (kotlinc 2.5.0, javac 25, a stub of the read overloads with and without the form that takes
any type; the table is on the node's issue). **No call shape compiles and reads another stream:** a read has no
events after the id, and its other arguments (a `long`, an `Instant`, a `long`) cannot slide into the id's place
and leave a valid call. What changes is that calls which were compile errors now compile and are refused at run
time:

| The call | Against the `UUID` and `String` forms alone | Now |
|---|---|---|
| `fetchStream(orderId)`, `fetchStreamState(orderId)`, `aggregateStream(Order.class, orderId)` | does not compile | the intended use |
| `fetchStream(event)`, `fetchStreamState(event)` (an event that is a record over one `UUID`) | does not compile | refused at the call |
| `fetchStream(2)`, `fetchStream(2, 3)`, `aggregateStream(Order.class, 2)` (the id left out, or a number for it) | does not compile | refused at the call |
| `fetchStream(timestamp)`, `fetchStream(listOf(id))`, `fetchStream(Optional.of(id))`, `aggregateStream(Order.class, order)` | does not compile | refused at the call |
| `fetchStream((Object) id)` | does not compile | reads the stream |
| `fetchStream(id, intVariable)` in Kotlin, `fetchStream(null)`, `fetchStream(id, timestamp)` | does not compile | does not compile |

**One event is loaded by its own id, a `UUID`, and by nothing else:** `load` has no such form, so a stream id is
never taken for an event id. The stream filter of a query stays text.

### What a read does with the other identity's id

`fetchStream` refuses it (`IllegalStateException`, naming the setting and the calls to use), as every call that
names a stream does. **`fetchStreamState` has Marten 10.7.0's two results** (the owner's answer on the node: follow
Marten, with no guard beyond it): a key against a store of Guid ids is null, where Marten binds the empty Guid and
finds nothing (the JVM sends nothing); a `UUID` against a store of string keys is `IllegalStateException`, where
Marten fails in its driver with `InvalidOperationException`. The guard Marten lacks is JasperFx/marten#6462, and
the two tests that pin these results name it, for whoever takes a Marten release with the fix.

### In a batch

```java
QueryBatch batch = session.createBatchQuery();
BatchResult<StreamState> state = batch.getEvents().fetchStreamState(tripId);
BatchResult<List<EventEnvelope<?>>> events = batch.getEvents().fetchStream(tripId, 0, null, 3);
BatchResult<EventEnvelope<?>> event = batch.getEvents().load(eventId);
BatchResult<Invoice> invoice = batch.load(Invoice.class, invoiceId);
batch.execute();                                   // one round trip for the four
```

`batch.events` (`BatchEvents`) is Marten's `IBatchedQuery.Events` for the reads: `load(eventId)`,
`fetchStreamState` and `fetchStream` with the same overloads as the session's. **Each enlists the statement the
session's own call sends,** bounds included, and the batch sends them with its document reads in one composite and
one round trip (Marten 10.7.0: one command, measured). An answer is read from its `BatchResult` after `execute()`,
and is what the session's call answers: an archived stream has a state and no events, an id finds its row whatever
its flags, the session's pending events are neither read nor saved. Under conjoined tenancy a batched `load` is
the session's tenant's, as the session's own (#47). A row that cannot be made an event fails `execute()`.

- **A call is checked where it is made.** `fetchStream` with the other identity's id is `IllegalStateException` at
  the call, as on the session, and the batch stays usable; Marten 10.7.0 has no guard there, sends the statement
  and fails the whole batch at `Execute` over 42883 (`uuid = text`, measured). `fetchStreamState` has the session's
  two results.
- **The batch's execute is the first use of the event storage,** not the call that enlists a read: the tables are
  created there under the store's `autoCreate`, and under `NONE` the batch fails over 42P01 with the driver's
  `SQLException`, as Marten's with `PostgresException` (measured for each setting).
- There is no typed `load` in a batch, as Marten has none. The fetches for writing in a batch are a later node's.

### Query plans

```java
StreamState state = session.queryByPlan(new FetchStreamStatePlan(tripId));
List<EventEnvelope<?>> firstTwo = session.queryByPlan(new FetchStreamPlan(tripId, 2));

QueryBatch batch = session.createBatchQuery();
BatchResult<StreamState> s = batch.queryByPlan(new FetchStreamStatePlan(tripId));
BatchResult<List<EventEnvelope<?>>> e = batch.queryByPlan(new FetchStreamPlan(tripId));
batch.execute();                                   // the two plans in one round trip
```

A query plan is the reusable form of a query (the JVM has no compiled queries): a class of the application's that
holds the query's arguments. `QueryPlan<T>` (`net.jasperfx.marten`) is Marten's `IQueryPlan<T>`, one method
`fetch(QuerySession)`, run by `session.queryByPlan(plan)`; `BatchQueryPlan<T>` is Marten's `IBatchQueryPlan<T>`,
one method `fetch(QueryBatch)` returning the `BatchResult`, run by `batch.queryByPlan(plan)`. Both are functional
interfaces, so a plan can be a lambda in Java and in Kotlin; a plan run alone reads through the session it is
handed, in as many round trips as its calls make.

`FetchStreamStatePlan(id | key)` and `FetchStreamPlan(id | key[, version[, timestamp[, fromVersion]]])`
(`net.jasperfx.marten.events`) are Marten's two stream plans, each both kinds of plan: alone they are
`fetchStreamState` and `fetchStream`, in a batch one statement of its round trip, with every bound carried either
way. Marten's `QueryListPlan<T>` is over a LINQ query and waits for the query model.

### A query over the events of every stream

```java
EventQuery query = EventQuery.builder()
    .streamId(tripId.toString())
    .eventTypeNames("trip_leg", "trip_ended")
    .timestampFrom(since)
    .pageNumber(2).pageSize(20)
    .build();
PagedEvents page = session.getEvents().queryEvents(query);   // one round trip
page.events();       // the second twenty, by sequence
page.totalCount();   // how many the query matches across every page
```

`queryEvents(EventQuery)` is Marten's `QueryEventsAsync(EventQuery)`, which Marten's session has through
JasperFx's `IReadOnlyEventStore`. `EventQuery`, `PagedEvents` and `EventQueryFilter` are JasperFx's, in
`net.jasperfx.events` (pure Java): the query is immutable and made by a builder (`EventQuery.builder()`,
`EventQuery.all()`, `toBuilder()`), since on the JVM a criteria object with setters is neither a Java nor a Kotlin
idiom; `PagedEvents` is a record.

| Member | Filters on | Marten's SQL |
|---|---|---|
| `eventTypeName`, `eventTypeNames` | the `type` column: one filter in two spellings, the union of both, each name once; a name no event has adds nothing | `d.type = ?`, or `d.type = ANY(?)` for several |
| `streamId` | the stream, as text | `d.stream_id = ?` |
| `correlationId`, `causationId`, `userName` | the metadata column, exactly | `d.correlation_id = ?` … |
| `tenantId` | the tenant, in place of the session's | `tenant_id = ANY(?)` |
| `timestampFrom`, `timestampTo` | the event's time, inclusive at both ends | `d.timestamp >= ?`, `d.timestamp <= ?` |
| `sequenceFloor`, `sequenceCeiling` | the store-wide sequence, inclusive at both ends | `d.seq_id >= ?`, `d.seq_id <= ?` |
| `pageNumber` (1), `pageSize` (50) | the page; not a filter | `order by d.seq_id OFFSET ? LIMIT ?` |

- **The filters given are combined with AND, and the answer is ordered by sequence.** A window that is inverted or
  matches nothing is an empty page, never an error. A time is compared at the microsecond the column holds, and a
  bound outside the years 1 to 9999 is before or after every event.
- **The count and the page are one round trip:** `select count(*) as number from mt_events as d where …` and the
  page's select, each with Marten's `where` in Marten's order, in one composite. Marten 10.7.0 sends them as two
  commands (measured).
- **Archived events are left out; skipped events and tombstones are not,** as in Marten (measured): the `where`
  ends in `d.is_archived = FALSE` and has nothing on `is_skipped`, unlike a stream read.
- **A filter the store cannot honor is refused, never ignored.** A filter on the correlation id, the causation id
  or the user name of a store that does not write that column is `UnsupportedOperationException`, naming each such
  filter (`EventQuery.causationId`), before anything is sent: JasperFx's `AssertFiltersAreSupported`, with which
  Marten refuses the same three (`NotSupportedException`).
- **The stream filter is text, and is read by its shape, as Marten reads it** (`Guid.TryParse`): a text that is a
  Guid's names a stream of Guid ids, any other text a stream key. On a store of Guid ids the Guid may be in any
  form .NET takes (hyphenated, 32 digits, in braces or parentheses, the hexadecimal form, either case, white space
  around it; `GuidText` is checked against a table measured on .NET). **A text of the other identity matches
  nothing**, and the JVM sends nothing for it: on a store of string keys that includes a key that is a Guid's
  text, which is what `startNewStream` gives a stream. That is Marten 10.7.0's result (measured), kept by the
  owner's answer on the node (follow Marten); it is JasperFx/marten#6461, which the test that pins it names.
- **Paging is Marten's:** a page number below 1 is page 1, and is reported as 1; a page past the end and a page of
  size 0 are empty and keep the total. A negative page size is `IllegalArgumentException` at the call.
- **A row that cannot be made an event fails the page it is on** ([below](#a-row-that-cannot-be-made-an-event));
  a page or a filter that leaves the row out reads the rest, and the total counts the row.
- The tag filters (`tagConditions`, `tagValues`) and `includeTags` are in [`DCB.md`](DCB.md#reads) (#51). A query in
  a batch is not there, as Marten's batch has none.

### A store with no event tables

A read is a first use of the event storage, so it creates what is missing under the store's `autoCreate`, as
Marten's does (measured, each setting): under `CREATE_ONLY`, `CREATE_OR_UPDATE` and `ALL` the tables are created
and the read finds nothing; under `NONE` the read fails over 42P01 with the driver's `SQLException` as it comes,
where Marten lets Npgsql's `PostgresException` through the same way.

### A row that cannot be made an event

| The row | The read fails with |
|---|---|
| its alias is not registered and its `mt_dotnet_type` names no class this JVM can load | `UnknownEventTypeException` (`net.jasperfx.events`) |
| its body cannot be read as the class of its type | `EventDeserializationFailureException` (`net.jasperfx.events`), with the serializer's error as its cause |

Both are JasperFx's, and both are an `EventFailureContext` (`net.jasperfx.events.daemon`), as in JasperFx: they
say their own `category()` (`UNKNOWN_EVENT_TYPE`, `EVENT_SERIALIZATION`), the row's `sequence()` and its
`eventTypeName()`, so that code which decides what to do with a failed event reads the failure and does not match
exception classes. The deserialization failure also carries the stream (`streamId()` or `streamKey()`) and the
tenant. Its message is JasperFx's (`Event deserialization error on sequence = 12 for event type trip_started`) and
never holds the body. The same failures come out of `load`, of `aggregateStream` and of a fetch for writing, which
read events the same way. A bound that leaves the row out reads the rest of the stream, and `fetchStreamState`
reads no event.

**What the unknown-type failure is named by.** Marten names it by the row's `mt_dotnet_type` when the row has one
and by the alias when it has none (`EventGraph.eventMappingForDotNetTypeName`). The JVM's `eventTypeName()` is
always the alias, the cross-runtime key and what `events.mapEventType` takes, and the message also names the
stored class when the row has one, so Marten's `Bug_1019` assertion (the message holds the stored type name) holds
here too.

## Live aggregation

`aggregateStream(type, id)` reads a stream and applies its events in order, in one round trip, and stores nothing
(Marten 10.7.0's `QueryEventStore.AggregateStreamAsync<T>`). The result is null for a stream with no event, and when
the fold ends with no aggregate (an `evolve` or a conventional `apply` that returns null, or a `shouldDelete`).

```java
QueryEventStore events = session.getEvents();
Trip now      = events.aggregateStream(Trip.class, tripId);
Trip atFive   = events.aggregateStream(Trip.class, tripId, 5);                        // up to version 5
Trip asOf     = events.aggregateStream(Trip.class, tripId, 0, yesterday, null, 0);    // up to a time
Trip onwards  = events.aggregateStream(Trip.class, tripId, 0, null, snapshot, 6);     // onto a state, from version 6
Trip lastSeen = events.aggregateStreamToLastKnown(Trip.class, tripId);                // before whatever ended it
```

Kotlin names the bounds: `session.events.aggregateStream<Trip>(tripId, timestamp = yesterday)`,
`aggregateStream<Trip>(tripId, state = snapshot, fromVersion = 6)`, `aggregateStreamToLastKnown<Trip>(tripId)`.

- **How the events are applied.** By the projection registered for the type, else by the evolver the KSP processor
  generated for the type's conventional methods or for its own `evolve`. A type with neither is refused at the
  call, naming the generated class that is missing. The handlers may be asynchronous, read through the session
  and take the event in its wrapper ([below](#handlers-the-wrapper-the-session-and-asynchronous-code)).
- **The id.** The stream's id is written to the aggregate's id member (`@Identity`, or `id`) when it is settable and
  of the stream's kind, or of a type that wraps it ([below](#an-aggregate-with-a-strong-typed-id)), as Marten sets
  the identity from the stream. A read-only id is left as the fold made it. A type with no id member, or with one
  the store cannot use as a document's id, is aggregated all the same and left as the fold made it (Marten's
  `TryGetStorageForLiveAggregation`, which skips a type that cannot be a document). A live aggregate needs no
  document mapping, and none is made for it: no `mt_doc_` table exists for a type that is only aggregated live.
- **The version.** The version of the last event applied is written to the version member
  ([the version member](#the-version-member)).

### Within bounds

The bounds are the bounds of [a stream read](#a-stream-whole-or-within-bounds), in Marten's order, and the events
are read by that read: the same statement, in the one round trip. There is no second read path.

| | |
|---|---|
| `version` | the events up to and including this version; 0 is no bound. **A version past the stream's last event read is null**, not the aggregate at the end: the stream never was at that version (marten#6194's rule in `AggregateStreamToLastKnownAsync`, and the same check in `AggregateStreamAsync`). It is decided on the events read, so with a `timestamp` as well it compares with the last event at or before that time |
| `timestamp` | the events at or before this instant, as [the stream read](#a-stream-whole-or-within-bounds) compares it (inclusive, cut to microseconds as Npgsql cuts it); null is no bound. A filter, not a cut: an event stamped earlier than the one before it is still read |
| `state` | the aggregate the fold starts from; null starts from nothing. **With no event in the bounds the answer is the state as it was handed over**, untouched: no id and no version is written to it. The state is evolved, not copied: a mutable aggregate handed over is the instance returned |
| `fromVersion` | the events from this version on; 0 is no bound. With a `state`, this is how a stored snapshot is brought forward: the state at version *n* and `fromVersion` *n* + 1 |

`aggregateStream(type, id, version)` is the form with one bound, for a Java caller.

### To the last known aggregate

`aggregateStreamToLastKnown(type, id)` answers the last aggregate the stream had: for a stream whose last events
ended the aggregate, the aggregate as it was before them (Marten's `AggregateStreamToLastKnownAsync<T>`,
`when_finding_the_last_good_aggregation`). It takes `version` and `timestamp` and no state.

It is one read of the stream and two folds in memory, as in Marten: the events are applied one at a time, and the
last position at which the aggregate existed is remembered; the answer is the fold of the events up to that
position, from nothing. A stream with no event in the bounds, a stream that never had an aggregate, and a version
past the stream's end are null.

### An aggregate with a strong-typed id

An aggregate's id member may be a type wrapping the stream's id, by the document id rule (a class or a record with
one `UUID` or one `String`, or a Kotlin value class): Marten's `[StronglyTypedId]` aggregate identities
(`using_guid_based_strong_typed_id_for_aggregate_identity`, `using_string_based_strong_typed_id_for_aggregate_identity`).

```java
public record PaymentId(UUID value) {}
public class Payment { public PaymentId id; … }

Payment payment = events.aggregateStream(Payment.class, streamId);     // payment.id is new PaymentId(streamId)
Payment stored  = session.load(Payment.class, new PaymentId(streamId)); // an inline snapshot, keyed by the wrapped id
```

- **Live:** the store wraps the stream's id and writes it to the member; an `evolve` is handed the wrapped id.
- **Inline:** the snapshot is a document whose id is the wrapped value, stored in the column of what it wraps, so
  the row is the row of a plain id (and Marten's). It is loaded by the wrapped id, as any document with a
  strong-typed id is; a save finds the stored snapshot of a stream by wrapping the stream's id.
- **Fetch for writing** takes the stream's `UUID` or `String` and returns the aggregate with the wrapped id, live
  and inline. Every fetch takes the strong-typed id itself too, Marten's `FetchForWriting<T, TId>(id)`
  ([below](#a-stream-named-by-the-aggregates-id)).
- In every other call the stream is still named by a `UUID` or a `String`, or by a
  [declared stream id type](#a-stream-id-of-the-applications-own-type); the aggregate's id type need not be declared
  as one, and declaring it lets the calls take it.
- **With a .NET store** (`AggregationInteropTests`): the `id` column holds the wrapped value from both runtimes
  and the JSON an object, `"id": {"value": "…"}`, from a .NET record struct with one `Value` under camel casing
  and from a JVM class or record with the one member `value`; each loads the other's snapshot by its own wrapped
  id. Such an id is a [tag type](DCB.md#tag-types) too, in both stores, unless `autoDiscoverTagTypes` is off (#51).

### Handlers: the wrapper, the session and asynchronous code

The same rules hold for a live aggregation, an inline snapshot and a fetch for writing, because one evolver per
aggregate type serves all three.

| | Java (plain `javac`) | Kotlin with the KSP processor |
|---|---|---|
| The event with its metadata | `evolve(snapshot, id, EventEnvelope<?> event)`: the wrapper is what an explicit `evolve` is handed | the same, or a conventional method that takes `EventEnvelope<TripStarted>`, or the event and the wrapper (`create(e: TripStarted, envelope: EventEnvelope<*>)`) |
| A mutable or an immutable aggregate | `evolve` returns the instance it was handed, or a new one | the same; a conventional `apply` returns nothing or the new aggregate; a type's own `evolve(e)` likewise |
| Asynchronous code | override `evolveAsync(snapshot, id, session, event)`, which returns a `CompletionStage` | a `suspend` handler, or one that returns a `CompletionStage`; a type's own `evolveAsync(e, session)` |
| Reading while projecting | the `ProjectionSession` handed to `evolveAsync`: `session.load(type, id)` | a handler parameter of type `ProjectionSession` |
| No aggregate | return null (or complete with null) | the same, or `shouldDelete`, or `@DeleteOn` |

```java
public class RideAuditProjection extends SingleStreamProjection<RideAudit, UUID, Object> {
    @Override
    public CompletionStage<RideAudit> evolveAsync(RideAudit snapshot, UUID id, ProjectionSession session, EventEnvelope<?> event) {
        return CompletableFuture.supplyAsync(() -> {
            RideAudit audit = snapshot == null ? new RideAudit() : snapshot;
            if (event.data() instanceof RideRequested requested) audit.city = session.load(RiderProfile.class, requested.rider).city;
            audit.lastEventId = event.id();                     // the wrapper: id, version, sequence, timestamp, headers
            return audit;
        });
    }
}
```

- **An asynchronous handler is run to its end before the next event is applied,** on the calling thread, as
  JasperFx awaits each `EvolveAsync`. The core is blocking, on virtual threads, so the wait is the thread's own;
  nothing of the store runs on another thread. What a handler throws comes out of the call as it was thrown (not
  wrapped in a `CompletionException`), and an inline save that fails so has written nothing.
- **A synchronous evolver is called directly**: no stage is made for an explicit `evolve` or for conventional
  methods that are all synchronous. A projection is run through `evolveAsync` only when its class overrides it.
- **The session is the calling session,** as Marten hands a handler the `IQuerySession` the aggregation runs in: a
  load goes through its identity map and its tenant, and takes a round trip of its own (the application's, beside
  the one round trip of the aggregation). The type is `ProjectionSession` (`net.jasperfx.projections`, pure Java):
  a load by id. Inside an inline save the load runs before the save's composite is sent, so it does not see the
  save's own writes.
- **How the store runs generated asynchronous code.** The processor generates a `SuspendEvolver` (`jasperfx-kotlin`)
  for a type with a `suspend` handler, one returning a `CompletionStage` or one taking a session. A
  `SuspendEvolver` is an `AsyncEvolver` (`net.jasperfx.projections`, pure Java: `evolveAsync` returning a
  `CompletionStage`), which is what the store runs; `marten` itself has no coroutine dependency. The coroutine
  starts on the calling thread with no dispatcher of its own, so a handler that never suspends has finished when
  the call returns. An application with such handlers has `jasperfx-kotlin` on its classpath, as before.
- **Marten's `ApplyMetadata(aggregate, lastEvent)` has no twin:** `evolve` is handed every event in its wrapper,
  so the aggregate ends with the last event's metadata. Marten's `using_apply_metadata` tests are ported that way.

### Which events a typed projection is handed

The third type argument of `SingleStreamProjection<S, ID, E>` is the events' common base type (#55). A stream may hold
other events too:

| `E` | What `evolve` or `evolveAsync` is handed |
|---|---|
| a class or an interface, sealed or open | the events that are an `E`, and no other |
| `Object` / `Any` | every event, as Marten's `Evolve(snapshot, id, IEvent)` is |
| a type variable, where a generic base class stands between the projection and `SingleStreamProjection` | every event: the store reads `E` only from the class that extends `SingleStreamProjection`. A body behind such a class that reads `event.data()` as its own event type fails with `ClassCastException` on another; take `Object` there and test the type |

- **An event that is not an `E` leaves the aggregate as it was,** as an event that an `evolve` over `Object` ignores
  does. That holds for a live aggregation (within bounds, to the last known aggregate and by tags), a fetch for
  writing and an inline snapshot.
- **It counts for every version.** The aggregate's version is that of the last event of the stream, or of the save for
  an inline snapshot, whether or not that event was handed over.
- **A save whose events are all outside a sealed `E`, or outside `@Handles`, does not touch the inline snapshot.** With
  an open `E` the store cannot tell the event types beforehand, so the snapshot is read and written again as it was.
- **`@Handles` takes nothing out of a stream.** It says which event types concern the projection, and an `evolve` over
  `Object` with it is handed every event of a stream that concerns it.
- **Conventional methods** ignore an event that none of them names.
- **A type's own `evolve`** (Kotlin, through the KSP processor) follows the same rule by its parameter:
  `evolve(e: TripEvent)`, plain or `suspend`, is handed the events that are a `TripEvent`, and one that takes `Any` or
  the `EventEnvelope<*>` every event. After an `apply` inherited from a base class it is called for an event that is a
  `TripEvent` too; for another, the aggregate is what the `apply` left.

### Which method an event reaches

With conventional methods an event may fit several: a `create` and an `apply`, or handlers of a class and of its
base or of an interface it implements. The KSP processor generates Marten's answer, which was measured on Marten
10.7.0 for each path its source generator has (`AggregationEdgeInteropTests`: 65 streams folded by both runtimes,
the same answers) and is pinned without .NET by `JvmConventionTests` in `jasperfx-ksp`:

- **The most specific type wins, and a class before an interface, whatever the order of the declarations.** With
  an `apply(Base)` and an `apply(Derived)` a derived event reaches the second only. An event that is both a class
  with an `apply` and an interface with one reaches the class's.
- **An event with a `create` and no `apply` of its own is a create only.** When it arrives and the aggregate
  exists, nothing is called and the aggregate is as it was.
- **An event with an `apply` and no `create` builds the aggregate** through its no-argument constructor when there
  is none yet, and is applied to it.
- **A `create` and an `apply` of related types are where Marten has two answers, and so has the JVM:**

  | The handlers | The events | A self-aggregating type | A projection class |
  |---|---|---|---|
  | `create(Derived)`, `apply(Base)` | derived, derived | created; the second is not applied | created; the second is applied as a base |
  | | base, derived | built and applied; the derived one is not applied | built and applied; applied again |
  | `create(Base)`, `apply(Derived)` | derived | built by the constructor and applied; `create` is not called | created through `create(Base)`; not applied |
  | | derived, derived | built by the constructor; applied twice | created; applied once |

  On a self-aggregating type the first handled type an event matches owns it, for the create and the apply alike.
  On a projection class the creates are asked while there is no aggregate and the applies once there is one. Each
  holds with a `shouldDelete` or a `@DeleteOn` beside the handlers (Marten: `ShouldDelete`, `DeleteEvent<T>()`).

Before this push the JVM gave the projection class's answers on a self-aggregating type too, and an interface
declared ahead of a class took the event that was both.

### An ending event

An event ends the aggregate when a `shouldDelete` says so, when the type carries `@DeleteOn` for it (Marten's
`DeleteEvent<T>()`) or when an explicit `evolve` returns null. **The aggregate ends where the event stands, and the
events behind it go on** (measured on Marten 10.7.0 for the three forms, live and inline; 70 streams folded and
stored by both runtimes with the same answers and the same rows):

- Live, the answer is what the events behind the ending one made: nothing with none, a new aggregate when one of
  them creates it (or has an `apply` and the type a no-argument constructor), with nothing of the one that ended.
  A `version` at the ending event gives null, and the last known aggregate is the one before it.
- Inline, a save whose last word is the ending event deletes the document; a save with events behind it stores
  what they made, in the same commit; a later save that creates the aggregate again stores a new document at the
  stream's version.
- **A soft-deleted snapshot type keeps its row, marked,** at the revision of the last event that was applied; a
  load by id returns it. A later event is applied **onto what the marked row held** and the row is live again, so
  the stored document then differs from the live aggregate, which starts anew behind the ending event. This is
  Marten's result (measured), kept as it is.

### Several streams in one round trip

There is none, because Marten has none: `IBatchedQuery.Events` has `Load`, `FetchStreamState` and `FetchStream`
and no `AggregateStream`, and no call of `IQueryEventStore` aggregates more than one stream. A batch reads the
streams ([in a batch](#in-a-batch)), and the application folds them; `fetchLatest` in a batch and
`fetchManyForWriting` give the aggregates of several streams in one round trip
([below](#several-streams-and-a-batch)).

## Inline snapshots

A single-stream projection registered as inline keeps its aggregate as a document, written by the commit that
appends the events (Marten's `ProjectionLifecycle.Inline`; `JasperFxSingleStreamProjectionBase.ApplyAsync`,
`ProjectionStorage`, `ProjectionDocumentPolicy`).

```java
StoreOptions.builder(dataSource)
    .projections(projections -> projections
        .add(new TripTotalProjection(), ProjectionLifecycle.INLINE)   // an explicit evolve: the path every language has
        .snapshot(Trip.class, SnapshotLifecycle.INLINE))              // conventional methods, Kotlin with the KSP processor
    .buildStore();
```

`add(projection, lifecycle)` is Marten's `Projections.Add`, and `snapshot(type, lifecycle)` Marten's
`Projections.Snapshot<T>`. `SnapshotLifecycle.ASYNC` and `ProjectionLifecycle.ASYNC` are refused
(`IllegalArgumentException`) until the asynchronous daemon is built.

### A snapshot is a document

The aggregate type of an inline projection is a document type of the store, registered or not: its table is part of
the store's schema as soon as the projection is, it is loaded with `session.load(type, id)` by the id of its stream,
and it is written through the same document storage as any other document, in the save's one composite.

Its mapping is Marten's `ProjectionDocumentPolicy`, applied after the store's own policies and before the class's
annotations and `document(type, …)`:

| | |
|---|---|
| Numeric revisions | on; `mt_version bigint not null default 0`, or `integer` when the type has an `int` member annotated `@Version` (Marten's `IRevisioned`) |
| Optimistic concurrency on a Guid version | off, and asking for it (`useOptimisticConcurrency`, `@UseOptimisticConcurrency`, a `UUID` version member) is refused when the store is built, with `InvalidDocumentException`, as Marten refuses it |
| The revision | the version of the stream whose id is the document's id (Marten's `UseVersionFromMatchingStream`) |
| The id | the stream's id: a `UUID` for Guid streams, a `String` for string keys, or a type wrapping one ([a strong-typed id](#an-aggregate-with-a-strong-typed-id)) |
| Tenancy | the events' tenancy style |

The same mapping is given to the aggregate type of a projection registered `LIVE`, when the application registers
that type as a document.

**The revision comes from `mt_streams`, in the statement.** A snapshot's write binds revision 0 and the statement
reads the stream's version, which the append ahead of it in the same composite has just moved:

```sql
insert into <schema>.mt_doc_trip as d (id, data, mt_dotnet_type, mt_last_modified, mt_version)
values (?, ?::jsonb, ?, transaction_timestamp(),
        CASE WHEN ? = 0 THEN COALESCE((select version from <events>.mt_streams where <events>.mt_streams.id = ?), 1) ELSE ? END)
on conflict (id) do update set data = excluded.data, …,
    mt_version = CASE WHEN ? = 0 THEN COALESCE((select version from <events>.mt_streams where <events>.mt_streams.id = d.id), d.mt_version + 1) ELSE ? END
where ? = 0 or COALESCE((select version from <events>.mt_streams where <events>.mt_streams.id = d.id), 0) <= ?
```

On a conjoined table the subquery also compares `tenant_id` with a bound parameter (marten#6317). An application
may store such a document itself: revision 0 still becomes the stream's version, and a given revision is refused
only when the stream is ahead of it.

### The version member

A snapshot's version is read into, and after a save written onto, one member:

1. a member annotated `@Version` (an `int` or a `long`), which is also the mapping's revision member; else
2. for a type registered as a snapshot only, a settable `int` or `long` member called `version` (JasperFx's
   `AggregateVersioning`; marten#6230), unless it is annotated `@Ignore`. An ordinary document's version member is
   only ever the annotated one.

Live aggregation (`aggregateStream`, `aggregateStreamToLastKnown`) writes the version of the last event it applied
to the same member, an `int` or a `long`.

**What the JSON holds.** The member is set, before the document is serialized, to the version of the save's last
event as the client knows it: the real one for a stream that is started, and 0 for a plain append, whose versions
`mt_quick_append_events` assigns on the server. So after a plain append the JSON holds `"version": 0` while
`mt_version` holds the stream's version, exactly as Marten 10.7.0 writes it (measured,
`EventSliceMartenRowsTests`). A load gives the member the column's value, and after the commit the instance the
save wrote holds it too.

### What a save does

When the save's streams have been prepared, for each inline projection and each stream of the save that holds an
event the projection handles (a projection that names no event type takes every stream):

1. The stored snapshot is read, for a stream that is appended to and never for one that is started. All such reads
   of one save go in one round trip.
2. The save's events are applied to it in order.
3. A snapshot that comes out is given the stream's id and stored. A null where a snapshot was stored deletes the
   document, by the mapping's own delete. A null where there was none writes nothing.

So starting a stream with an inline snapshot is one round trip and its commit, and an append is one read, the
composite and the commit, however many streams and projections the save has (counted on the wire,
`InlineSnapshotRoundTripTests`). The snapshot writes follow the events in the composite.

These are Marten's three counts, asserted as they are: a start with a snapshot is 1 round trip before the commit, a
fetch for writing and its save 1 and 1, and a plain append to a stream with an inline snapshot 2 (the read of the
snapshot, then the composite). **A candidate for later, not built:** the read of the snapshot is the one round trip
a plain append has over a start; a design that needs no separate read (the load folded into what the save already
sends) would make a plain append 1 instead of 2. It is left as Marten has it in this slice (the lead's call on the
node).

**A snapshot none of whose events are in the save is not written,** as in Marten: its `mt_version` then lags the
stream's until an event it handles arrives.

**Which sessions reuse a snapshot they hold.** As in Marten, with `events.useIdentityMapForAggregates` (on by
default) the snapshot is read and stored through the session's own storage: a session that keeps an identity map
for the type (an identity session, `useIdentityMapFor`) applies the events to the document it holds and reads
nothing, and holds the new one afterwards; a lightweight session always reads the row and keeps nothing. With the
setting off, a session that tracks the type forgets the document the save replaces.

**A refused save writes no snapshot.** The snapshot writes are dropped with the event statements and built again,
from the stored snapshot, at the next save; a document the refused save put into the session's identity map is
forgotten, so the events are applied once.

### Checked when the store is built

For each inline projection (Marten's `SingleStreamProjection.ValidateConfiguration`; the failure is
`InvalidProjectionException` in `net.jasperfx.projections`, with every message):

- the aggregate's id is the stream identity's kind (`Id type mismatch. …`);
- the aggregate's tenancy style is the events' (`Tenancy storage style mismatch between the events (…) and the
  aggregate type … (…)`).

A soft-deleted aggregate built by conventional methods is taken, as Marten 10.7.0 takes it (measured: Marten's
check of it is of its reflection path, which the source generator replaced; until this push the JVM refused it).
What an ending event does to such a document is under [an ending event](#an-ending-event).

**The event tables come first.** A snapshot's write reads `mt_streams`, so in a store that creates its schema as
it goes the first use of a snapshot type's storage creates the event tables ahead of the snapshot's own table. An
application can then store a snapshot type itself before any event has been appended: with no stream of that id
the row is at revision 1, as Marten's expression gives it. With schema creation off (`AutoCreate.NONE`) nothing is
created and a missing table is the server's own error. This is one place the JVM does more than Marten 10.7.0,
which names no such dependency (`DocumentSchema.DependentTypes`): measured, a Marten store with `AutoCreate.All`
on an empty schema loads an inline snapshot type by id (only `mt_doc_<alias>` is created) and then fails to store
one, with `Marten.Exceptions.MartenCommandException` over SQLSTATE 42P01, `mt_streams` not being there
(`EventSliceMartenRowsTests`, on PostgreSQL latest and 15).

### With a .NET store

`EventSnapshotInteropTests`, on two parity shapes (Guid ids: four inline snapshots; string keys: two), against
Marten 10.7.0:

- **The tables are Marten's:** the schema of either runtime has the same snapshot tables, column by column
  (`mt_version` `bigint`, or `integer` for the type that says it is revisioned with an `int`), and neither reads
  the other's schema as changed.
- **The rows are the same** from either runtime after a start, a plain append and an append none of whose events a
  snapshot takes: `data`, `mt_version` and the other columns, but the times and `mt_dotnet_type`. After a plain
  append both write `"version": 0` in the JSON with the stream's version in `mt_version`.
- A snapshot either runtime wrote is loaded by the other as a document, and each goes on from the snapshot the other
  left: the next append applies its events to it.
- **`mt_dotnet_type` is the one column that differs:** the Java class name from the JVM, `MartenInterop.InteropTrip`
  from Marten. Neither runtime resolves it for these documents: a document outside a hierarchy is read as the type
  that was asked for, whatever the column holds (measured both ways).

## Fetch for writing

`fetchForWriting` reads what a command handler needs to decide (the aggregate and the version it was built at) and
gives back a handle to append through. It is Marten's `FetchForWriting<T>` / `FetchForExclusiveWriting<T>`
(`EventStore.FetchForWriting.cs`, `FetchLivePlan`, `FetchInlinedPlan`, `EventStream<T>`).

```java
try (DocumentSession session = store.lightweightSession()) {
    EventStream<Trip> stream = session.getEvents().fetchForWriting(Trip.class, tripId);
    Trip trip = stream.aggregate();            // null when the stream is not stored
    if (trip != null && !trip.ended) stream.appendOne(new TripLeg(12));
    session.saveChanges();                     // refused if the stream moved since the fetch
}
```

| Call | |
|---|---|
| `fetchForWriting(type, id \| key)` | the aggregate and the stream's version; the save is refused if the stream moved since |
| `fetchForWriting(type, id \| key, expectedVersion)` | the same, and refused at the fetch when the stream is not at that version: `ConcurrencyException`, "Expected the existing version to be 5, but was 6", Marten's message |
| `fetchForExclusiveWriting(type, id \| key)` | the same as the first, with the stream's row locked until the session saves or closes |

Kotlin has the reified forms (`fetchForWriting<Trip>(id)`). The handle is `net.jasperfx.events.EventStream<T>`, pure
Java: `aggregate()`, `startingVersion()`, `currentVersion()`, `id()` (null in a store that names its streams by a
string), `key()` (null in one that names them by a `UUID`), `events()` (what was appended through the handle, as the
session holds it), `appendOne`, `appendMany` (several or a collection), `alwaysEnforceConsistency()` and
`tryFastForwardVersion()`.

### One round trip

A fetch is one round trip, and so is the save, plus the transaction's commit (counted on the wire,
`FetchForWritingRoundTripTests`):

| Aggregate | The fetch reads, in one composite |
|---|---|
| Live (no projection kept, or one registered `LIVE`) | Marten's version statement (`select version from <schema>.mt_streams where id = ?`, with `and tenant_id = ?` under conjoined tenancy) and the stream's events, folded as `aggregateStream` folds them |
| Inline (a snapshot kept as a document) | the version statement and the snapshot's load by id: no event is read |

The starting version is the row's version, or the last event's when that is higher, as in Marten. A stream that is
not stored has version 0 and a null aggregate, and the handle starts it at the save; nothing is written for a handle
nobody appended to.

For an inline aggregate the session's identity map is turned on for that type when `events.useIdentityMapForAggregates`
is set (the default, as in Marten), in a lightweight session too: the save's inline projection then folds the new
events onto the instance the handle gave out, and reads no snapshot.

### What the save checks

A handle that has events is written by `mt_quick_append_events` with the version the fetch read as its expected
version. If the stream moved since, the function raises and the save fails with
`EventStreamUnexpectedMaxEventIdException`; a handle that started a stream somebody else started meanwhile fails with
`ExistingStreamIdCollisionException`. Nothing of the save is stored.

A handle with no events writes nothing and checks nothing, unless `alwaysEnforceConsistency(true)` was set on it:
then the save carries Marten's `AssertStreamVersion` statement, which reads the stream's version in the same
composite and fails the save with `EventStreamUnexpectedMaxEventIdException` if it moved. A stream that does not
exist is at version 0 for that check (marten#5345).

**After a save, `tryFastForwardVersion()` moves the handle on** to the version the save wrote, and it can be appended
to again. Without that call an append through a handle whose events were saved is still written at the old version
and the save refused, as in Marten (measured, `FetchScriptInteropTests`). It moves nothing while the handle's events
wait for a save, and nothing for a handle that saved none.

### The exclusive fetch

`fetchForExclusiveWriting` adds ` for update` to the version statement. A lock lives as long as its transaction, so
the session keeps the connection and the transaction of that fetch until `saveChanges()` or `close()`, also at read
committed, where a session otherwise holds nothing between calls ([Sessions](SESSIONS.md)). The save is then
attempted once, and the session holds nothing again after it.

Another writer's append to that stream waits for the row. A second exclusive fetch waits too, for at most its
session's command timeout, and then fails with `StreamLockedException` (a `ConcurrencyException`, Marten's
`StreamLockedException`). After a failed fetch the held transaction is unusable until the session is closed, as
Marten's session stays in a failed transaction.

### Several streams, and a batch

`fetchManyForWriting(type, ids)` (#48) gives a handle for each stream, in the order of the ids: Marten's
`FetchManyForWriting<T>`. The version statement and the events (or the snapshot) of every stream go in one composite,
so it is **one round trip and not one for each stream**, up to 127 streams: weasel sends at most 255 statements in a
round trip and a stream takes two, so 300 streams are three round trips (counted), where Marten sends one command
whatever the number. The save writes every handle's events, each checked at its own stream's version: one stream that
moved fails the save and nothing is written. No ids is no round trip and no handles; a null and an id named twice are
`IllegalArgumentException`. The ids may be aggregates' strong-typed ids.

`batch.events` has `fetchForWriting` (with an expected version too), `fetchForExclusiveWriting` and `fetchLatest`,
which join the batch's other reads in its one round trip:

```java
QueryBatch batch = session.createBatchQuery();
BatchResult<EventStream<Trip>> trip = batch.getEvents().fetchForWriting(Trip.class, tripId);
BatchResult<Rider> rider = batch.load(Rider.class, riderId);
batch.execute();
trip.get().appendOne(new TripLeg(12));
session.saveChanges();
```

- An expected version that does not match fails `execute()` with `ConcurrencyException`, as in Marten.
- An exclusive fetch in a batch locks its stream like one alone: the session holds its connection from `execute()`
  until `saveChanges()` or `close()`. The whole batch runs in that transaction.
- **When a lock cannot be had, `StreamLockedException` names the stream, or the streams when the batch locks several:**
  a batch is one round trip under one command timeout, and the server does not say whose lock it was waiting for.
  A batch that also reads other things tells a lock from a slow query by the context PostgreSQL sends with the
  cancellation. **PostgreSQL 15 sends no such context to a second waiter in the queue for one row** (measured on 15.20
  and 19.0), so there such a batch's timeout stays the driver's `SQLException` over 57014. A fetch by itself and a
  batch of exclusive fetches only are not affected.

### With a lambda

`writeToAggregate(type, id, stream -> …)` fetches the stream for writing, hands it over and saves:

```java
session.getEvents().writeToAggregate(Trip.class, tripId, stream -> stream.appendOne(new TripLeg(12)));
```

The save is the session's, with whatever else it has pending. An exception the lambda throws comes out as thrown and
nothing is saved. With an expected version the call fails when the stream is at another one;
`writeExclusivelyToAggregate` holds the stream's lock from the fetch to the save. The cost is the fetch, the save's
composite and its commit: three round trips. Marten has the call for an `Action` and for a `Func<…, Task>`; the JVM's
core is blocking, so there is one form.

### A stream named by the aggregate's id

Every fetch (alone, several at once, in a batch, with a lambda) takes the stream's `UUID` or key, a value of a
[declared stream id type](#a-stream-id-of-the-applications-own-type), or **the aggregate's own strong-typed id, which
needs no declaration**: the type of the aggregate's id member says what it is (Marten's
`FetchForWriting<T, TId>(TId)`). Any other argument is `IllegalArgumentException`, naming its type and never its
value, before anything is sent.

### The latest aggregate

| Call | What it answers |
|---|---|
| `fetchLatest(type, id)` | the aggregate of the committed events: the snapshot of a type kept inline, the fold of the stream's events for any other; null for a stream that is not stored |
| `projectLatest(type, id)` | the same with the events this session has pending for the stream applied. Nothing is saved, and the save writes what it would have written without the call. A pending event has no version, timestamp or session metadata yet |
| `projectLatestForCommit(type, id)` | the aggregate exactly as the next save leaves it: the pending events are given their versions, timestamps and metadata at the call, and the save keeps them |

They are Marten's `FetchLatest`, `ProjectLatest` and `ProjectLatestForCommit`, on a document session. Each is one
round trip, or none when the session holds the aggregate from a fetch for writing
(`events.useIdentityMapForAggregates`, on by default, on a store's `events` settings); with the setting off each call
reads. What a held aggregate answers, all of it as Marten answers:

- **A live aggregate has the events appended through the handle, saved or not.** An inline one has them once they are
  saved. A plain `append` beside a handle is in `projectLatest` only.
- Neither sees what other sessions wrote since the fetch: a session that wants that opens a new session.
- An empty id or key is null and sends nothing.

**`projectLatestForCommit` refuses what it cannot answer truly,** with `IllegalStateException` and the session
untouched: a plain `append`, whose versions the server decides, and any call under `EventAppendMode.QUICK`, where the
server stamps each event. With no pending events it is `fetchLatest`. **A later change to the stream's expected
version** (a second fetch, `tryFastForwardVersion`) would make the versions it gave out wrong, so the save is refused
with `InvalidStreamOperationException`, Marten's; call it again after the last change.

### Keeping aggregates between sessions

A fetch of a live aggregate reads its whole stream, and one of an inline aggregate loads its snapshot. A type that
opts in is kept in this process between sessions instead (#48; Marten's `CacheAggregatesForWriting<T>()`), so the
next fetch for writing goes on from the last one:

```java
StoreOptions.builder(dataSource)
    .events(events -> events
        .cacheAggregatesForWriting(Trip.class)            // off for every type that is not named
        .cacheAggregatesForWriting(Invoice.class, 5_000)) // at most 5,000 aggregates in all; 1,000 unless set
```

**The database still decides.** A fetch asks the stream's version every time, and the save checks it, so what is in
the cache never changes what a fetch answers or what a save refuses:

| The cache held | A live aggregate | An inline aggregate |
|---|---|---|
| the aggregate at the stream's version | no event is read | the snapshot's document is not sent |
| one that is behind | only the events after it are read and folded on | the snapshot is loaded |
| one ahead of the stream (deleted, restored) or of an archived stream | the stream is read | the snapshot is loaded |
| nothing | the stream is read | the snapshot is loaded |

Every row is **one round trip**: the condition is in the statement, as in Marten's batched fetches. Marten's fetch of
a single stream takes a second one for an inline entry that is behind (measured; counted here by
`a_fetch_is_one_round_trip_whatever_the_cache_held`). It works on every path of a fetch for writing: with an expected
version, exclusively, several streams at once, in a batch, and through `writeToAggregate`. `fetchLatest` neither reads
the cache nor fills it.

**An aggregate is in the cache or with a session, never both.** A fetch takes the entry out; the save puts the
aggregate back once its transaction has committed. So two sessions never share an instance, and a save that failed, a
session closed without saving and a rollback leave nothing behind. A live aggregate goes back at the version it was
fetched at, and its save's own events are read by the next fetch; an inline one goes back as the save left it.

**The rule for an application:** the aggregate a fetch returned belongs to the cache once its session has saved. Do
not keep it past the save, and change it nowhere but in its `evolve` or `apply` methods, unless the type is immutable.

- **What is not cached:** a stream that is not stored; an aggregate the session held before the fetch, whose age nobody
  checked; an inline aggregate whose document the application stored itself in the same save; anything saved in a
  transaction the store does not commit (the caller's, or a Spring-started or joined one), because the store does not
  learn whether it committed.
- **What the cache does not see:** a snapshot changed other than by its stream's events (a patch, a bulk insert, SQL)
  while its stream stands still, as in Marten.
- **A tenant, a database and a type each have entries of their own.** Cleaning the store (`store.advanced.clean`)
  forgets every entry.
- **Two processes** each have their own cache and stay correct: each reads what the other appended.
- `aggregateWriteCache(cache)` replaces the store's cache with the application's `AggregateWriteCache`
  (`net.jasperfx.events.fetching`, pure Java: `take`, `store`, `evict`, and a `storeIfNewer` that a cache used by
  several threads overrides to be atomic). The default is `RecentlyUsedAggregateWriteCache`, which drops the entry stored
  longest ago when it is full. No library is used, where Marten's default is `Microsoft.Extensions.Caching.Memory`.

### Testing a handler with no store

`StubEventStream<T>` (`net.jasperfx.events`, pure Java; JasperFx's) is an `EventStream<T>` with an aggregate and no
database: hand it to the code under test and read `eventsAppended()`.

### The fetches: the choices the owner can overrule

1. **The aggregate's own strong-typed id names its stream without a declaration;** any other type is declared or
   refused at the call.
2. **`fetchLatest` and `projectLatest` of an empty id are null,** and of the other identity's id
   `IllegalStateException`, before anything is sent.
3. **A refusal of `projectLatestForCommit` is `IllegalStateException`,** and it is refused under `Quick` only, as in
   Marten: under `QuickWithServerTimestamps` the session has the timestamps.
4. **One lambda form,** a `Consumer`, for `writeToAggregate` and `writeExclusivelyToAggregate`.
5. **`fetchManyForWriting` takes one round trip for each 127 streams,** and no fallback to one stream at a time.
6. **A lock that cannot be had names every stream the round trip locked,** because the server does not say which.
7. **A save that was refused may be retried on the same session** after a new fetch; Marten 10.7.0 refuses it again.
8. **`StubEventStream` gives 0 for a version nobody set,** where JasperFx's is null: the handle's versions are `long`s.

And of the write cache:

9. **A session lets go of an aggregate once its save has cached it,** where Marten's keeps the instance and can answer
   with events counted twice ([above](#where-the-jvm-differs-from-marten-1070)). The owner's decision on #48; reported as
    [JasperFx/marten#6467](https://github.com/JasperFx/marten/issues/6467).
10. **A fetch is one round trip whatever the cache held;** Marten's fetch of one stream takes a second one for an entry
    of no use.
11. **An aggregate the session already held is neither taken from the cache nor put into it.**
12. **Two stores handed one cache never share an entry,** because each store's keys carry an identifier made when it is
    built, and cleaning a store changes it.
13. **`cacheAggregatesForWriting(type)` leaves a size limit given before it alone;** Marten's sets it back to 1,000.

### The command pipeline

`CommandPipeline` (spike 2) runs on these statements now. Its public shape and its tests are unchanged: a `Decider`
still takes and returns JSON. Its load is the version statement and either the decider's snapshot or a fold of the
stream's stored event bodies, in one round trip; its append is one `mt_quick_append_events` call through the
session's event store, ahead of the decider's snapshot in the same composite. An event the pipeline appends has an
alias and a body and no class, so its `mt_dotnet_type` is NULL (the column is nullable in Marten's table), where
`session.events` writes the Java class name for the same event; every other column of the two rows is the same.
Marten 10.7.0 reads such a stream, aggregates it and appends behind it, because it finds an event's class by the
alias and looks at `mt_dotnet_type` only for an alias it has not registered (measured,
`EventSliceInteropTests.an_event_the_command_pipeline_appends_has_no_type_name_and_is_read_and_aggregated_by_dotnet`).
**With the alias not registered on the .NET side, Marten 10.7.0 fails the read with
`System.InvalidCastException`, "Column 'mt_dotnet_type' is null."** (measured in #43 with a throwaway console:
`FetchStreamAsync`, `AggregateStreamAsync` and `FetchForWriting` alike; filed upstream as JasperFx/marten#6457). `EventDocumentStorage.ResolveAsync` reads
the column as a non-null string once the alias has no mapping, before the branch that would raise
`UnknownEventTypeException`; with the column holding a Java class name, a .NET name that does not load or an empty
string it raises `UnknownEventTypeException` (naming the column's value, or the alias for the empty string). The
read fails either way, and only the exception differs; the JVM raises `UnknownEventTypeException` for the same row
(`EventReadFailureTests`). The finding went to the lead, who files what belongs upstream.

**The spike is retired (#43).** The spike's own event operations (`QuickAppendEvents`, `AssertStreamVersion` and
the `StreamVersion` handler in `Operations.kt` and `QueryHandlers.kt`) are deleted, with the interop harness's
append operation (`MartenQuickAppend`) and `spike-schema.sql`. Nothing a production path stores changed: the
command pipeline was on the event store's statements already. What read them moved:

- **The interop tests** of the first nodes (`JvmWritesDotnetReadsTests`, `DotnetWritesJvmReadsTests`,
  `RichAppendCoexistenceTests`, `MemberTypeRoundTripTests`) write through a JVM store and `session.events`.
- **Spike 1's tests of the executor** (`ExecutionTests`, `RetryTests`, and `spikes`' experiments) append through
  the store's own operation, `AppendEvents`, with the events prepared as a save prepares them
  (`Fixtures.quickAppend` in marten's test fixtures), and check a version with the store's `AssertStreamVersion`.
  One assertion changed with it: releasing the rented arrays between two attempts lost the events silently on the
  spike's append, and is a failed save on the store's, which compares the function's answer with its events.
- **The pipeline's and the Spring modules' tests** run on `PipelineStore`, a `marten-test` `StoreFixture` in the
  schema `command_pipeline`, where they ran on a store in `public`.
- **The database layer's tests** never used the file's tables: one class loaded it and wrote to a table it creates.
- **`EndToEndBenchmark`** keeps its reads, the pipeline and the session; its write floors bound the spike append's
  arrays by position and went with it, their numbers recorded in spike 1's findings.

What is left in `Operations.kt` is `UpsertDocument`, which the command pipeline writes a decider's snapshot with
until document storage takes that over (`snapshot-documents`); the operations only tests used (`InsertUser`,
`OptimisticUpdate`, `LoadJson`, `CountRows`) are in marten's test fixtures.

### With a .NET store

`EventFetchInteropTests`, on the two inline parity shapes, for Guid ids and string keys:

- **A stream one runtime wrote is fetched for writing by the other,** with the aggregate the other kept inline, at
  the stream's version, and appended to through the handle; a live aggregate is folded from the events of both.
- **A stream that is not stored is fetched by both as a new one,** at version 0 with no aggregate, and the save of
  either starts it.
- **The optimistic conflict is raised on whichever loses.** The JVM loses at its save when .NET appends behind its
  handle (`EventStreamUnexpectedMaxEventIdException`), and .NET at its save when the JVM does
  (`JasperFx.Events.EventStreamUnexpectedMaxEventIdException`). A version the other runtime has moved past is refused
  at the fetch by both, with one message ("Expected the existing version to be 2, but was 3"): Marten's
  `JasperFx.ConcurrencyException`, the JVM's `net.jasperfx.ConcurrencyException`.
- **An exclusive fetch by either makes the other's append wait for its save,** and the two leave one gapless
  version sequence.

Where the order of two writers matters the test makes it: the runtime that must be second waits for a sign of the
first in the database (a stream the first starts once it holds its handle, or a backend waiting on the lock).

## Conjoined tenancy

With `events.tenancyStyle(TenancyStyle.CONJOINED)` a stream is a tenant's (#49): `tenant_id` leads the key of
`mt_streams` and is part of `mt_events`', so **one stream id used by two tenants is two streams**, each with its own
versions, aggregate and snapshot. The schema is Marten 10.7.0's (`SchemaParityTests`).

```java
DocumentStore store = StoreOptions.builder(dataSource)
    .events(events -> events.tenancyStyle(TenancyStyle.CONJOINED))
    .allDocumentsAreMultiTenanted()
    .buildStore();
try (DocumentSession session = store.lightweightSession("acme")) {
    session.getEvents().startStream(id, new OrderPlaced("A-1"));                      // acme's stream
    session.forTenant("globex").getEvents().startStream(id, new OrderPlaced("B-7"));  // globex's, under the same id
    session.saveChanges();                                                            // both, in one composite
}
```

### What a session of a tenant does

| Call | Under a session's tenant |
|---|---|
| `startStream`, `append`, `appendExpectingVersion`, `appendOptimistic`, `appendExclusive`, under both append modes | the stream of the session's tenant. A version is checked against that tenant's stream, and a lock is on its row alone |
| `fetchStream`, `fetchStreamState`, `load(eventId)`, the stream plans, the same in a batch | the session's tenant's rows. Another tenant's stream or event is an empty list or null |
| `queryEvents` | the session's tenant, or the one the query names |
| `aggregateStream`, `aggregateStreamToLastKnown` | the events of the session's tenant |
| `fetchForWriting`, `fetchForExclusiveWriting`, `fetchManyForWriting`, `writeToAggregate`, `fetchLatest`, `projectLatest`, `projectLatestForCommit` | the same, and `alwaysEnforceConsistency` checks that tenant's stream |
| An inline snapshot, a multi-stream projection's document | the document of the tenant of the events it is made of, whichever session saved them. A projection over every tenant's events (`TenancyGrouping.ACROSS_TENANTS`, `rollUpByTenant()`) writes one document for all of them: the default tenant's, or nobody's when its type has no tenant |
| The aggregate write cache | an entry per tenant |
| The tombstones of a failed save | the tenant of the session that saved, whatever tenants the lost events had, as in Marten |

- **`session.forTenant(tenant)` is a session of that tenant in the same unit of work:** its appends, fetches and handles
  are saved by the session it came from, in the one composite, with that session's metadata. An exclusive append or
  fetch through it locks in the save's own transaction.
- **A session opened with no tenant is the default tenant's** (`*DEFAULT*`), a tenant like any other: it sees none of
  the others' streams. With `defaultTenantUsageEnabled(false)` such a session is refused
  (`DefaultTenantUsageDisabledException`) unless its options say `allowAnyTenant`.
- **A store with single tenancy refuses no tenant.** The tenant is written to `tenant_id` and names nothing: the same
  id under two tenants is one stream, which every session reads, as in Marten.
  A decision over [tags](DCB.md#a-decision-on-the-events-of-a-tag) is the exception to "names nothing": two sessions that
  name different tenants of such a store both commit over one boundary, on both runtimes (JasperFx/marten#6485).
- **A tenant costs no round trip:** each call takes what it takes with single tenancy, and a save for several tenants is
  one composite and its commit (`a_tenant_costs_no_round_trip`).
- **A save refused for one of several tenants names the kind of the refusal and the stream.** A second start is
  `ExistingStreamIdCollisionException` and a version that moved `EventStreamUnexpectedMaxEventIdException`, also when
  the save has the same id for another tenant. Nothing of the save is stored.

### What the sessions of one unit of work share

A document of a conjoined type is its tenant's, so each session made with `forTenant` keeps its own. **A document of a
type with no tenant is one document for all of them** (marten#4947): one instance in the identity map and one known
version, whichever tenant's session loaded or stored it.

### With a .NET store

Both runtimes keep the same rows and give the same answers. `TenantScriptInteropTests` runs 34 sessions, 896 calls, on
each of four conjoined stores (Guid ids and string keys, both append modes), and 32 of them on two stores with single
tenancy: every call is compared by its answer, its refusal and its cost, and the streams, events and snapshots by
their rows, over streams either runtime started. The load of one event is the call that differs
([below](#where-the-jvm-differs-from-marten-1070)).

### Conjoined tenancy: the choices the owner can overrule

1. **A start or an append refused beside another tenant's of the same id names the stream id and not the tenant** when
   the server's message leaves the tenant out. The kind of the exception is certain.
2. **An exclusive append or fetch through `forTenant` can be saved,** where Marten's save waits for its own nested
   session's lock.
3. **A failed save drops the aggregates its projections changed in a nested session too,** so the next fetch reads,
   where Marten's nested session goes on with them.

### Conjoined tenancy: what is not here, and whose it is

- Partitioning by tenant, and a database per tenant: `partitioning-tenancy`.
- Rebuilds and the daemon for one tenant: `daemon-core` and `rebuilds`.
- Natural keys: `natural-keys`. Tags under conjoined tenancy are in [`DCB.md`](DCB.md).
- Streams of a projection that is global within a conjoined store (Marten's `AddGlobalProjection`), archiving and
  compacting one tenant's stream, parked identities, and `DeleteAllTenantData`: the nodes that build those features.

## With a .NET store on the same schema

`EventSliceInteropTests` runs against released Marten 10.7.0, on one schema that Marten created, for Guid ids and
for string keys:

- A stream the JVM starts is read by Marten (`FetchStreamStateAsync`, `FetchStreamAsync`: each event under its own
  .NET class), aggregated live (`AggregateStreamAsync`) and appended to; the JVM then reads what both wrote. And the
  reverse.
- **The rows are compared column by column.** For a typed start, an untyped start and an append that starts the
  stream, each followed by an append, every column of the `mt_streams` row and of each `mt_events` row is the same
  from either runtime, but the ids, the sequence, the times and `mt_dotnet_type`.
- **Both appending to one stream at once** leave every append in the stream, once, in one version sequence with no
  gap, and the sequence follows the version. A plain append waits for the stream's row (`for no key update`) and is
  not refused.
- **Both appending to one stream in turn,** four turns each after the start: versions 1 to 9 in the order of the
  sequence, written by the JVM and Marten alternately, and both read the nine.
- **A version Marten expects that a JVM append has passed is refused on Marten's side,** by the exception Marten
  raises against its own writes: at the fetch, when it is told the version (`FetchForWriting(id, 2)` of a stream the
  JVM moved to 3), `JasperFx.ConcurrencyException` with "Expected the existing version to be 2, but was 3"; at the
  save, when the JVM's append came behind its handle, `JasperFx.Events.EventStreamUnexpectedMaxEventIdException`.
  Nothing of a refused write is stored. The JVM's side of this, a JVM write that names the version it expects, is
  [fetch for writing](#with-a-net-store-1): the two exceptions have the same names on the JVM
  (`net.jasperfx.ConcurrencyException`, `net.jasperfx.events.EventStreamUnexpectedMaxEventIdException`).
- **An event whose alias the reader has not registered is read by neither runtime.** The JVM writes an event of a
  class .NET has nothing for (`type` `trip_rerouted`, `mt_dotnet_type` the Java class name): Marten's read of the
  stream fails with `JasperFx.Events.UnknownEventTypeException`, "Unknown event type name alias
  'net.jasperfx.interop.TripRerouted'": with no mapping for the alias Marten tries the row's `mt_dotnet_type` as a
  .NET type name, and names that in its message. Marten writes an event the JVM has no class for (`trip_refunded`,
  `MartenInterop.TripRefunded, MartenInterop`): the JVM's read fails with `UnknownEventTypeException`, naming the
  alias. Each resolves the other's events by the alias alone, so each registers the types it reads.

- **A failed save on either side leaves rows the other reads past:** a stream at version 0 with no type (the
  [tombstone stream](#tombstones)), with a tombstone event under it for each sequence number the failed save drew,
  or, from Marten, with none when it drew none. `fetchStream` of it gives the tombstones (or nothing), and
  `aggregateStream` null. Each runtime reads the other's tombstones as tombstones, appends past them, and leaves
  the stream the failed save was for where it was (`EventTombstoneInteropTests`). An application that lists
  `mt_streams` itself sees these rows.

- **Under the `Quick` mode and under the exclusive lock the same holds** (`EventQuickAppendInteropTests`, eight
  shapes): the function either runtime creates is the other's, the rows of a start and of an append are the same
  from both, timestamps included by their rule (a start keeps the application's, a `Quick` append is the
  server's), each appends to the other's stream, and an append by either waits behind a key-share lock on the
  stream's row only under the exclusive lock.

- **Aggregation gives the same answers and the same snapshot rows from both** (#46, `AggregationInteropTests`,
  four shapes: Guid ids and string keys, each under both append modes). Over streams Marten wrote, the JVM wrote
  and both wrote in turn, for a live aggregate, an inline snapshot and an inline snapshot with a strong-typed
  id: the live aggregate, the aggregate up to each version, from each version and up to each event's timestamp,
  the last known aggregate alone and within a bound, and the snapshot loaded by its id are the same from both;
  the snapshot's row after each save is the one a single writer leaves, whoever wrote the saves before; and a
  snapshot that an ending event of one runtime deleted is started again by the other's next save.

What both runtimes need, for one stream to be shared:

- **The same append mode and the same lock setting.** Both are in `mt_quick_append_events`; with different values
  each store's migration replaces the other's function ([the migration](STORE_OPTIONS.md)).
- **The same alias for each event type.** The classes carry the same short name, or the JVM maps the alias
  (`mapEventType`, `@EventTypeName`).
- **The same member names in the data.** The JVM's default names are the declared ones (`rider`); a .NET store
  writes those under `Casing.CamelCase`. See [JSON](JSON.md).
- **Each registers the event types it reads.** Neither can load the other's class from `mt_dotnet_type`.
- **The same aggregate alias,** where the stream's `type` is read: the aggregate classes carry the same short name.
- **The same tag types in the same order** ([`DCB.md`](DCB.md#with-a-net-store-on-the-same-schema), #51). A
  strong-typed aggregate id is one by itself in both stores (`Events.AutoDiscoverTagTypes`, on by default in both),
  with a tag table and a parameter of `mt_quick_append_events`.

## Where the JVM differs from Marten 10.7.0

- **`mt_dotnet_type` holds the Java class name** (`com.example.TripStarted`), where Marten writes
  `"<FullName>, <Assembly>"`. The column names the writer's own type, so the two cannot be one value
  ([the event model](../core/EVENT_MODEL.md)); both runtimes read an event by its alias. Measured: Marten reads the
  JVM's events, and the JVM Marten's.
- **On a connection that does not unwrap to pgJDBC's, a save the server refuses behind its append leaves a gap in
  `seq_id`** (#43, #54). Marten reads each statement's answer as it arrives (Npgsql), so the numbers are on the events
  before a later statement's error surfaces, and it fills them. The JVM does the same on the driver's own connections, a
  pool's and Spring's included, for each kind of refusal and under both append modes: `RefusedSaveInteropTests` runs the
  same refused saves on both runtimes, and the tombstones, the tombstone stream's row, the tags and the version rows of
  the tags are the same. Behind a wrapper that hides the driver's connection it cannot
  ([A refusal behind the append](#a-refusal-behind-the-append)): the store writes **no tombstone for a number it does not
  know**, because a guessed one could make a healthy concurrent append fail on the `mt_events` key, and tells its
  observer.
  - **The cost of a gap** is a reader of the events in sequence order waiting at the hole: a .NET async daemon on the
    same database skips it after its `StaleSequenceThreshold` (JasperFx `DaemonSettings`, 3 seconds by default), so it
    lags about that long after each such save (measured, #54: a median of 3.6 s against 0.6 s with no gap, and
    longer while an older transaction that wrote is still open). Nothing else differs:
    Marten reads the stream untouched and its next append is one past the gap (measured, `EventTombstoneInteropTests`).
- **No tombstone stream with nothing in it.** When a failed save drew no sequence (a start of a stream that is
  stored, refused by the function ahead of its `nextval`, or under the `Quick` mode by the streams' key ahead of
  the events' inserts), Marten 10.7.0 still writes its tombstone stream's row, at version 0 with no type and no
  events (reported upstream as JasperFx/marten#6451). The JVM writes nothing when it knows no number: `mt_streams` and
  `mt_events` are exactly as they were (`EventAppendTests`, `EventTombstoneTests`, for both stream identities).
  **A .NET process on the same schema still leaves its rows:** the JVM reads such a stream as one with no events
  (`EventSliceInteropTests`, on a row Marten left), and an application that lists `mt_streams` itself sees them.
- **A tombstone write's statements are not Marten's, and its rows are.** Marten sends one insert per tombstone,
  and its stream insert names the conflict columns. The JVM sends one insert for all the tombstones of a save
  (`insert … select … from unnest(…)`), and both of its statements end in a bare `on conflict do nothing`, so a
  write is safe to repeat and a number that turns out to be taken (a commit that reached the server although the
  client saw it fail) is left alone. In that last case the tombstone stream's row may be written with no event
  under it.
- **A closed store, and the cleaners.** `DocumentStore.close()` waits for the tombstone writes in flight, where
  Marten's disposal can lose them: measured on Marten with the interop console, each save in a process of its own
  that disposes its store with `await using` and ends, of 40 saves that failed behind an append 3 lost both
  tombstone events on PostgreSQL latest and none on PostgreSQL 15, and of 40 refused starts 3 left no tombstone
  stream row on each (JasperFx/marten#6453); with the console waiting for Marten's pending writes first (Marten's
  own, internal, `WaitForPendingTombstonesAsync`), 20 of 20 were written in each case, and the interop console
  waits that way. On the JVM a store that is already closed writes none and tells its observer; and
  `deleteAllDocuments()` waits for the writes in flight as Marten's two event cleaners do.
- **A tombstone's time reads as 0001-01-01T00:00Z.** Marten writes `-infinity` (measured); the JVM writes the same
  and reads it back as .NET's first instant, the reverse of what a write sends for that instant
  (`NpgsqlMoments`).
- **Names.** `startNewStream` (above). The guards throw the JDK's `IllegalStateException` and
  `IllegalArgumentException`.
- **One way to save.** There is no synchronous and asynchronous pair, and no rich append.
- **A before-save listener that appends events is refused.** A save prepares its events (their timestamps, the
  session's metadata) and builds their statements when it begins, and tells its before-save listeners after that
  ([the save's order](SESSIONS.md)), as Marten does. Inside those listeners `startStream`, `startNewStream`,
  `append` and a handle's `appendOne` / `appendMany` throw `IllegalStateException`, with what to do instead
  (append before `saveChanges()`, or from a `SessionHandler`); the save fails with nothing written and keeps its
  streams and documents pending. Once the save has finished the session appends as before. A document a listener
  stores is part of the save, as in Marten. **This is a refusal where Marten 10.7.0 misbehaves** (the lead's call
  on the node), measured with the interop console's `listener-metadata` on PostgreSQL latest and 15:
  - an event a listener appends to a stream of the save is written unprepared: version 2 beside the session's
    own event, with `timestamp` = `-infinity` and `correlation_id`, `causation_id`, `user_name` and `headers`
    null, where the session's own event has the session's values and the time of the save;
  - a stream a listener starts is not written: no `mt_streams` row and no event, and the session's next
    `SaveChangesAsync` succeeds and still writes nothing;
  - a document a listener stores is stored.
- **What a before-save listener sets on the session does not reach that save's events,** as in Marten: the
  session's correlation id, causation id, user name and headers are copied onto the events when the save begins,
  ahead of the listeners. Measured on Marten 10.7.0 (the interop console's `listener-metadata`): values set before
  the append are on the event's row, values a listener set in `BeforeSaveChangesAsync` are not (`causation_id`,
  `user_name` and `headers` null). The command pipeline appends through the session's event store, so the same
  holds for it (`PipelineOnSessionsTests`); a handler that is given the session sets them before it appends.
- **A refused save writes no snapshot,** and a document it put into the session's identity map is forgotten, so the
  next save applies the events once *(not measured on Marten)*.
- **The projection checks run for inline registrations only:** a projection registered `LIVE` is not validated when
  the store is built.
- **The asynchronous lifecycles are refused** (`ProjectionLifecycle.ASYNC`, `SnapshotLifecycle.ASYNC`) until the
  daemon is built.
- **A snapshot type's storage creates the event tables first,** where Marten 10.7.0 fails the first store of a
  snapshot type in a schema it creates as it goes (measured; [inline snapshots](#inline-snapshots)). No table,
  column or row differs.
- **The handle of a fetch for writing** (`EventStream<T>`): `id()` is null for a string-keyed stream, where
  Marten's is `Guid.Empty`; there is no cancellation token; a live handle is not kept by the session, so a second
  fetch of the same stream in the same session reads again and moves the session's one pending action on, as
  Marten's does (`work_correctly_with_multiple_calls`).
- **The held transaction of an exclusive fetch** is at the isolation level the connection came with. A fetch that
  failed on it (a lock not had in time) leaves it failed until the session is closed, as Marten's session stays in
  a failed transaction; the session rolls it back before the connection goes back.
- **A wait for a locked stream ends at the command timeout** as the driver's query timer ends it (SQLSTATE 57014,
  or the socket's own timeout), and is `StreamLockedException`; Marten's ends at Npgsql's command timeout.
- **`fetchManyForWriting` is a round trip for each 127 streams** (#48), weasel's page of 255 statements; Marten
  sends one command for any number.
- **A handler's lambda has one form** (#48), where Marten has one for an `Action` and one for a `Func<…, Task>`.
- **A second waiter for a locked stream in a mixed batch on PostgreSQL 15** gets the driver's `SQLException` over 57014
  and not `StreamLockedException` (#48, [above](#several-streams-and-a-batch)).
- **A session lets go of an aggregate its save put in the write cache** (#48). Marten 10.7.0's session goes on with the
  instance that is in the cache. Measured on a live aggregate, for both stream identities: after `WriteToAggregate`
  and `FetchLatest`, a second `WriteToAggregate` in that session is given the three events of version 3 counted as
  four, where the same session with no cache counts three. The JVM counts three, for one round trip more: the
  session's `fetchLatest` after the save reads (`FetchScriptInteropTests`). The owner's decision: the bug is not
  recreated. It is reported as [JasperFx/marten#6467](https://github.com/JasperFx/marten/issues/6467).
- **A save that was refused can be retried on the same session once its stream is fetched again** (#48, and before
  it). Marten 10.7.0 keeps the refused save's event statements in the session's unit of work and sends them again, so
  its retry is refused too (measured for `fetchForWriting` and `projectLatestForCommit`, `FetchScriptInteropTests`).
- **An event the command pipeline appends has no class,** only an alias and a body, so its `mt_dotnet_type` is
  NULL where `session.events` writes the Java class name for the same event: a stored value other than the one
  the session API writes. Marten reads the event by its alias (measured); with the alias not registered on the
  .NET side its read fails with `System.InvalidCastException` on the NULL column, where a row with a class name
  fails with `UnknownEventTypeException` (measured, [the command pipeline](#the-command-pipeline);
  JasperFx/marten#6457).

- **The append that names a version is `appendExpectingVersion`,** not an overload of `append` (#43): on the JVM
  the overload binds some calls to the plain append with the number as an event
  ([measured](#appends-that-name-a-version-or-a-lock)).
- **A number, a text, an id, a flag, a character or a collection is refused as an event** (#43), at the call.
  Marten 10.7.0 stores none of the first five either, but by its types and not by a guard of its own (measured in
  all three append modes, on `StartStream` and `Append`): a boxed number, Guid, bool or char fails `EventMapping<T>`'s class
  constraint (`ArgumentException`: "GenericArguments[0], 'System.Int32', on 'Marten.Events.EventMapping`1[T]'
  violates the constraint of type 'T'"), and a string fails the document mapping an event mapping is built on
  (`TargetInvocationException` over `ArgumentOutOfRangeException`: "This type cannot be used as a Marten
  document"). The JVM has no such constraint to lean on, so it has the guard, and its message says what was
  probably meant. A collection among the events Marten stores as one event (measured,
  [above](#what-is-handed-over-as-an-event); JasperFx/marten#6456); the JVM refuses it.
- **`appendOptimistic` and `appendExclusive` return the `StreamAction`,** where Marten's return nothing (a `Task`):
  every other write call of `session.events` returns it, and its `expectedVersionOnServer()` is the version the
  call read.
- **The messages of `ExistingStreamIdCollisionException` and `NonExistentStreamException` name the JVM's calls**
  (`startStream`, `append`, `fetchForWriting`, `appendOptimistic`, `appendExclusive`), where Marten's name the .NET
  ones; they keep what Marten's tests pin: the id, and the alternatives. The collision's message was Marten's wording
  with .NET names until #43.
- **An unknown event type is named by its alias** (#43): `UnknownEventTypeException.eventTypeName()` is the row's
  `type`, and the message adds the stored class when the row has one. Marten names the failure by the row's
  `mt_dotnet_type` when it has one ([a row that cannot be made an event](#a-row-that-cannot-be-made-an-event)).
- **A deserialization failure carries the stream and the tenant** (#43), which the JVM reads from the row before
  the body. Marten's is raised before there is an event and carries the sequence and the type only.
- **A null stream key is the language's refusal** (#43): Kotlin does not compile the call, and a Java caller gets
  a `NullPointerException` at it. Marten refuses null and the empty key alike (`ArgumentOutOfRangeException`); the
  JVM's `IllegalArgumentException` is for the empty key and the empty `UUID`.
- **`ArchivedStreamException`'s message names no call** (#43): JasperFx's says "Call UnArchiveStream to reopen
  it"; the JVM has no such call yet and says "Reopen it where it was archived, or start a new stream."
- **An append refused for an expected version below its events leaves nothing in the session** (#43, by the
  lead's call on a measurement). JasperFx's `expectedStartingVersion` runs "once the events are on the action", so
  on Marten 10.7.0 the refused call's events stay in the session with no expected version, and an application
  that catches the exception and saves the session for its other work stores them unchecked. Measured with a
  throwaway console (Marten 10.7.0, JasperFx.Events 3.38.1; `QuickWithServerTimestamps`, `Quick` and `Rich`, Guid
  ids and string keys, the same lines in all six):

  ```
  -- stored stream at version 2; Append(stream, 1, three, four) in a new session
     the call threw System.ArgumentOutOfRangeException: The expected version cannot be less than the number of events being appended (Parameter 'expectedVersion')
     the session holds: Append with 2 event(s) [three,four], ExpectedVersionOnServer=null
     SaveChangesAsync: ok
     after: stream version 4, events [one@1,two@2,three@3,four@4]
  -- stream not stored; Append(stream, 1, one, two)
     the session holds: Append with 2 event(s) [one,two], ExpectedVersionOnServer=null
     SaveChangesAsync: ok
     after: stream version 2, events [one@1,two@2]
  ```

  The same after an earlier plain append in the session and for a negative version. The JVM computes the same
  starting version (the expected version less the action's pending events and the call's) and checks it before
  the events are added, so only a refused call differs: its events are not pending and are never stored
  (`RefusedExpectedVersionTests`, both identities; `PlainJavaEventTests`). `EventLockedAppendInteropTests` pins
  Marten's result beside the JVM's, so a change upstream shows as a failing test: the issue that turns it round
  is JasperFx/jasperfx#1519. No stored row differs for a call both runtimes accept.
- **A stream id of the application's own type is declared** (#43, `events.streamIdType`,
  [above](#a-stream-id-of-the-applications-own-type)), where Marten finds a strong-typed id by the aggregate's
  identity member. Only the calls that write take one; a value of an undeclared type where the stream id is
  expected is refused, because such a call is most often one that left the id out.
- **The full naming style writes the JVM's name of the class** (#43): `FULL_TYPE_NAME` is the class's canonical
  name (`com.acme.UserEvents.Created`), where Marten's `FullTypeName` is the .NET full name. The two can never be
  equal, so under this style a JVM store that shares streams with a .NET store maps each shared type to the .NET
  name (`mapEventType`). The classic and the smarter style give the same names in both runtimes for classes of the
  same simple names.
- **A generic event type has no name of its own** (#43): .NET names `Envelope<Created>` and `Envelope<Updated>`
  apart, and the JVM erases the type argument ([event type names](#event-type-names)). An event of the generic
  class itself is stored under the class's one name with its value read back as plain JSON; nothing refuses it.
- **A schema version is an `int`** (#43), refused below zero, where Marten's is a `uint`.
- **`events.ignoreIndex` refuses a blank name with `IllegalArgumentException`** (#43), Marten's message with the
  JVM's exception.
- **Under conjoined tenancy an event is loaded by its id by a session of its own tenant only** (#47, the owner's
  ruling: a bug here and in Marten). `load(eventId)`, `load(eventType, eventId)` and a batch's `load(eventId)` send
  `where d.id = ? and d.tenant_id = ?`, and an event of another tenant answers null. Marten 10.7.0's
  `SingleEventQueryHandler` is `where id = ?` and nothing else: `LoadAsync(Guid)`, `LoadAsync<T>(Guid)` and
  `batch.Events.Load` give an event of any tenant to a session of any other, and to the default tenant's
  (measured: 30 of 30 loads against the JVM's 10, for Guid ids and string keys). It is JasperFx/marten#6464, and
  **a deliberate difference until a Marten release has the fix.** The two tests of the loads in
  `EventReadTenancyInteropTests` (`Marten loads another tenant's event by its id and the JVM does not`, and
  `a batch reads what the single calls read under each tenant on both runtimes`) assert both halves, so they fail
  on that release: revisit them then, make the answers equal again, and take this item off the list. No stored
  value and no schema object differs.
- **A batched stream read with the other identity's id is refused at the call** (#44), with the session's
  `IllegalStateException`; Marten 10.7.0 sends it and fails the whole batch over 42883 (measured).
- **A read's failure types are the JVM's** (#44): a typed `load` of an event of another type is
  `ClassCastException` (Marten: `InvalidCastException`); a read of a missing table under `AutoCreate.NONE` is the
  driver's `SQLException` over 42P01 (Marten: `PostgresException`).
- **`fetchStreamState` of a key against a store of Guid ids sends nothing** (#44) and answers null, Marten's
  result, which Marten reaches by a statement that binds the empty Guid. **A difference not taken** (the owner's
  answer on the node: follow Marten): the call does not refuse a key on a store of Guid ids, as `fetchStream`
  does. The guard Marten lacks is JasperFx/marten#6462.
- **A difference not taken: on a store of string keys, a query's stream filter that is a Guid's text finds
  nothing** (#44), though a stream may have that text as its key. Marten 10.7.0's result, kept by the owner's
  answer on the node; JasperFx/marten#6461.
- **The reads take a stream id of a declared type** (#44, the lead's answer on the node), where Marten's
  `FetchStreamAsync`, `FetchStreamStateAsync` and `AggregateStreamAsync` take a `Guid` or a `string`. Calls that
  hand over anything else compile and are refused at the call
  ([above](#a-read-by-a-declared-stream-id-type)).
- **A query's count and page are one round trip** (#44), where Marten sends two commands.
- **A stream filter of the other identity sends nothing** (#44) and answers an empty page. Marten sends a statement
  that compares a member of the event's body (`d.data ->> 'StreamKey'`, or `CAST(d.data ->> 'StreamId' as uuid)`):
  the member that is not the store's identity is not mapped to a column there. It finds nothing unless an event's
  own data has a member of that name with that value, an accident the JVM does not have.
- **A negative page size is refused at the call** (#44) with `IllegalArgumentException`; Marten sends the query,
  and the server refuses the page's `LIMIT` after the count has run (`MartenCommandException` over 2201W).
- **A page number times a page size beyond an `int` is an offset past the end** (#44); Marten's offset is an `int`
  that wraps.
- **`EventQuery` is immutable, made by a builder** (#44), where JasperFx's has settable properties; its
  `tagConditions` is an `EventTagQuery` and not JasperFx's `EventTagQuerySpec` (#51). `EventQueryFilter` is an enum used as a set, where JasperFx's `EventQueryFilters` is a flags
  enum. An unsupported filter is `UnsupportedOperationException`, the JVM's twin of `NotSupportedException`, and
  names the member as the builder spells it.
- **`StreamState` has no `tenantId` and no `coldVersion`** (#44): Marten 10.7.0's `FetchStreamStateAsync` fills
  neither (measured: `TenantId` null on a conjoined store too).
- **A timestamp bound outside the years 1 to 9999 is taken** (#44) as before or after every event; a
  `DateTimeOffset` cannot hold one. A bound with an offset is no case on the JVM: an `Instant` has none, where
  Marten's call with a `DateTimeOffset` that is not UTC fails in Npgsql (measured).
- **Marten's batch-attribution theory has no twin** (`Bug_5914`'s `batch_exception_attribution` over the two session
  lifetimes): Npgsql names the failed statement of a batch and pgJDBC does not, so the JVM gives an error to the
  operation the server's message singles out ([what a save refuses](#what-a-save-refuses)). The four outcomes that
  theory pins are tested, and the same for an optimistic append and an append that names a version.

- **The live aggregation calls** (#46). Marten's one method with four optional arguments is three overloads for a
  Java caller (the id; the id and a version; the id and all four bounds) and named arguments in Kotlin; the
  timestamp is an `Instant`, as on the reads; and each call takes a value of a declared stream id type, as the
  reads do. No result differs.
- **An aggregate with no id member is marked `@Aggregate`** (#46), when its conventional methods are to be found by
  the KSP processor: the processor takes a class with handlers as an aggregate by its id member or by the
  annotation. Marten's source generator takes any type handed to `AggregateStreamAsync<T>`.
- **`DetermineAction` has no twin** (#46): a JVM projection answers through `evolve` alone, and null is "no
  aggregate". Marten's tests that decide by `DetermineAction` are ported with an `evolve` that gives the same
  aggregates at every version. **What `evolve` cannot say:** `ActionType.StoreThenSoftDelete` (write the aggregate
  and mark it deleted in one step) and `UnDeleteAndStore`; Marten's `StartAndStopProjection` tests have no twin for
  that reason.
- **An aggregate nobody registered is found at its first use, never at startup** (#46, the lead's answer on the
  node). Marten's store walks the loaded assemblies for the evolvers its source generator wrote when it is built,
  so `AllAggregateTypes()` holds them. The JVM store scans nothing (generated-evolver discovery at startup is not
  ported, #29): it finds the evolver the KSP processor generated by its name when the type is first aggregated.
  `store.options.projections.aggregateTypes` holds the types of the registrations and no other, before and after.
  What depends on that list: the aggregate type of a stream's state that another store started
  ([reads](#a-streams-state)). The shared fact `self_aggregating_types_are_auto_discovered` is out of scope for
  that reason; `auto_discovered_type_works_for_live_aggregation` is ported.
- **A Java type is not self-aggregating** (#46, the lead's answer on the node): a type's own `evolve` is found
  through the KSP processor, which plain `javac` does not run. The Java form is an explicit `evolve` on a
  `SingleStreamProjection`, registered; nothing else is needed and no annotation processor is involved.
- **`ApplyMetadata` has no twin** (#46): `evolve` is handed the wrapper of every event
  ([handlers](#handlers-the-wrapper-the-session-and-asynchronous-code)).
- **A handler's session is a `ProjectionSession`** (#46), a load by id through the calling session, where Marten
  hands over the `IQuerySession` itself. It grows with the query model.
- **An asynchronous handler holds the calling thread** (#46) until its stage completes, where .NET awaits it. The
  calls have no asynchronous form, as everywhere in the store.
- **An event with an `apply` alone, before anything created the aggregate, on a type with no no-argument
  constructor** is `IllegalStateException` naming the event (spike 3's rule: the JVM never builds an object with
  no constructor run), where Marten 10.7.0 builds the object uninitialized. A type that can never be built is a
  build error of the KSP processor. `ConstructionTests` in `jasperfx-ksp` holds both.
- **A snapshot table whose name is over 63 bytes is refused** when the store is built (weasel's identifiers),
  where PostgreSQL cuts the name for Marten: the type takes `@DocumentAlias`.
- What differs for tags is in [`DCB.md`](DCB.md#where-the-jvm-differs-from-marten-1070) (#51).
- **A snapshot's `configure` callback sets the name, the version and the options** (#50), and names no ending event:
  Marten's `Snapshot<T>(lifecycle, configureProjection)` hands over the projection to call `DeleteEvent<T>()` on too,
  and here the type carries `@DeleteOn`.

- **An exclusive append or fetch through `forTenant` can be saved** (#49). Marten 10.7.0's nested session takes the lock
  on a connection of its own, and the root session's `SaveChangesAsync()` writes on another: the save waits for the
  lock its own session holds and fails with `MartenCommandException` when the command times out (measured; a session
  opened for the tenant works). Here the nested session shares the connection and the transaction.
- **After a refused save the sessions nested in the one that saved have let go of the aggregates it changed too** (#49),
  so the next fetch reads them. Marten's nested session still holds them: its `FetchLatest` sends nothing and answers
  with the aggregate of the events that were refused, at version 0 for a stream that was never stored (measured).
- **Two nested tenants that fetch one stream for writing under single tenancy** (#49), a use in which the tenant names
  nothing: after the save of both, the JVM's `fetchLatest` through the second answers the stream as it is stored, and
  Marten's the aggregate as it was before the save (measured, asserted by name in `TenantScriptInteropTests`).

### Aggregation: the choices the owner can overrule

Each of these was made on #46 where Marten's answer could not be taken as it is, and is one decision to change.
The differences they make are in the list above.

1. **The shape of the calls.** Three overloads of `aggregateStream` for each kind of id (the id; the id and a
   version; the id and the four bounds, in Marten's order) and two of `aggregateStreamToLastKnown`, with Kotlin
   naming the bounds; the timestamp is an `Instant`; 0 and null are no bound.
2. **A declared stream id type is taken by every aggregation call,** and any other value there is refused at the
   call.
3. **An aggregate's id may be a type wrapping the stream's id, by the document id rule,** with no registration
   beyond the aggregate; a fetch for writing takes the stream's plain id and returns the aggregate with the
   wrapped one.
4. **No document table for a type that is only aggregated live;** an aggregate with no usable id member is folded
   and left as the fold made it.
5. **An aggregate with conventional methods and no id member carries `@Aggregate`.**
6. **An unregistered aggregate is known at its first use, never at startup** (the lead's answer):
   `projections.aggregateTypes` holds the registered types only.
7. **No self-aggregating `evolve` from plain Java** (the lead's answer): the Java form is an explicit `evolve` on
   a registered `SingleStreamProjection`.
8. **`evolve` is the one answer of a projection:** no `DetermineAction` and no `ApplyMetadata`; the wrapper of
   every event is handed over.
9. **A handler's session is a `ProjectionSession`** over the calling session, and **an asynchronous handler is run
   to its end on the calling thread;** `AsyncEvolver` is in `jasperfx`, pure Java, so the store needs no
   coroutines.
10. **The KSP processor generates the .NET generator's two answers** for a `create` and an `apply` of related event
    types (a self-aggregating type, a projection class), as measured on Marten 10.7.0, and no third.
11. **An `apply` alone on a type with no no-argument constructor is refused,** at the build when the type can never
    be built and otherwise when such an event arrives first; Marten builds the object with no constructor run.
12. **A soft-deleted snapshot type built by conventional methods is taken,** as Marten takes it: the ending event
    marks the row and a later event is applied onto what the marked row held.
13. **A snapshot table whose name is over 63 bytes is refused,** and the configure callback of `snapshot` has no
    `deleteEvent` (`@DeleteOn` on the type).

### Aggregation: what is not here, and whose it is

- The Async rows of the shared theories, and every asynchronous lifecycle: `daemon-core`.
- Multi-stream and event projections are [`PROJECTIONS.md`](PROJECTIONS.md)'s (#50), and so are flat tables.
- `ActionType.StoreThenSoftDelete` and `UnDeleteAndStore` (Marten's `StartAndStopProjection`): nothing in `evolve`
  says them; a node that needs them adds the answer type.
- Live aggregation of several streams in one round trip: Marten has none.
- Startup discovery of generated evolvers (`self_aggregating_types_are_auto_discovered`): out of scope by #29's
  decision.

## Marten's tests

Ported by name, in `marten/src/test/kotlin/net/jasperfx/marten/events/EventAppendTests.kt` (schema `events_append`;
the wire counts are `EventRoundTripTests`, in `events_round_trips`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `QuickAppend/quick_append_function_writes_one_stream_tuple_on_start.cs` | 4 | - |
| `QuickAppend/quick_append_with_server_timestamps_end_to_end.cs` | 2 | - |
| `cannot_start_a_stream_with_zero_events.cs` | 3 | - |
| `start_stream_should_enforce_that_it_is_a_new_stream.cs` | 1 | the conjoined rows moved to the shared suites, on Marten too: `EventAppendCompliance` and `ConjoinedEventTenancyCompliance` (#49) |
| `capturing_event_versions_on_existing_streams_after_append.cs` | 1 | `running_synchronously` is the same test on the JVM, which has one way to save |

A test that reads a stream's state (`FetchStreamStateAsync`) reads `mt_streams` here: these tests were ported
before the reads (#44), and the row is what that call reads.

The appends that name a version or a lock (#43), in `VersionedAndLockedAppendTests.kt`, `EndToEndEventCaptureTests.kt`,
`ScenarioAggregateAndRepositoryTests.kt` and `QuickAppendWithZeroEventsTests.kt` (schemas `events_append_locks`,
`events_append_locks_string`, `events_append_expected_version`, `events_append_attribution`,
`events_append_start_race`, `events_append_concurrency`, `events_append_occ_gap`, `events_end_to_end`,
`events_end_to_end_string`, `events_aggregate_repository`, `events_append_zero_events`). Marten runs most of them
once per append mode. Here such a class is an abstract class with a leaf per mode (`AppendModeContext`): the leaf of
the default mode keeps the class's name and schema, the `Quick` leaf has `Quick` before the name and `_quick` after
the schema, and the concurrency classes have leaves with the exclusive lock (`_lock`, `_quick_lock`). Marten's
`Rich` rows have no twin:

| Marten (`src/EventSourcingTests` unless said) | Ported | Not ported, and where it goes |
|---|---|---|
| `append_events_with_optimistic_or_exclusive_locks.cs` | 9 of 9 (5 names, for Guid ids and string keys), under both modes: Marten's four profiles | - |
| `asserting_on_expected_event_version_on_append.cs` | 7 of 7 | - |
| `DocumentDbTests/Bugs/Storage/Bug_673_multiple_version_assertions.cs` | 2 of 2 | - |
| `Bugs/Appending/Bug_2143_append_exclusive_then_append_throws_when_saving_changes.cs` | 1 of 1 | - |
| `FetchForWriting/assert_stream_version.cs` | 6 of 6 | - |
| `Bugs/Bug_5914_batch_exception_attribution.cs` | 4 of 5, under both modes | the theory over the session lifetimes (above) |
| `Bugs/Appending/concurrent_start_stream_collision.cs` | 1, under both modes | `Rich`: not in scope |
| `CoreTests/Exceptions/stream_lifecycle_exception_messages.cs` | 2 of 2, in `jasperfx` | - |
| `Bugs/AppendConcurrency/Bug_6083_multi_stream_appends_lock_streams_in_a_stable_order.cs` | the first theory, 4 rows (Guid and string, with and without expected versions), under both modes and each with the exclusive lock; the second was ported in #8 (`EventAppendTests`); its conjoined rows, for one tenant and for one id under two, with #49 | - |
| `Bugs/AppendConcurrency/Bug_6066_appends_and_exclusive_fetches_queue_on_the_stream_row.cs` | 2 of 2: the theory under both modes, each with and without the exclusive lock (Marten's rows, and one more), and `an_existing_database_gets_the_function_that_locks_the_stream_row_first` (a function without the lock is read as changed and migrated) on each mode's function | - |
| `Bugs/AppendConcurrency/Bug_5539_quick_append_with_zero_events.cs` | 2 of 2, on each mode's function (Marten's store is in `Quick`) | - |
| `Bugs/Bug_4765_quick_occ_no_sequence_gap.cs` | 4 (`occ_loser_leaves_no_sequence_gap`, `quick_append_function_is_idempotent_with_expected_version`, `quick_with_server_timestamps_uses_client_timestamp_on_optimistic_path`, `quick_mode_uses_server_timestamp_on_optimistic_path`), under both modes and under `Quick` with the exclusive lock; each of the last two runs under its own mode | `async_daemon_recovers_after_occ_loss`: the daemon's; `concurrent_occ_appends_to_same_stream_leave_no_sequence_gap`: this node's tombstone push |
| `ScenarioAggregateAndRepository.cs` | 3 of 4 | `CanStoreAndHydrateAggregatePreviousVersion` aggregates at a version: the reads node |
| `end_to_end_event_capture_and_fetching_the_stream.cs`, `…_with_string_identifiers.cs` | 10 names of 14, for each identity and under both modes (the four `…_in_another_database_schema` among them, with the events in a schema apart from the store's); the rows that name tenants with #49 (`ConjoinedEventTenancyTests`) | `…_async`: the same call on the JVM; `…_async_with_linq`, `query_before_saving`: `event-linq-queries`; `live_aggregate_equals_inlined_aggregate_without_hidden_contracts`, `open_persisted_stream_in_new_store_with_same_settings`: they aggregate at a version and a time, `aggregation-live-inline` |

The guards, the mandatory stream type and the read failures (#43's second push), in
`StreamGuardsAndReadFailureTests.kt` and `MandatoryStreamTypeBehaviorTests.kt` (schemas `events_stream_guards`,
`events_read_failures`, `events_archived_append`, `events_mandatory_stream_type`):

| Marten (`src/EventSourcingTests` unless said) | Ported | Not ported, and where it goes |
|---|---|---|
| `multi_tenancy_and_event_capture.cs` | 10 of 11, under both modes (#49, `ConjoinedEventTenancyTests`, schemas `events_tenancy` and `events_tenancy_quick`; the two `_async` are the same call on the JVM, and `tenanted_session_should_not_see_other_tenants_events` asks `queryEvents` where Marten uses LINQ) | `delete_all_tenant_data_catches_event_data`: `DeleteAllTenantData`, which the JVM does not have |
| `Bugs/Tenancy/Bug_3995_start_stream_with_for_tenant_and_aggregate_type_mapper.cs`, `Bug_6031_two_tenants_appending_to_one_stream_id.cs` | 1 of 2, 2 of 2 (#49, the same class) | the daemon's session: `daemon-core` |
| `Bugs/Tenancy/Bug_2296_tenant_session_in_grouper.cs`, `Bug_3946_tenancy_with_for_tenant_and_projection_issues.cs`, `Projections/MultiTenants/ConjoinedTenancyProjectionsTests.cs`, `Projections/MultiStreamProjections/rolling_up_by_tenant.cs` | 1, 1, 2 and 2, inline (#49, `ConjoinedTenancyProjectionsTests`, schema `projections_tenancy`) | the rebuild of `Bug_3946`: `rebuilds` |
| `Bugs/Tenancy/Bug_4085_async_projection_with_mixed_tenant_ids.cs`, `Bug_5307_global_aggregate_slicing_under_conjoined_tenancy.cs`, `Bugs/Bug_4270_…`, `Aggregation/global_tenanted_streams_within_conjoined_tenancy.cs` | - | the daemon, and a projection that is global in a conjoined store (`AddGlobalProjection`) |
| `reading_the_event_store_with_the_default_tenant_disabled.cs` | 2 of 8 (#49, `ConjoinedEventTenancyTests`) | queries over stream states: `event-linq-queries`; compacting: `stream-lifecycle` |
| `DocumentDbTests/Bugs/Tenancy/Bug_4947_for_tenant_tenantless_documents.cs` | 6 of 6 (#49, `TenantlessDocumentTests`, schema `sessions_tenantless`) | - |
| `CoreTests/Exceptions/stream_identity_mismatch_message.cs` | 2 of 2 | - |
| `marking_stream_as_isnew_on_capture.cs` | 3 of 3 | - |
| `DocumentDbTests/SessionMechanics/ejecting_all_pending_changes.cs` | `will_clear_all_event_operations` | `will_clear_all_document_changes` is the session node's, ported there |
| `mandatory_stream_type_behavior.cs` | 8 of 8 names, under both modes, for both identities | - |
| `Bugs/EventTypes/Bug_1019_event_type_not_found_bad_exception_message.cs` | 1 of 1 | - |
| `CoreTests/Exceptions/UnknownEventTypeExceptionTests.cs` | 3 of 3, in `jasperfx` | - |
| `CoreTests/Exceptions/EventFailureContextTests.cs` | 3 of 6, in `jasperfx` | the two on `ShardFailure` and the dead-letter event: the asynchronous daemon's |
| `empty_stream_identity_is_not_a_wildcard.cs` | `fetching_the_empty_guid_reads_only_that_stream`; the empty key at a fetch for writing was refused since #8 | the batched fetches came with #44 and #48; compacting: the archiving node |
| (the JVM's own) | `WrappedStreamIdTests`, schema `events_wrapped_stream_ids`: declared stream id types | Marten's own are on aggregates whose id member is the wrapper: `Aggregation/using_guid_based_strong_typed_id_for_aggregate_identity.cs` and its string twin are ported with #46 (`StrongTypedAggregateIdTests`), and `FetchForWriting/Bug_5144_strong_typed_id_fetch_overloads.cs` with #48 |
| (the JVM's own) | `WrappedStreamIdReadTests`, schema `events_wrapped_stream_id_reads` (#44): the reads by a declared stream id type, alone, in a batch and as a plan | Marten's own strong-typed stream ids are on aggregates whose id member is the wrapper (#46, `StrongTypedAggregateIdTests`); `FetchStreamAsync` takes a `Guid` or a `string` only |
| `determining_the_event_store_identity.cs` | 0 | it tells an ancillary store from the main one in a container; the JVM has no ancillary stores |
| `Bugs/Bug_4611_mandatory_stream_type_under_partitioning.cs` | 0 | tenant partitioning: `partitioning-tenancy` |

The inline snapshots, in `InlineSnapshotTests.kt` (schema `events_inline_snapshots`; the wire counts are
`InlineSnapshotRoundTripTests`, in `events_snapshot_round_trips`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `Aggregation/when_doing_inline_per_stream_aggregations_with_Guid_stream_identity.cs` | 5 | - |
| `Aggregation/setting_version_number_on_aggregate.cs` | 3 | `set_on_async_single_stream_aggregation`: the asynchronous daemon's |
| `Aggregation/aggregates_should_be_registered_as_document_mappings_automatically.cs` | 3 | `async_aggregations_are_registered`: the asynchronous daemon's |
| `Aggregation/aggregation_projection_validation_rules.cs` | 4 | the six on conventional method signatures: the KSP processor checks those when it generates (`jasperfx-ksp`'s own tests) |
| `Bugs/Aggregation/Bug_6230_quick_append_inline_snapshot_version.cs` | 1, for the default mode and for `Quick` | its `Rich` row |
| `Bugs/Bug_3310_inline_projections_with_quick_append.cs` | 5 | - |

The fetches for writing, in `FetchForWritingTests.kt`: Marten's two classes share a base there
(`FetchingAggregatesForWritingTests`), run once on the live plan (`FetchingLiveAggregatesForWritingTests`, schema
`events_fetch_live`) and once on the inline plan (`FetchingInlineAggregatesForWritingTests`, `events_fetch_inline`);
the wire counts are `FetchForWritingRoundTripTests`, in `events_fetch_round_trips`:

| Marten (`src/EventSourcingTests/FetchForWriting`) | Ported | Not ported, and where it goes |
|---|---|---|
| `fetching_live_aggregates_for_writing.cs` | 20 of 33 with #8, 12 with #48 (the ten `_in_batch`, `BatchedFetchForWritingTests.kt`; `using_a_custom_projection_fetch_latest` and its string twin) | `warn_if_trying_to_fetch_multi_stream_projection`: the node that registers a multi-stream projection |
| `fetching_inline_aggregates_for_writing.cs` | 22 of 33 with #8, the eight `_in_batch` and `fetch_for_writing_cache` (`AggregateWriteCacheTests.kt`) with #48, the two `_multi_tenanted` with #49 (`ConjoinedEventTenancyTests`) | - |
| `always_enforce_consistency.cs` | 11 of 11, on both plans | - |
| `always_enforce_consistency_conjoined_tenancy.cs` | 2 of 2, under both modes (#49, `ConjoinedEventTenancyTests`) | - |

The rest of the fetch contract (#48), in `FetchLatestTests.kt`, `ProjectLatestTests.kt`, `FetchHandleTests.kt` and
`BatchedFetchForWritingTests.kt`. What Marten runs once per append mode runs under both modes here:

| Marten | Ported | Not ported, and where it goes |
|---|---|---|
| `FetchForWriting/fetch_latest_live_aggregate.cs`, `fetch_latest_inline_aggregate.cs`, `fetch_latest_append_mode_matrix.cs` | each case alone and in a batch, with the aggregates' identity map on and off, under both append modes | `fetch_latest_async_aggregate.cs`: `daemon-core`; the `Rich` rows: there is no rich append |
| `FetchForWriting/reading_after_fetch_for_writing_in_the_same_session.cs` | the `Live` and `Inline` rows, for an aggregate changed in place and one replaced | the `Async` rows: `daemon-core` |
| `Projections/project_latest_tests.cs` | all but one | `async_projection_snapshot_matches_…`: `daemon-core` |
| `Projections/project_latest_for_commit_tests.cs` | the `Live` and `Inline` rows, every refusal, and `for_tenant_session_on_a_conjoined_store` (#49) | the async snapshot: `daemon-core`; the natural key: `natural-keys`; the global aggregate: its own node |
| `Aggregation/write_to_aggregate.cs` | 12 of 12 names' cases: the synchronous and the asynchronous form of one case are one call here | - |
| `FetchForWriting/try_fast_forward_version.cs`, `fetch_for_writing_and_projection_metadata_for_inline_projections.cs` | both, under both append modes | - |
| `FetchForWriting/Bug_5144_strong_typed_id_fetch_overloads.cs`, `Bug_6422_fold_after_the_event_reader_is_closed.cs`, `Bugs/Aggregation/Bug_6230_quick_append_inline_snapshot_version.cs`, `ValueTypeTests/Bugs/Bug_4214_identity_map_strong_typed_ids.cs`, `Bugs/Appending/Bug_2281…` | their facts for `Live` and `Inline` | the `Async` rows: `daemon-core` |
| `FetchForWriting/Bug_6147_6148_fetch_plan_folds.cs` | the theories on `projectLatest` and `fetchLatest`, and `reading_back_after_an_append_does_not_double_count_the_next_fetch_for_writing` on the write cache | the two on a natural key: `natural-keys` |
| `FetchForWriting/caching_live_aggregates_for_writing.cs`, `caching_inline_aggregates_for_writing.cs`, `caching_aggregates_on_every_fetch_for_writing_path.cs`, `inline_cache_hit_query_counts.cs`, `aggregate_write_cache_session.cs` | in `AggregateWriteCacheTests.kt`, the `Live` and `Inline` rows on every path; `a_cache_hit_never_reads_the_snapshot_at_all` asserts here that the load is in the fetch's one round trip and answers no row | the `Async` rows: `daemon-core`; global streams and natural keys: their own nodes |
| `JasperFx.Events`' `AggregateWriteCacheTests`, `AggregateWriteCacheSessionTests`, the options' tests | in `:jasperfx:test`, by name; the options in `AggregateWriteCacheOptionsTests` | the null cache: a type that did not opt in asks none |
| `FetchForWriting/Bug_5611_fetch_must_not_commit_a_caller_owned_transaction.cs` | the session in a transaction of the caller's | the ambient `TransactionScope`: .NET's |
| `FetchForWriting/batched_exclusive_fetch_holds_the_stream_lock.cs`, `…_reports_a_locked_stream.cs`, `…_followups.cs`, `native_batch_reads.cs` | their facts for `Live` and `Inline` | the async snapshots: `daemon-core`; cancellation: the JVM has no token |
| `marking_events_as_skipped_as_Guid_identified.cs` and its string twin | `applies_to_fetch_latest_as_live` and `…fetch_for_writing_as_live`, as one test each way | the daemon's |
| `JasperFx.Events`' `StubEventStreamTests` | 22, in `:jasperfx:test` | the cancellation-token twin |
| `Bug_5604…`, `Bug_5613…`, `Bug_6302…`, `async_fetch*.cs`, `fetching_async_aggregates_for_writing.cs`, `fetching_an_async_aggregate_twice_in_one_session.cs`, `fetch_async_plan_orders_events.cs` | 0 | every one is about a snapshot the daemon keeps: `daemon-core` |
| `fetch_for_writing_metrics.cs` | 0 | the metrics of a fetch: #15 |
| `custom_fetch_planners.cs`, `stream_latest_json_from_a_query_session.cs` | 0 | not in the issue: a planner of the application's, and the aggregate as a stream of JSON |
| every `*natural_key*.cs` | 0 | `natural-keys` |
| `Dcb/*` | [`DCB.md`](DCB.md#martens-tests) | `dcb-core` |

Metadata, event type names and the indexes on the event tables (#43's third push), in `EventMetadataTests.kt`,
`EventOptionsAndTypeMappingTests.kt` and `EventInjectionRegressionTests.kt` (schemas `events_metadata`,
`events_index_options`, `events_type_mapping`, `events_injection`), with the metadata facts in
`EventMetadataCompliance`:

| Marten (`src/EventSourcingTests` unless said) | Ported | Not ported, and where it goes |
|---|---|---|
| `Metadata/overriding_metadata_on_appends.cs` | 9 of 9, as facts of `EventMetadataCompliance` | - |
| `flexible_event_metadata.cs` | 10 of 14, as facts of `EventMetadataCompliance`, and each of the sixteen combinations of the four settings for both identities (`EventMetadataTests`) | the two that search by LINQ and the one that reads raw events by LINQ: the query nodes; the Newtonsoft one: the JVM has one serializer |
| `Bugs/ClosedShape/Bug_4414_closed_shape_quick_write_path.cs` | 3 of 3 | - |
| `Bugs/ClosedShape/Bug_4416_closed_shape_metadata_binders.cs` | 3 of 4, in the sixteen combinations | `event_skipping_flag…`: the JVM store has no such setting, the column is always there |
| `always_create_event_store_objects.cs` | 2 of 2: the first as it is; the second as the refusal of a store with other metadata settings, which drops nothing | the flags of these tests are always on in the JVM store |
| `CoreTests/Bugs/Schema/Bug_2103_able_to_add_metadata_tables_in_migrations_to_events_table.cs` | 1 of 1, with the function dropped before the second apply ([above](#metadata)) | - |
| `QuickAppend/quick_append_end_to_end.cs` | `append_with_metadata_using_function` and the `Quick` row of `an_event_without_headers_stores_sql_null_rather_than_json_null` (`EventQuickAppendTests`); the class's other tests are those of `end_to_end_event_capture…`, which run under `Quick` as its leaves | - |
| `opting_into_index_on_event_id.cs` | 1 of 1 | - |
| `Daemon/event_type_index_tests.cs` | 2 of 2 | - |
| `ignoring_indexes_on_event_store_tables.cs` | 7 of 7 | - |
| `EventGraphTests.cs` | 10: the default of the unique index, the four on the naming style, `build_event`, `add_event_directly`, `register_event_types_and_retrieve`, `find_event_by_event_type_name`, `generic_add_event_type_registers_the_same_mapping_as_the_type_overload` | two defaults came with the second push; `switch_to_quick` is `EventExclusiveLockOptionTests.the_append_mode_and_the_lock_are_on_the_options_and_rich_is_refused`, and `switch_to_quick_and_back_to_rich` has no twin, `RICH` being refused; the rest are the daemon's, the archiving node's and settings the JVM does not have |
| `EventMappingTests.cs` | 1 of 1 | - |
| `Bugs/EventTypes/Bug_3880_able_to_use_different_event_types_with_same_name.cs` | the theory, for the smarter and the full style | - |
| `Bugs/EventTypes/Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload.cs` | `classic_naming_raw_event_types_round_trip_correctly` | the two that fold the events through a projection's overloads are ported with #46 (`LiveAggregationTests`) |
| `Bugs/EventTypes/Bug_4680_upcaster_shadowed_by_typed_append.cs` | `alt_mapping_swap_still_works_when_no_upcaster_registered` | the upcasters: the event versioning node |
| `Bugs/EventTypes/Bug_1069_using_generic_event_types_because_why_not.cs` | 2 of 2, with a class of its own for each type argument | - |
| `Bugs/EventTypes/Bug_2465_make_event_serialization_strategy_be_lazy.cs` | 1 of 1 | - |
| `appending_events_workflow_specs.cs` | `can_establish_the_tombstone_stream_from_scratch`, `can_re_run_the_tombstone_stream` and `exercise_tombstone_workflow_async`, each for Guid ids and string keys (`EventTombstoneTests`, schema `events_tombstones`) | `can_fetch_stream_async`: the reads node (a stream's state); `can_insert_a_new_stream` and the two on `UpdateStreamVersion`: operations of the rich append, which the JVM does not have; the profiles other than the store's one mode: `Quick` with its push, conjoined tenancy with #49 (the three tests again, for a session of a tenant) |
| `Bugs/AppendConcurrency/Bug_5454_start_stream_sequence_gap.cs` | 3 of 3, under both modes (`EventTombstoneTests` and its `Quick` leaf; the collision that draws nothing also in `EventQuickAppendTests`) | - |
| `Bugs/AppendConcurrency/Bug_5454_per_event_route_sequence_gap.cs` | 2 of 2, the `qwst` and the `quick` row of each theory | the other rows are configurations the JVM does not have (strict identity, archived-stream partitioning, the conjoined one among them) |
| `Bugs/Appending/Bug_2260_tombstone_events_violate_streamid_version_uniqueness.cs` | 1 of 1, for both identities | - |
| `Bugs/Appending/Bug_2289_tombstone_events_violate_seq_id_uniqueness.cs` | 1 of 1; where the C# reads the first raw event by LINQ, the rows are read | - |
| `Bugs/EventTypes/Bug_3874_able_to_read_archived_and_tombstone_from_older_names.cs` | `write_then_read_tombstone`, also by a store that never wrote one | `write_then_read_archived`: the archiving node; `reproduction`: the daemon's |
| `Bugs/Bug_5688_cancelled_save_leaves_transaction_open.cs` | `failed_save_on_a_caller_owned_transaction_does_not_wait_on_itself`, through the command pipeline on a caller-owned transaction | the three on a cancelled save: a JVM save takes no cancellation token |
| (the JVM's own, #43) | `EventTombstoneTests`: the tombstone's row and its stream's against Marten's measured ones, no metadata on a tombstone, the alias under the full style, no number filled twice, no tombstone stream for a save that succeeds, a tombstone stream per store. `EventTombstoneBackgroundTests` (`events_tombstones_background`): the close waiting for a write in flight and interrupting one that is stuck, a closed store, the four attempts, the observer, the cleaners waiting, the failed saves of many threads. `EventRefusedSequenceTests` (`events_refused_sequences`, #54): the tombstones for each kind of refusal by the server behind an append. `EventUnfilledSequenceTests` (`events_unfilled_sequences`): the same refusals on a connection that does not unwrap, with the gap and the observer told, and what tells the observer nothing. `EventSequenceSafetyTests` (`events_sequence_safety`, #54): which pages take the handler, and that no tombstone lands on a number the store was not told: savers side by side, replaced attempts, a commit nobody heard of, a backend that dies. Each also under `Quick` | - |
| (issue #1) | `EventInjectionRegressionTests`: a stream key on every call that takes one, an event type name, a header name and every metadata value, a tenant id, each with hostile text, stored and read back unchanged with the tables intact | - |

The `Quick` append mode and the exclusive lock (#43), in `EventQuickAppendTests.kt` (schemas `events_quick_append`,
`events_quick_append_time_zone`, `events_exclusive_lock_option`), beside the `Quick…` leaves of the classes above:

| Marten (`src/EventSourcingTests` unless said) | Ported | Not ported, and where it goes |
|---|---|---|
| `Bugs/Schema/Bug_6418_quick_append_timestamp_on_non_utc_session.cs` | 1 of 1, for both identities, on sessions in `Europe/Berlin` | - |
| `QuickAppend/quick_append_end_to_end.cs` | the two named in the table above | - |
| `Bugs/AppendConcurrency/Bug_5454_per_event_route_sequence_gap.cs` | the `quick` row of both theories | above |
| `EventGraphTests.cs` | `switch_to_quick` | above |
| (the JVM's own) | the function's form under `Quick` and under the exclusive lock; a start as the stream's row and an insert per event, counted in the composite's text; an append and an append that starts its stream as one call of the function; the lock statement ahead of a start and an append in one save; a start's and an append's timestamps, from the clock and from the application; the metadata columns of a start; a start of a stored stream that draws nothing; a start the server refuses and a collision behind another start, each with its sequences filled (#54); the events of a failed start drawing new sequences at the next save; the mode changed and changed back over rows, with the assert's note; an append behind a key-share lock under each lock; the lock turned on and off | - |

The reads (#44), in `EventStreamReadTests.kt` (schema `events_stream_reads`, and `events_stream_reads_quick` for
its `Quick` leaf; the wire counts are `EventStreamReadRoundTripTests`, in `events_read_round_trips`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `fetching_stream_state.cs` | `bug_705_order_of_operation`, `other_try`, `can_fetch_the_stream_version_and_aggregate_type` for Guid ids and for string keys, `call_fetch_stream_state_on_new_stream`; `can_fetch_the_stream_version_through_batch_query` and `can_fetch_the_stream_events_through_batch_query` for Guid ids and for string keys (`EventBatchedReadTests`) | the `_async` twins are the same tests on the JVM |
| `fetch_a_single_event_with_metadata.cs` | 3 of 3 (`fetch_in_batch_query` in `EventBatchedReadTests`) | - |
| `fetching_stream_query_plans.cs` | 8 of 8 (`EventBatchedReadTests`) | - |
| `event_storage_stream_state_selector.cs` | 2 of 2: the columns of the row against the state, and the statement's text as the observer hears it | - |
| `Bugs/Bug_2011_streams_should_be_getting_correct_timestamp.cs` | 1 of 1 | - |
| `empty_stream_identity_is_not_a_wildcard.cs` | `fetching_the_empty_guid_reads_only_that_stream` was ported with #43; `the_batched_fetch_of_the_empty_guid_reads_nothing_when_there_is_no_such_stream` and `the_batched_fetch_of_an_empty_or_null_key_reads_nothing` for the empty key (`EventBatchedReadTests`) and `the_batched_fetch_latest_of_an_empty_or_null_key_does_not_fold_the_whole_store` (#48, `FetchLatestRegressionTests`) | a null key is the language's refusal |
| (the JVM's own) | each bound as Marten was measured to read it (zero, negative, past the end, a window that ends before it starts), the timestamp bound inclusive, cut to the microsecond, combined with the versions and beyond the years a column holds; the same for a string key; a query session, a lightweight and an identity session; a read not seeing the session's pending events; a closed session; the state of an untyped stream, of a type nobody knows and of an archived stream; a skipped event left out of its stream and loaded by its id; the other identity's id; a loaded event against the same row from the stream; a typed load of another type, of a supertype, and by a store that never registered the type; a row with no stored class name on every read, and a row of a type nobody knows; the tombstone stream read as any stream, for both identities; a store with no event tables under each `autoCreate` | - |
| (the JVM's own, the batch and the plans) | `EventBatchedReadTests` (schemas `events_batched_reads` and `events_batched_reads_quick`; the wire counts are `EventBatchedReadRoundTripTests`, in `events_batched_read_round_trips`): every bound in a batch against the session's own read, for both identities; a batched event against the session's, column for column; events and a document in one batch on every kind of session; the session's pending events neither read nor saved; an archived stream; a row nobody can make an event of failing the execute; the other identity's id; a result before the batch ran and a read added after; a closed session; a plan of the application's own alone and in a batch; the stream plans with every bound alone and in a batch; a batch on a store with no event tables under each `autoCreate` | - |

The queries (#44), in `EventQueryTests.kt` (schemas `events_query` and `events_query_quick`; every read under
conjoined tenancy is `EventReadTenancyTests`, in `events_read_tenancy`; the wire counts are
`EventQueryRoundTripTests`, in `events_query_round_trips`, and for a load under conjoined tenancy (#47)
`EventReadTenancyRoundTripTests` and `KeyedEventReadTenancyRoundTripTests`, in `events_read_tenancy_round_trips`
and `events_read_tenancy_round_trips_keyed`):

| Marten, JasperFx | Ported | Not ported, and where it goes |
|---|---|---|
| Marten `DocumentDbTests/Metadata/event_diagnostics_metadata_filter_tests.cs` | 7 of 7: the theory over the eight combinations of the three metadata filters, the unmatched value, the three refusals by name, the refusal beside filters the store has, and the composition with the type and the stream | - |
| Marten `EventSourcingTests/Explorer/event_store_explorer_tests.cs` | `query_events_honours_event_query_tenant_id_on_conjoined_store` (`EventReadTenancyTests`) | the rest is the explorer's, with CritterWatch |
| Marten `TenantPartitionedEventsTests/ReadQuery/read_query_deferred_items.cs` | `QueryEventsAsync_pages_only_within_the_querying_tenant` (`EventReadTenancyTests`), on conjoined tenancy | Marten's managed tenant partitions: `partitioning-tenancy` |
| JasperFx `EventTests/EventQueryTests.cs` | 10 (`:jasperfx:test`, `EventQueryTests.java`): the specified filters, paging as no filter, the baseline, the guard rail's message, the combined type names | the facts on the two tag spellings are ported with #51; the two JSON round trips: `jasperfx` has no serializer |
| Marten `EventSourcingTests/Dcb/event_query_tag_*`, `event_query_command_end_to_end.cs` | [`DCB.md`](DCB.md#martens-tests) (#51) | the command line |
| (the JVM's own, #47) | `EventReadTenancyTests`: an event loaded by its id, with and without its type, alone and in a batch, by a query session and a document session of its own tenant, of another tenant, of a tenant nobody wrote as and of the default tenant, for Guid ids and string keys, an event of the default tenant among them; a session nested with `forTenant`; two events of one id under two tenants; the statement's text and a hostile tenant id, which is only ever bound; single tenancy unchanged, whatever the session's tenant | Marten 10.7.0 has no such filter (JasperFx/marten#6464) |
| (the JVM's own) | the two statements as Marten writes them, in one composite; one type compared and several as an array; the default page of fifty; a page number below one; a page past the end, an offset beyond an `int`, a page of size 0; a negative page size; a Guid in each form .NET reads; a text of the other identity for both identities, sending nothing; a key as it is; a time cut to the microsecond and beyond the years a column holds; sequence bounds at the extremes; a queried event against the same row from a stream read, with its metadata; archived events left out; a skipped event and tombstones returned; a row of a type nobody knows; the tenant filter on a single-tenanted store; every kind of session; the session's pending events; a closed session; a store with no event tables under each `autoCreate`; under conjoined tenancy a stream, its state, an event by id, a batch and a query, with the statements; `GuidTextTests` against 90 texts measured on .NET 10 | - |

Live aggregation within bounds and strong-typed aggregate ids (#46), in `LiveAggregationTests.kt` (schemas
`events_live_aggregation` and `events_live_aggregation_quick`; the wire counts are `LiveAggregationRoundTripTests`,
in `events_live_aggregation_round_trips`) and `StrongTypedAggregateIdTests.kt` (`events_strong_typed_ids` and
`events_strong_typed_ids_quick`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `Aggregation/aggregate_stream_returns_null_if_the_aggregate_is_null_at_that_point_in_stream.cs` | 4 of 4. Its projections decide by `DetermineAction`, which the JVM does not have; their twins are an explicit `evolve` that answers null where Marten's answers `ActionType.Delete` | - |
| `Aggregation/when_finding_the_last_good_aggregation.cs` | 4 of 4 | - |
| `Aggregation/when_doing_live_aggregations.cs` | 2 of 9: `when_requesting_an_aggregate_for_an_invalid_version` and the same with string identifiers | three fold events held in memory through the generated aggregator, with no store: their twins are the generator's own tests; the four with an asynchronous `Create` or `Apply` taking a session are a later push of this node |
| `Aggregation/time_travelling_samples.cs` | 1 of 1 | - |
| `Aggregation/aggregate_stream_into_samples.cs` | 1 of 1, and `AggregatingEmptyStreamIntoStateShouldNotReturnNullButState`, which Marten has as a sample that is no fact | - |
| `Aggregation/live_aggregation_without_an_aggregate_identifier.cs` | 2 of 2. The aggregate carries `@Aggregate`: the KSP processor takes a class with handlers and no id member only when it is marked | - |
| `Bugs/EventTypes/Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload.cs` | the two that aggregate (the third with #43) | - |
| `schema_object_management.cs` | `should_not_create_tables_for_live_aggregations_when_registered_directly` | the rest is the schema nodes' |
| `Aggregation/using_guid_based_strong_typed_id_for_aggregate_identity.cs`, `using_string_based_strong_typed_id_for_aggregate_identity.cs` | 3 of 4 each: live, inline, and `use_fetch_for_writing` for its `Inline` and `Live` rows | the `Async` row and `can_utilize_strong_typed_id_with_async_aggregation`: `daemon-core` |
| `ScenarioAggregateAndRepository` (`scenarios/`) | `CanStoreAndHydrateAggregatePreviousVersion` (`ScenarioAggregateAndRepositoryTests`), which waited for a version bound | - |
| (the JVM's own) | a state with `fromVersion` and the other bounds; a state returned untouched when no event is in the bounds; a time before the stream and after it; the last known aggregate of a stream that never had one; a `long` version member and a read-only id; a declared stream id type within every bound, and an undeclared type refused; the other identity's id refused; a strong-typed id and the version written to an aggregate that leaves them alone, and the snapshot loaded by the wrapped id only; every form one round trip | - |

Handlers that are asynchronous, read through the session or take the wrapper, and explicit code (#46, second
push), in `AggregationHandlerTests.kt` (schema `events_aggregation_handlers`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `Aggregation/when_doing_live_aggregations.cs` | the other 7 of 9: `sync_apply_and_default_create`, `sync_apply_and_specific_create`, `async_create_and_apply_with_session`, `using_sync_value_task_with_otherwise_async_create`, `async_create_and_sync_apply`, `sync_create_and_async_apply`, `using_event_metadata`. Marten folds events held in memory through the projection's aggregator; here the projection is registered `LIVE` and the events are a stream of the store, so the session a handler gets is the store's | - |
| `Projections/using_explicit_code_for_live_aggregation.cs` | 4 of 4 | - |
| `Aggregation/explicit_code_for_aggregation_logic.cs` | `use_strong_typed_guid_based_identifier`, `use_strong_typed_string_based_identifier` | `use_inline_asynchronous` and `use_inline_synchronous` are a multi-stream projection ([`PROJECTIONS.md`](PROJECTIONS.md#martens-tests)); the five on `StartAndStopProjection` decide by `DetermineAction` with `ActionType.StoreThenSoftDelete` and `UnDeleteAndStore`, which an `evolve` cannot say (below) |
| `Aggregation/using_apply_metadata.cs` | `apply_metadata`, `apply_metadata_on_record`, and the `Live` and `Inline` rows of `use_with_fetch_for_writing` and `use_with_fetch_for_writing_for_specific_version` and, with #48, of `use_with_fetch_latest` | the `Async` rows: `daemon-core` |
| `Aggregation/aggregate_stream_samples.cs` | 1 of 1 | - |
| (the JVM's own) | a projection's `evolveAsync` completing on another thread, live, inline, within bounds, onto a state and to the last known aggregate; what a `CompletionStage` and a `suspend` handler throw, as thrown, with nothing written by the inline save; a handler reading through the identity map of the session it runs in; `SuspendEvolverTests` (`:jasperfx-kotlin:test`): the stage of a handler that never suspends, of one that does, of a null and of a failure | - |

Fixed with them, in the KSP processor: two `apply` overloads on `EventEnvelope<V1.Created>` and
`EventEnvelope<V2.Created>` were read as one handler (the analyzer compared signatures without their type
arguments), so the second was never called. `JvmConventionTests` holds it.

The life of a snapshot and of a live aggregate (#46, third push), in `SnapshotLifecycleTests.kt` (schema
`events_snapshot_lifecycle`):

| Marten (`src/EventSourcingTests`) | Ported | Not ported, and where it goes |
|---|---|---|
| `Projections/inline_snapshot_reads_when_starting_streams.cs` | 5 of 5 (the string-keyed streams of several tenants with #49), each for both values of `useIdentityMapForAggregates`: the reads of the snapshot's table are counted in the composites the store sent, as Marten counts Npgsql's commands | - |
| `Projections/stream_aggregation.cs` | 5 of 5 that Marten runs: `create_with_static_create_method` (a `suspend` `create` that reads through the session), `create_with_private_constructor`, `create_with_event_constructor`, `use_immutable_apply`, `stream_id_is_set` | `stream_id_is_set_as_string` is skipped in Marten |
| `Projections/inline_aggregation_with_private_constructor.cs` | `run_inline_aggregation_with_private_constructor` (its seven views; `[JsonConstructor]` is Jackson's `@JsonCreator`), `an_aggregate_with_a_private_parameterless_constructor_runs_it_and_its_initializers`, `an_aggregate_with_a_protected_parameterless_constructor_runs_it_and_its_initializers` | the four that pin an aggregate built with no constructor run (`…_is_built_without_its_initializers`): the JVM never builds one, and `ConstructionTests` in `jasperfx-ksp` holds what it does instead |
| `Projections/inline_aggregation_with_non_public_setter.cs` | `run_inline_aggregation_with_protected_id_setter` | `run_inline_aggregation_with_private_id_setter`: a Kotlin `private set` declares no setter, so the id is a read-only member (`a_snapshot_with_a_read_only_id_is_stored_under_the_id_its_projection_gave_it`) |
| `Projections/inline_aggregation_with_base_view_class.cs` | `run_inline_aggregation_with_base_view_class`, `run_inline_aggregation_with_base_class_and_id_overloaded` | `…_and_id_overloaded_with_new`: the same declaration in C#; Kotlin has the override alone |
| `Projections/inline_aggregation_with_custom_projection_configuration.cs` | `does_delete_document_upon_deleted_event`, with `@DeleteOn` on the type | `does_call_custom_projection_configuration`: [`PROJECTIONS.md`](PROJECTIONS.md#martens-tests) |
| `Projections/using_non_concrete_types_in_projections.cs` | 2 of 2: an `apply` for an interface beside one for a class, live and inline | - |
| `Aggregation/using_event_filtering_within_inline_aggregations.cs`, `Projections/inline_aggregation_by_stream_with_multiples.cs` | in `SnapshotLifecycleCompliance` and `AggregationConventionCompliance` since #8 | - (the `Conjoined` row of `run_multiple_aggregates_sync` with #49, `ConjoinedEventTenancyTests`) |
| (the JVM's own) | an ending event in the middle of a stream and of a save, live and inline; a soft-deleted conventional snapshot marked by an ending event and brought back by a later one with what it held. Each is Marten's answer, measured (`AggregationEdgeInteropTests`) | - |

Which method an event reaches is in `jasperfx-ksp`: `JvmConventionTests` (four tests of the two paths, of a class
ahead of an interface and of `Any` last).

The compliance facts (JasperFx 3.35.0, [the ledger](COMPLIANCE_LEDGER.md)): `LiveAggregationCompliance` 7 of 7 (four with #46),
`EventAppendCompliance` 11 of 11 (4 with #8, 6 with #43, the conjoined one with #49), `ConjoinedEventTenancyCompliance` 15 of 26 (#49; five are `event-linq-queries`'s, two `stream-lifecycle`'s, two `rebuilds`', one `daemon-core`'s and one `subscriptions-side-effects`'), `StringStreamIdentityCompliance` 20 of 21 (6, 5, the four that
read a stream's state or a bounded stream with #44, the aggregate at an earlier version with #46, and the four on the fetches with #48; the last archives a stream), `StreamReadCompliance` 11 of 11, `StreamQueryPlanCompliance` 7 of 7
(each theory alone and in a batch), `EventQueryCompliance` 52 of 53 (33 with #44, the tags with #51, and one is about the input of JasperFx's
`event-query` command, `diagnostics-explorer`'s; `filters_by_causation_id` sets the session's causation id where the C# fact starts an `Activity`)
and `DocumentSessionEventsCompliance` 5 of 5 (#44; the second on `PendingStreamActionsCompliance`'s store, the document
fixture with string keys), `EventFailureCategoryCompliance` 6 of 6 (the exclusive
fetch with #48), `StreamIdentityGuardCompliance` 9 of 12 (the two on live aggregation with #46, three on the fetches with #48; three on compacting are
`stream-lifecycle`'s; of the two rows of each theory over a key the JVM has the empty key, a null key being the
language's refusal), `PendingStreamActionsCompliance` 8 of 9 (the ninth is the document node's),
`SnapshotLifecycleCompliance` 11 of 15 (one with #48; four are `daemon-core`'s),
`StringIdentitySingleStreamCompliance` 6, `EventMetadataCompliance` 23 of 23 (the typed event wrapper with #44),
`EventTypeMappingCompliance` 5 of 5 (the two that aggregate live with #46), `AggregationConventionCompliance` 10 of
10 for the Live and Inline rows of each theory (#46; the Async row is `daemon-core`'s) and
`StrongTypedIdentityCompliance` 11 of 12 (two with #46, nine with #48, one of them less its `Async` row; one is
`daemon-core`'s), `SelfAggregatingEvolveCompliance` 8 of 8 (#46: a type's own `evolve`
and `evolveAsync`, mutable and immutable, inline and live), `AutoDiscoveredAggregateCompliance` 1 of 2 (#46: an
unregistered type aggregated live; the fact that asks the store for it at startup is out of scope, below),
`FetchForWritingCompliance` 24 of 28 (10 with #8, 14 with #48; inline and live, Guid ids and string keys, both rows of
each theory; four are `daemon-core`'s), `FetchLatestCompliance` 12 of 17 (#48; five are `daemon-core`'s) and
`AlwaysEnforceConsistencyCompliance` 11 of 11 (#48). The event half of the compliance fixture is
`EventStoreComplianceSuite` ([porting](COMPLIANCE_PORTING.md)).

## What is measured

- `:marten:test --tests '*EventAppendTests*'`: the event statements ahead of the document's in one composite and one
  request; one lock statement for a save of several streams; the row a start writes; a refused save leaving both
  tables exactly as they were, for both stream identities, and keeping the session's streams; a save that failed
  behind its append leaving no row of its own and a tombstone at each number it drew.
- `:marten:test --tests '*EventAppendTests*'` also: a before-save listener that appends to a stream of the save,
  starts a stream or appends through a handle is refused, with nothing written and the save's work kept for the
  next save; a document it stores is saved; after the save the session appends as before.
- `:marten:test --tests '*EventRoundTripTests*'`: counted on the wire, over one connection: a save of events and a
  document is the composite and the `COMMIT`, however many streams it writes; a read of a stream and a live
  aggregation are one round trip each.
- `:marten:test --tests '*LiveAggregation*'` (#46): each form of `aggregateStream` and
  `aggregateStreamToLastKnown` against rows written under both append modes, for both stream identities, and
  counted on the wire over one connection: every form is one round trip, whether it finds a stream or not, with a
  state, with every bound, and by a declared stream id type; a document session takes the connection for the
  aggregation and gives it back; and no document table exists for a type that is only aggregated live.
- `:marten:test --tests '*AggregationHandlerTests*'` (#46): each kind of handler (a `suspend` function, one
  returning a `CompletionStage`, a projection's `evolveAsync`, a conventional method taking the wrapper, a session)
  through the real store, live, inline and through a fetch for writing; a failure as thrown, with nothing written.
- `:marten:test --tests '*SnapshotLifecycleTests*'` (#46): a start reads no snapshot and an append reads it once,
  counted in what the store sent; an aggregate built through a private, a protected or an event constructor; an
  id declared on a base class; an ending event in the middle of a save.
- `:interop:test --tests '*AggregationEdgeInteropTests*'` (#46): 135 streams folded live, at each version and to
  the last known aggregate by Marten 10.7.0 and by the JVM, and for the inline kinds the snapshot's row after each
  save: the same answers and rows. Marten's answers are written to `build/spike-results/aggregation-edge-interop.md`.
- `:interop:test --tests '*AggregationInteropTests*'` (#46): on four configurations (both stream identities, both
  append modes), 12 streams Marten wrote, 12 the JVM wrote and 24 both wrote in turn, each read by both runtimes
  within every bound, with the snapshot's row after each save: no difference. Both discover the strong-typed
  id as a tag type since #51 (`build/spike-results/aggregation-interop.md`).
- `:marten:test --tests '*StrongTypedAggregateId*'` (#46): the wrapped id on a live aggregate, on an inline
  snapshot loaded by the wrapped id and brought forward by a later append, and on the aggregate of a fetch for
  writing, under both append modes and for both stream identities.
- `:marten:test --tests '*EventStreamRead*'` (#44): each read against rows written under both append modes, and
  counted on the wire over one connection: a stream with or without bounds, a stream's state, an event by its id
  with or without its type, each one round trip whether it finds anything or not, on a query session and on a
  document session, which takes the connection for the read and gives it back.
- `:marten:test --tests '*EventBatchedRead*'` (#44): a batch of nine event reads, two of them plans, and a document
  load is one round trip on one checkout of the connection, and enlisting sends nothing; a stream plan alone is
  one round trip.
- `:marten:test --tests '*EventQuery*'` (#44): a query is one round trip whatever its filters, on a query session
  and on a document session, which takes the connection and gives it back; a stream filter of the other identity
  and a refused query send nothing.
- `:interop:test --tests '*EventReadInterop*'` (#44): the same reads by both runtimes of the same rows, alone, in
  one batch and through the stream plans, and 39 queries over the events of every stream (the total, the page as
  reported and the page's events by id, or the same refusal), in ten store configurations
  (`build/spike-results/event-read-interop.md`).
- `:interop:test --tests '*EventReadTenancyInterop*'` (#44): the same reads under conjoined tenancy, for both stream
  identities, by a session of each of two tenants and of the default tenant on both runtimes, over one stream id
  each tenant has a stream of (`build/spike-results/event-read-tenancy-interop.md`). The loads of one event are
  the read that differs (#47): Marten answers 30 of 30 loads and 12 of 12 by type whatever the session's tenant,
  the JVM the 10 of the session's own tenant, alone and in a batch.
- `:interop:test --tests '*TenantScript*'` (#49): sessions of two and three tenants run call by call by Marten 10.7.0 and
  by the JVM, on streams either wrote, for Guid ids and string keys: 34 scripts and 896 calls on each of the four
  conjoined shapes, 32 and 837 on each of two with single tenancy; the tombstones of a save that failed for two
  tenants; Marten's calls by cost (`build/spike-results/tenant-script-interop.md`).
- `:marten:test --tests '*ConjoinedEventTenancyTests*'` (#49): each read and fetch of a tenant is one round trip, the
  save of two tenants' handles the composite and its commit, and one more to read both their snapshots after plain
  appends, for both stream identities and under both append modes.
- `:marten:test --tests '*EventReadTenancyRoundTrip*'` (#47): under conjoined tenancy a load is one round trip
  whether the event is the session's tenant's, another tenant's or nobody's, with or without its type, and a
  batch of three loads is one, for Guid ids and string keys, over one connection.
- `:interop:test --tests '*EventSlice*'`: the rows of either runtime column by column, both appending at once and
  in turn, Marten's two refusals of a version a JVM append has passed, and an alias the reader has not registered
  (`build/spike-results/event-slice-interop.md`); what Marten itself writes for the slice, what it leaves
  after a save that failed behind its append, what it does with a snapshot type stored before any event, and with
  what a before-save listener sets and appends (`build/spike-results/event-slice-marten-rows.md`).
- `:interop:test --tests '*FetchScriptInteropTests*'` (#48): thirty sessions of fetches, appends and saves run call by
  call by Marten 10.7.0 and by the JVM, each on a stream either runtime wrote, for an aggregate kept inline and one
  folded live, with Guid ids and string keys: the versions, the aggregates, the refusals, the commands against the
  round trips, and the rows left are the same (`build/spike-results/fetch-script-interop.md`). A read costs Marten the
  commands it costs the JVM round trips (one, or none for an aggregate the session holds); a save costs the JVM no more.
- `:marten:test --tests '*FetchLatestRoundTripTests*' --tests '*FetchManyForWriting*' --tests '*Batched*Fetch*'` (#48):
  the round trips of each call over one connection: a latest or a projected aggregate one, or none after a fetch for
  writing; several streams, and a batch of fetches with other reads, one; `writeToAggregate` three with its commit.
- `:marten-javac-it:test --tests '*PlainJavaFetchTests*'` (#48): every call of the fetch contract from plain Java.
- `:marten-javac-it:test --tests '*PlainJavaEventTests*'`: every call from plain Java, with an explicit `evolve`,
  and an inline snapshot registered and loaded from plain Java; `appendExpectingVersion` with an `int`, an
  `Integer`, a `long` and a `Long`, with the events one by one and as a collection, `appendOptimistic`,
  `appendExclusive`, and the guard on what is handed over as an event: a number, a text, an id or a flag, and a
  collection among the events one by one (`append(id, event, List.of(event2))`), with a collection of events and
  an array of them stored event by event.
- `:marten:test --tests '*VersionedAndLockedAppend*' --tests '*AppendEventsOptimisticOrExclusive*' …` (the classes
  of `VersionedAndLockedAppendTests.kt`): the version each call sends, the refusals at the call and at the save
  with nothing written, the lock of an exclusive append (held until the save, given up by a close, a second
  session then taking it; a writer that waits out its command timeout refused, with the driver's transaction state
  idle when its connection goes back), writers of four kinds on one stream and sessions appending to the same
  streams in opposite orders never deadlocking, a start race lost as a collision, a save refused on its
  expected version drawing no sequence, and the guard on every call that takes events and through a handle (a
  scalar, a collection among the events, a collection inside a collection; nothing queued, no type registered).
- `:interop:test --tests '*EventLockedAppendInteropTests*'`: each runtime's append that names a version, optimistic
  append and exclusive append against the other's writer, for both stream identities
  (`build/spike-results/event-locked-append-interop.md`).
- `:marten:test --tests '*StreamIdentityGuardTests*' --tests '*EventReadFailureTests*' --tests
  '*AppendToArchivedStreamTests*' --tests '*MandatoryStreamTypeBehaviorTests*'` (#43's second push): the refusal of
  each call that names a stream of the other identity, with nothing queued; a read of the empty id reading that
  stream only; the two read failures with the row's sequence, type, stream and tenant, through a read, a live
  aggregation and a fetch for writing; an archived stream's refusals in the function's order, with nothing
  written; both refusals of a store that asks every stream for its type, the append that declares its type, and
  the tombstone that fills the number a refused append drew.
- `:marten:test --tests '*EventTombstoneTests*' --tests '*EventTombstoneBackgroundTests*' --tests
  '*EventUnfilledSequenceTests*'` (#43's fourth push): every column of a tombstone and of its stream's row for both
  stream identities; `last_value` of the sequence against the highest stored `seq_id` after each kind of failed
  save whose numbers are known; the write waiting behind a caller-owned transaction and landing after its
  rollback, with the failed save returning in under two seconds; the close returning only once a held write is
  stored, and within twice the command timeout when the write is stuck; the four attempts counted at the data
  source; and, for each kind of refusal by the server on a connection that does not unwrap, the two numbers drawn
  and held by no row, with the observer told the count and the SQLSTATE.
- `:weasel:test --tests '*AnswerKeeperTests*'` (#54): the bytes sent by the handler and by the ordinary path compared for
  every kind of value under twelve settings of the driver, and for each shape of page; the answers handed to the
  operations; each case that takes the ordinary path, with the page sent once; the command timeout, and a cancel that
  arrives late.
- `:marten:test --tests '*RefusedSequence*' --tests '*UnfilledSequence*' --tests '*SequenceSafety*'` (#54): each kind of
  refusal with its numbers filled, and with the gap where the connection does not unwrap; the rule, by save and by page;
  and that every number drawn by savers side by side is a live event's, a tombstone's or told to the observer.
- `:interop:test --tests '*RefusedSaveInteropTests*'` (#54): five kinds of refusal under both append modes, with two
  tags on each event: the same exception, the same tombstones, tags and version rows from either runtime, no gap from
  either, and a .NET process that has had no failed save reading the JVM's tombstones and appending behind them
  (`build/spike-results/refused-saves-interop.md`).
- `:interop:test --tests '*EventTombstoneInteropTests*'`: the tombstone rows of both runtimes compared as JSON of
  every column, under five configurations (Guid ids, string keys, the full naming style, every metadata column for
  both identities); a .NET process with no failed save reading the JVM's tombstone stream as
  `JasperFx.Events.Tombstone`, and a JVM store that wrote none reading Marten's; each appending past the other's;
  and the save the server refuses behind its append on both: two tombstones from each, and the JVM's gap on a
  connection that does not unwrap
  (`build/spike-results/event-tombstones-interop.md`).
- `:marten:test --tests '*EventQuickAppend*' --tests '*EventExclusiveLockOption*' --tests '*Quick*'` (#43's
  `Quick` push): the function's parameters and body under each mode and each lock, read from the catalog; the
  statements of a `Quick` start counted in the composite's text, with one round trip for a start and appends
  together; the timestamps of a start and of an append against the store's clock, the application's value and
  the server's time, on sessions in another time zone too; a start of a stored stream leaving the sequence where
  it was; the two refusals by the server behind a start, with a tombstone at each number drawn; the mode and the lock changed over rows, every column compared before and after; an append
  behind a key-share lock stored at once under the default lock and timing out under the exclusive one; and the
  classes Marten runs per append mode, under `Quick` and with the exclusive lock.
- `:interop:test --tests '*EventQuickAppendInteropTests*'`: the schema both ways on eight shapes with the
  function's catalog form, the rows and the timestamp rule of both runtimes, each over the other's stream, the
  key-share lock under each setting for both, and a failed `Quick` start on both
  (`build/spike-results/event-quick-append-interop.md`).
- `:marten:test --tests '*WrappedStreamIdReadTests*'` (#44): each read by a declared type against the read by the
  value it wraps, alone, in a batch and as a plan, for both identities; one round trip each; every value that is
  no stream id refused before anything is sent.
- `:marten:test --tests '*WrappedStreamIdTests*'`: the rows of a stream named by a declared type against the rows
  of the same calls with the value it wraps; every call that writes; each call shape that leaves the stream id out
  refused with nothing written; what is refused when the store is built.
- `:interop:test --tests '*EventLockedAppendInteropTests*'` also: a stream Marten archived refusing the JVM's
  appends and Marten's own; and an append refused for an expected version below its events, whose events
  Marten's next save stores and the JVM's does not (four scenarios, both identities; JasperFx/jasperfx#1519
  turns Marten's half round).
- `:marten:test --tests '*RefusedExpectedVersion*'`: the session after such a refusal (nothing of the call
  pending, an earlier plain append kept, no event type registered), what a later save writes, and the starting
  version of an accepted call.
- `:marten:test --tests '*EventMetadataTests*' --tests '*EventMetadataCompliance*'` (#43's third push): for each
  of the sixteen combinations of the metadata settings and both stream identities, the columns a save writes from
  the session and from an event's own values, the function's argument list, and the store's model against the
  function it wrote; a store with other settings refused with nothing dropped, and the move between settings by
  dropping the function, with the rows kept and one function of the name.
- `:marten:test --tests '*EventIndexOptionTests*' --tests '*EventTypeMappingTests*' --tests
  '*EventTypeMappingCompliance*'`: the two optional indexes and what the unique one refuses, an ignored index
  surviving a migration and an unignored one dropped, on every event table Marten hands the list to; each naming
  style, the style in force at a type's own registration, the mapping calls, two types under one name read back
  as their own classes, a row with no stored class, a renamed class, a sealed family, and a store that never saw
  a type.
- `:marten:test --tests '*EventInjectionRegressionTests*'`: hostile text as a stream key on every call that takes
  one, as an event type name, as a header name and every metadata value, and as a tenant id, stored and read back
  unchanged with the tables intact.
- `:interop:test --tests '*EventMetadataInteropTests*'`: the thirty-two store configurations (sixteen combinations,
  two identities) against Marten: the schema both ways, the metadata columns of the same stream written by each,
  and each reading the other's (`build/spike-results/event-metadata-interop.md`).
- `:interop:test --tests '*EventNamingInteropTests*' --tests '*EventIndexInteropTests*'`: the names both runtimes
  store under the classic style with mapped names, the smarter style and the full style, each reading the other's
  events as its own types; the unique index refusing a second event of one id from either runtime; an ignored
  index left alone by both migrations (`build/spike-results/event-naming-interop.md`, `event-index-interop.md`).
- A throwaway .NET console outside the tree (Marten 10.7.0, JasperFx.Events 3.38.1): Marten's read of an event
  whose alias it has not registered, by what `mt_dotnet_type` holds (NULL: `System.InvalidCastException`,
  JasperFx/marten#6457).
- `:marten:test --tests '*InlineSnapshot*'`: the snapshot's row beside its stream's (`mt_version`, the JSON's
  `version`), the mapping a snapshot type is given and the one an ordinary document keeps, a refused save writing
  no snapshot, and counted on the wire: a start with a snapshot is the composite and the `COMMIT`; an append is one
  read of the save's snapshots, the composite and the `COMMIT`; an identity session that holds the snapshot reads
  nothing.
- `:marten:test --tests '*FetchForWriting*'`: the handle on both plans, the version checks at the fetch and at
  the save, `alwaysEnforceConsistency`, the lock of an exclusive fetch (held until the save, given up by a close,
  a second session then taking it; a writer that waits out its command timeout refused, with the driver's
  transaction state idle when its connection goes back), and counted on the wire: a fetch is one round trip on
  either plan, with an expected version and exclusively too; its save is the composite and the `COMMIT`; an inline
  fetch's save reads no snapshot; an exclusive fetch keeps the connection out until the save or the close.
- `:interop:test --tests '*EventFetchInteropTests*'`: the fetches both ways, the conflict on whichever loses, the
  expected version refused at the fetch by both, and an exclusive fetch by either making the other wait.
- `:marten:test --tests '*PipelineOnSessionsTests*' --tests '*HandlerRetryTests*' --tests
  '*ConflictRerunSettingTests*'`: the command pipeline, unchanged, on the event store's statements.
- `:interop:test --tests '*EventSnapshotInteropTests*'`: the snapshot rows of either runtime, each loading and
  going on from the other's (`build/spike-results/event-snapshot-interop.md`); schema parity on the two snapshot
  shapes is `SchemaParityTests`.
