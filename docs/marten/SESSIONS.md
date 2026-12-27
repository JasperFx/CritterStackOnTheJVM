# Sessions and the unit of work (#33)

A session is how an application reads and writes through a store: Marten's `IQuerySession` and `IDocumentSession`.
Work is queued on a session and written by `saveChanges()` as one unit of work: one composite statement, in one
round trip, in one transaction.

The reference for behaviour is Marten 10 (`Marten/Internal/Sessions`, `Services/SessionOptions.cs`,
`IDocumentSessionListener.cs`). The names are the JVM's own.

```java
DocumentStore store = StoreOptions.builder(dataSource).buildStore();

try (DocumentSession session = store.lightweightSession()) {
    session.queueSqlCommand("update app.totals set total = total + ? where id = ?", 5, id);
    session.queueOperation(new InsertOutboxMessage(message));   // any StorageOperation
    session.saveChanges();                                       // one composite, one round trip, one commit
}
```

## Rules

- **A session is not thread-safe.** One session belongs to one unit of work on one thread at a time. The store is
  the singleton; a session is cheap to open and is closed by its caller (`AutoCloseable`).
- **Opening a session opens no connection.** A connection is taken when the session first needs one.
- **A session exposes no connection and joins none** (#19, #20). There is no `session.connection` and no
  `forTransaction`. In a Spring application, `critterstack-spring`'s `TransactionBoundSession` is a session of the
  current `@Transactional` transaction (`docs/spring/README.md`); it is built on `JoinedSession`, which is for
  framework integrations.
- **No automatic dirty checking.** A document is written because it was stored, never because it changed.
- **`DocumentOperations` is a session without its save** (#50): every read and every call that queues work, Marten's
  `IDocumentOperations`. `DocumentSession` extends it, and a projection is handed one
  ([`PROJECTIONS.md`](PROJECTIONS.md#the-session-of-a-projection)).
- **`close()` discards.** Pending work that was never saved is dropped, and whatever the session holds is rolled back
  and released. Closing twice is harmless; a closed session refuses every call with `IllegalStateException`.

## Opening a session

Ten methods on `DocumentStore`. Each of the three kinds opens with no argument, a tenant id, or `SessionOptions`;
`openSession` takes the kind from the options. Isolation is an option, never a method name.

| Method | Gives |
|---|---|
| `lightweightSession()`, `(tenantId)`, `(options)` | a `DocumentSession` that tracks nothing: **the default kind** |
| `identitySession()`, `(tenantId)`, `(options)` | a `DocumentSession` with an identity map |
| `querySession()`, `(tenantId)`, `(options)` | a read-only `QuerySession` |
| `openSession(options)` | a `DocumentSession` with the options' `tracking` |

`lightweightSession(options)` and `identitySession(options)` replace the options' tracking, as Marten's do.
`querySession(options)` ignores tracking and listeners.

`SessionOptions` is immutable and built with `SessionOptions.builder()`; `SessionOptions.DEFAULTS` and
`SessionOptions.forTenant(id)` cover the common cases.

| Setting | Default | |
|---|---|---|
| `tracking` | `NONE` | `NONE` or `IDENTITY_ONLY`. There is no dirty tracking |
| `timeout` | the store's `commandTimeout` | the limit on each round trip; `Duration.ZERO` is no limit; negative is refused |
| `isolationLevel` | `READ_COMMITTED` | or `REPEATABLE_READ`, `SERIALIZABLE` (below) |
| `tenantId` | the default tenant | corrected by the store's `tenantIdStyle` |
| `allowAnyTenant` | off | lets the session use the default tenant when the store has `defaultTenantUsageEnabled` off |
| `concurrencyChecks` | `ENABLED` | read by the storage operations that check versions |
| `listener(...)` | none | this session's listeners, called after the store's |

## Isolation and what a session holds

| Level | Reads | `saveChanges()` | Held between calls |
|---|---|---|---|
| `READ_COMMITTED` | a pooled connection in autocommit, one round trip, returned | its own transaction on its own connection; re-run by the store's write retry rules, each attempt on a new connection | **nothing**, except after an exclusive fetch for writing or an exclusive append (below) |
| `REPEATABLE_READ`, `SERIALIZABLE` | on the held transaction | on the held transaction, **one attempt**, then commit | a connection and its transaction, from the first read until `saveChanges()` or `close()` |

A repeatable-read or serializable session has one snapshot: what it reads does not change while it is open. Its
save is never re-run, because a re-run would write decisions made on a snapshot that is gone (marten#5528); a
`40001` reaches the caller as `ConcurrentUpdateException`. After a save, committed or failed, the connection goes back
to the pool and the next call starts a new transaction and a new snapshot.

**The two cases where a read-committed session holds a connection: an exclusive fetch for writing and an
exclusive append.** `session.events.fetchForExclusiveWriting(…)` and `session.events.appendExclusive(…)` (#43) each
lock the stream's row with the statement that reads its version, and a lock lives as long as its transaction, so
from that call the session keeps the connection and the transaction of that read until `saveChanges()` or `close()`
([Events](EVENTS.md)). The save then runs on that transaction and is attempted once, as at the held levels, and after
it, committed or failed, the session holds nothing again. `close()` without a save rolls the transaction back, which
releases the lock, and returns the connection (`FetchForWritingRoundTripTests`: the connection is out while the
handle is held and back after the close; `FetchForWritingTests`: a second session then takes the lock). A writer
that waits for the row longer than its command timeout gets `StreamLockedException`; its transaction is failed until
its session is closed, as Marten's is, and the session rolls it back before it returns the connection: the
driver's transaction state at the moment of the return is idle (`FetchForWritingTests`, with a data source that
asks the driver), so nothing is left to the pool, and the same store reads on and later takes the lock.

The exclusive append has the same three properties, each with its own test (`VersionedAndLockedAppendTests`, for
Guid ids and for string keys): `close()` without a save gives up the lock and returns the connection, proved by a
second session that then takes the lock; a writer that waits out its command timeout is refused with
`StreamLockedException` and returns a connection whose transaction state is idle; and the save runs on the held
transaction, once.

The held levels set the isolation on the connection with JDBC's `setTransactionIsolation`, as `OwnedTransactions`
does, and rely on the pool to reset it when the connection is returned. *(inferred)*: HikariCP resets the isolation
of a returned connection; another pool has to do the same, or be given connections whose default is read committed.

An owned session inside an active Spring transaction on the same `DataSource` fails fast with
`AmbientTransactionException`, like every owned-mode command (spike 2 Q6).

## The unit of work

What can be queued on a `DocumentSession`:

| Call | Marten | |
|---|---|---|
| `store`, `insert`, `update`, `delete(document)`, `delete(type, id)` | `Store`, `Insert`, `Update`, `Delete` | the document calls (#36, `DOCUMENTS.md`): each queues one statement of Marten 10's |
| `hardDelete(document)`, `hardDelete(type, id)` | `HardDelete` | removes the row of a soft-deleted type too (#37, `DOCUMENTS.md`) |
| `patch(type, id)` | `Patch<T>(id)` | a change to the stored document in place, queued at the call as one statement; what comes back takes the actions (#39, `PATCHING.md`). It touches neither the identity map nor the versions the session knows |
| `metadataFor(document)` (any session) | `MetadataForAsync` | the row's metadata columns as a `DocumentMetadata`, read in one round trip (#37, `DOCUMENTS.md`) |
| `queueOperation(StorageOperation)` | `QueueOperation` | any operation, written by the same composite in the same transaction. **This is the seam an outbox uses** |
| `queueSqlCommand(sql, values...)` | `QueueSqlCommand` | one statement with `?` placeholders; every value is bound as a parameter |
| `queueSqlCommand(placeholder, sql, values...)` | the `char placeholder` overload | for SQL that uses `?` itself (the `jsonb` operators) |
| `eject(document)`, `ejectAllOfType(type)` | `Eject`, `EjectAllOfType` | below |
| `ejectAllPendingChanges()` | `EjectAllPendingChanges` | discards everything queued; the identity map is kept |
| `pendingChanges` | `PendingChanges` | a snapshot: `operations()`, `inserted()`, `updated()`, `deleted()` (a `DocumentDeletion` each: the type and the id), `operationsFor(type)`, `hasOutstandingWork()`, and `streams()`: the streams started or appended to (#8) |
| `events` | `Events` | the event store: reads on a query session, starts and appends on a document session ([Events](EVENTS.md)) |

`queueSqlCommand` follows Marten's rule: one statement per call. A trailing semicolon is dropped and a statement that
holds another one is refused. The SQL is the application's own text; a value never goes into it. A `null` value is
bound without a type, so where PostgreSQL cannot tell the type from the SQL the statement gives it one (`?::text`).
Its placeholders are read as raw SQL that reads has them (#41, `RAW_SQL.md`, "Values and placeholders"): a `?`, or
the other placeholder character, inside a string literal, a quoted identifier, a dollar quote or a comment is text,
`??` is a literal question mark under the default, and the number of values is checked against the placeholders at
the call (`IllegalArgumentException`), before anything is queued.

Raw SQL that reads (a query by SQL, the advanced SQL calls, a stream, the next value of a sequence) is in
`RAW_SQL.md`.

`saveChanges()`, in order (Marten's `SaveChangesAsync`):

1. Nothing pending: return. No round trip, no connection, no listener call.
2. The session's streams become statements, ahead of every other operation ([EVENTS.md](EVENTS.md); Marten's
   `ProcessEventsAsync`).
3. The pending operations are put in the order they were queued, unless two of the document types written are
   joined by a foreign key: then the deletes go first (a referencing type before the type it references), then the
   operations that name no document type, then the other writes (a referenced type before the type that references
   it), the operations of one table keeping their order ([INDEXES.md](INDEXES.md), "The order of the writes";
   Marten's `UnitOfWork.Sort`).
4. Every listener's `beforeSaveChanges(session)`, which sees all of the above pending. A listener may queue more
   document work, which is written after what was sorted. An exception stops the save: nothing is sent and the
   pending work is kept. **A listener that appends events here is refused** (`IllegalStateException`, which
   stops the save like any other): the save's events were prepared in step 2. Marten 10.7.0 writes such an event
   unprepared when its stream is one of the save, and loses a stream a listener starts (measured,
   [EVENTS.md](EVENTS.md)). A correlation id, causation id, user name or header a
   listener sets on the session here is not on this save's events, which took the session's values in step 2, as
   in Marten (measured, [EVENTS.md](EVENTS.md)).
5. The operations are built into one composite statement and sent.
6. The commit.
7. Every listener's `afterCommit(session, changeSet)`.
8. The unit of work is empty again.

**When a save fails, nothing was committed and the pending work is kept**, so the caller may eject what failed and
save again. A kept operation writes its command again on the next save, from the document as it is then.

### One round trip, counted on the wire

`SessionUnitOfWorkTests` counts pgJDBC's `Sync` messages with `WireCounter` (`marten-test`, `TEST_SUPPORT.md`), on a store over a single connection
(so the counts hold the session's traffic and nothing else):

| Call | Round trips (measured) |
|---|---|
| `saveChanges()` with 5 operations | 2: the composite (pgJDBC sends `BEGIN` with it) and the `COMMIT` |
| `saveChanges()` with 40 operations | 2 |
| `saveChanges()` with nothing pending | 0 |
| a batched query of four reads | 1 |
| `load`, `loadMany` | 1 each; `loadMany` of no ids, 0 |

The composite is paged as before (at most 500 operations and 60,000 parameters a page, `PagingOptions`), so a very
large unit of work is more than one round trip.

`requestCount` is Marten's `RequestCount`: one per read and one per page of a save. Commits are not counted.

## Reading: `load`, `loadMany` and the batched query

```java
Target one = session.load(Target.class, id);                     // Kotlin: session.load<Target>(id)
List<Target> many = session.loadMany(Target.class, ids);

QueryBatch batch = session.createBatchQuery();
BatchResult<Target> target = batch.load(Target.class, id);
BatchResult<List<Invoice>> invoices = batch.loadMany(Invoice.class, invoiceIds);
batch.execute();                                                 // one composite, one round trip
target.get();
```

- Each call on a `QueryBatch` returns a `BatchResult` that can be read only after `execute()`. **Reading it earlier
  throws `IllegalStateException`** at the read, where the mistake is.
- A batch is executed once. A batch the identity map answers completely makes no round trip.
- `loadMany` leaves out an id with no document. Documents the identity map already holds come first, then the others
  as the database returned them.
- The event store's reads join the same composite: `batch.events` (#44, `EVENTS.md`, "In a batch") enlists a
  stream, a stream's state or one event, and `batch.queryByPlan(plan)` a query plan (`BatchQueryPlan`). The fetches
  for writing in a batch are still to come, through the batch's internal `query(QueryHandler)`.
- `session.queryByPlan(plan)` runs a `QueryPlan`, the reusable form of a query (`EVENTS.md`, "Query plans").

Reads are re-run by the store's read retry rules at read committed (a timeout never is) and never on a held
transaction.

## The identity map

`SessionIdentityMapTests` has one test per rule.

| Rule | |
|---|---|
| A lightweight session keeps no identity map | every `load` asks the database and returns a new instance |
| An identity session returns one instance per id | the second `load` of an id takes no round trip. A missing document is not remembered as missing |
| `loadMany` uses the map | ids the map holds are answered from it; only the others are read |
| After `store(copy)` the map holds the stored copy | storing another instance with an id the map holds replaces it; a stored document is in the map before it is saved |
| `useIdentityMapFor(type)` | gives one type an identity map in a lightweight session (Marten's `UseIdentityMapFor<T>`) |
| `eject(document)` | out of the map, and its pending writes out of the unit of work. In a lightweight session only the pending writes |
| `ejectAllOfType(type)` | the same for every document of a type; other types are untouched |
| `ejectAllPendingChanges()` | discards the pending work and keeps the map |
| The map outlives `saveChanges()` | it lives as long as the session |
| A batched `load` reads from and fills the map | two reads of one id in one batch give one instance |
| A session for another tenant has its own map of conjoined documents, and shares the map of the others | below |

**The aggregate identity map.** `StoreOptions.events.useIdentityMapForAggregates` (on by default, as Marten's
`Events.UseIdentityMapForAggregates`) keeps the aggregate a session fetched for writing in that session, in a
lightweight session too. It is the session's identity map, so an identity session's `load` returns the same instance.
The [fetches](EVENTS.md#the-latest-aggregate) answer from it: a later fetch of the stream in the session reads less, or nothing.

## Tenants

`session.tenantId` is the session's tenant as the store keeps it. `session.forTenant(other)` is Marten's `ForTenant`:

- It **shares the unit of work, the transaction and the listeners** of the session it came from: one
  `saveChanges()`, on either, writes the work of both in one composite.
- It has **an identity map and known versions of its own** for conjoined types, because a conjoined document belongs to
  its tenant (marten#4801). **A document of a type with no tenant is one document for all of them** (marten#4947): the
  sessions of one unit of work share its instance and its version.
- Its events are its tenant's: [conjoined tenancy](EVENTS.md#conjoined-tenancy).
  `forTenant` with the session's own tenant returns the session itself.
- One session per tenant is created and kept. **Closing it does nothing**; close the session it came from.

## The command timeout

`StoreOptions.commandTimeout` (5 seconds by default) limits every round trip of every session;
`SessionOptions.timeout` replaces it for one session. When the limit runs out the statement is cancelled and fails
with SQLSTATE `57014`; the attempt is rolled back, the connection stays usable, and **a timed-out save or read is
never re-run**.

**Mechanism: the driver's query timer** (`CommandTimeouts` in `weasel`), not a server `statement_timeout`.

- The limit differs per session, so a server setting would have to travel with every composite as one more
  statement (`set_config('statement_timeout', …, true)`). Measured on the wire (`CommandTimeoutsTests`): the timer
  adds nothing, the server setting adds a Parse, Bind and Execute to every composite.
- A server setting scoped to the transaction would keep limiting the rest of a transaction the session does not own
  (the command pipeline's, a Spring-managed one), and one scoped to the session would leak into the pool.
- A server setting limits each statement of a composite on its own. The timer limits the round trip, which is what
  the caller waits for, and is what Marten's `CommandTimeout` (Npgsql's) does.
- JDBC's `setQueryTimeout` takes whole seconds. pgJDBC's own statement takes milliseconds, so the limit is exact
  when the statement is pgJDBC's or unwraps to it (HikariCP's does), and is rounded **up** to a second otherwise.

What the timer costs: pgJDBC schedules a task on its shared timer thread for each execute and, when it fires, sends
a cancel request on a second socket. Measured (`EndToEndBenchmark`, one command through the pipeline with and without
the store's 5 second timeout): **121 B per command, about 60 B per round trip**, and no time outside the noise
(608 ± 43 against 592 ± 31 µs).

## Listeners

`DocumentSessionListener` is a Java interface whose methods all have no-op defaults: Marten's
`IDocumentSessionListener`.

| Callback | When |
|---|---|
| `beforeSaveChanges(session)` | once per `saveChanges()` that has pending work, before anything is sent |
| `afterCommit(session, changeSet)` | after the commit, with what was written. Never after a failed save, and never when there was nothing to save |
| `documentAddedForStorage(id, document)` | when a document is handed to `store`, `insert` or `update`, after its id was assigned (#36) |
| `documentLoaded(id, document)` | when the session reads a document from the database (`load`, `loadMany`, a batched query); not when its identity map answers (#36) |

- Store-wide: `StoreOptions.Builder.listener(...)`. Per session: `SessionOptions.Builder.listener(...)`, or
  `session.listeners.add(...)` while it is open. The store's run first, each group in the order it was added.
- **What a save is about to write** is `session.pendingChanges`: the operations, the streams and `events()`, every event
  with its metadata (Marten's `GetEvents()`), and an `afterCommit` gets the same of what was written. An outbox reads its
  messages there (#13, [the Spring starter](../spring/README.md)). The events are the objects the save writes, so one
  that is kept has its version and sequence once the save has run. A decider's events, which are JSON, are read as the
  class registered under their name, or refused with `UnknownEventTypeException`; the JSON is what is stored.
- **A `beforeSaveChanges` exception fails the save.** Where the transaction outlives the save (a joined one, or a pipeline
  command's), it does not commit afterwards, whatever the caller does with the exception. The same holds for a save that
  fails in the database (#13).
- An `afterCommit` exception reaches the caller of `saveChanges()`; the commit stands and the unit of work is clean.
- A tenant session's save calls the listeners with the session it came from.
- **JasperFx's store-agnostic listeners** (`net.jasperfx.documents`): `DocumentCommitListener` (`afterCommit`) and
  `DocumentSaveListener` (adds `beforeSaveChanges`), over `DocumentSessionOperations` and `DocumentChangeSet`.
  Register one with `StoreOptions.Builder.commitListener(...)` (Marten's `AddCommitListener`) or
  `session.addSaveListener(...)`; it runs in order with the store's own.
- **A queued operation joins the commit.** `queueOperation(StorageOperation)` is the JVM's seam for a writer of
  its own rows (an outbox's envelopes): the operation's statement rides the composite, its `postprocess` reads its
  own result before the commit and may fail the save, it is sent once, and a save listener's `beforeSaveChanges`
  may queue one into the save that called it (`QueuedOperationTests`). JasperFx's `IDbTransactionParticipant` is
  handed the session's connection and transaction instead; a JVM session will expose its connection later, at low
  priority (issue #20), and the participant facts of the compliance suites are deferred to that.

There is no logger on a session and no `IMartenLogger`: `StoreObserver` (#10) is the hook for metrics, tracing and
logging. The composite SQL of every save and read is written at debug level, as SQL text with its `?` placeholders
and **never a bound value**, to the JDK's `System.Logger` named `net.jasperfx.marten.sql`. There is no hook for
mapping exceptions.

**The order of the observer's callbacks** (`StoreObserverOrderTests`, #15): a save and a pipeline command alike start
with `commandStarted` and end in exactly one of

- `committed`: its own transaction committed;
- `commandHandedOver`: it returned in a transaction somebody else has yet to end (a joined one, or a caller's
  connection), whether or not it wrote anything; `committed` follows if the owner commits;
- `commandFailed`, after an `attemptFailed` for the last attempt. That includes a handler that throws an `Error`
  (rethrown as it was, never re-run) and a save the server refuses at the `COMMIT` (a deferred constraint).

A session that holds its transaction (a held level, an exclusive fetch or append) commits it in its save, so that
save is reported as one at read committed is, without `Phase.Begin`: the transaction began before it.
`fetchedForWriting` is outside that order: one call per stream fetched for writing, with the plan (`Live`, `Inline`) and the
number of events read.

## Correlation

A session carries `correlationId`, `causationId`, `lastModifiedBy` and headers (`setHeader`, `getHeader`,
`headers`). They are copied onto the events the session appends, for the metadata the store keeps
(`StoreOptions.events`).

`CorrelationSource` is a Java interface with two defaulted methods, set with
`StoreOptions.Builder.correlationSource(...)`. A new session asks it once for its starting correlation and causation
ids. The default returns nothing, and **a value the caller sets on the session wins**. A tracing integration returns
the current trace and span there; the store depends on no tracing library.

## The command pipeline on sessions

`CommandPipeline` is built on a store (`CommandPipeline.builder(store)`, or `new CommandPipeline(store)`), no longer
on a `DataSource`. Its defaults come from the store: `resilience.pipelineOptions()`, the write retry rules, the
observer, the composite cache, and the store's own schema. Every attempt of a command:

1. checks the event storage once per store (`ensureEventStorageExists`), before the attempt's connection is taken,
   so a database that cannot be reached there is an attempt that never started;
2. opens a session bound to the attempt's connection and transaction, with the pipeline's `sessionOptions(...)`
   (tenant, timeout, listeners; the isolation level is `PipelineOptions.isolation`, since the pipeline owns the
   transaction);
3. loads the stream's version and state through the session's batch: one composite, one round trip. The version
   is the event store's own version statement, and the state the decider's snapshot or a fold of the stream's
   stored event bodies ([Events](EVENTS.md), #8);
4. decides, and queues the append (one `mt_quick_append_events` call through the session's event store, with the
   loaded version as its expected version) and the inline snapshot on the session;
5. calls `saveChanges()`: the events prepared with the session's metadata, the before-save listeners, one
   composite, one round trip. So what a before-save listener sets on the session (a user name, a header) is not on
   the command's events, as in Marten (measured, [Events](EVENTS.md)); a `SessionHandler` sets them before it
   appends. A hook that runs on the pipeline's session before a decider's append is a candidate for the pipeline,
   not built. The transaction strategy commits,
   and the after-commit listeners run only for the attempt whose transaction committed. With a caller-owned
   transaction they wait for the caller's commit.

So one command is three round trips on the wire: the load (with the `BEGIN`), the save and the `COMMIT`
(`PipelineOnSessionsTests`). A failed attempt is re-run from the start on a new session, by the pipeline's rules, so
a handler never sees a session that was used before.

What the session costs a command, measured (`docs/spikes/01-batching-and-resiliency/FINDINGS.md`, Q5): 9,340 B per
command against 8,428 B before, so +912 B, of which 296 B is the session itself, and no measurable time. The
operations themselves stay on the raw-JDBC floor.

A handler that wants the session itself, Wolverine-style, is a `SessionHandler<C, R>`:

```java
Integer queued = pipeline.execute(command, (cmd, session) -> {
    session.queueOperation(new InsertUser(users, cmd.id(), cmd.json(), UUID.randomUUID(), cmd.name(), null));
    return session.getPendingChanges().operations().size();
});
```

The handler reads and queues; the pipeline saves and commits, and returns what the handler returned on the attempt
that committed. `pipeline.load(session, decider, stream)` is the load step for such a handler.

`RerunMode.BatchReplay`, the negative control for marten#5528, sends the composite built on the first attempt again
without a session, so session listeners do not run on its replays.

### What is left of the spike-era operations

`UpsertDocument` takes a `DbObjectName`, so its table is schema-qualified and nothing falls back to the search
path; the command pipeline writes a decider's snapshot with it. The spike's event operations (`QuickAppendEvents`,
`AssertStreamVersion`, `StreamVersion`) are deleted (#43): the store's own append is `session.events`
([Events](EVENTS.md), #8), and the command pipeline runs on it. A version check that fails in the function (`MT003`)
and the unique violations two concurrent appends to one stream end in (`mt_events`' stream-and-version key, or the
streams' primary key when both started the stream) are `EventStreamUnexpectedMaxEventIdException`, so the pipeline
re-runs the command. The operations only tests used (`InsertUser`, `OptimisticUpdate`, `LoadJson`, `CountRows`) are
in marten's test fixtures.

`spike-schema.sql` is deleted too (#43). The tests of the executor and of
the pipeline run on `PipelineStore` (marten's test fixtures, #43; it was `SpikeStore`, in `public`): a store with
every default in the schema `command_pipeline`, built by `marten-test`'s `StoreFixture`, with `mt_doc_target` and
`mt_doc_user` as schema objects of the store. Its `reset()` removes the store's objects and applies its schema.
The executor's tests append through the store's own operation (`AppendEvents`, what a save queues), with the
events prepared as a save prepares them.

## Internals

| Piece | Where | |
|---|---|---|
| The lifetimes | `marten/.../sessions/SessionLifetimes.kt` | `AutoClosingLifetime` (read committed), `HeldTransactionLifetime` (repeatable read, serializable), `BoundLifetime` (inside one attempt of a transaction someone else runs: the command pipeline's), `JoinedLifetime` (in a framework's transaction, for as long as it lasts: `JoinedSession`'s) |
| The session | `marten/.../sessions/SessionImpl.kt` | one class for both kinds; a tenant session shares its parent's `SessionCore` |
| The unit of work | `weasel`'s `UnitOfWork` | `removeIf` (eject) and `rewind` (a failed save keeps its work) were added for sessions |
| The storage seam | `marten/.../storage/DocumentStorage.kt` | what a session needs from the storage of one document type |

### The document storage seam

Sessions are built against the internal `DocumentStorage<T>`: the document type, the key for checking its schema
objects, `identity(document)`, a load handler, a load-many handler and an upsert operation (with a numeric revision
where the type has them), each taking the session's tenant id. A store finds a type's storage in its
`DocumentStorageRegistry` (a `ClassLookup`, #27).

Since #34 the store implements it for every mapped type (`MappedDocumentStorage`, `docs/marten/DOCUMENTS.md`): a
registered type has its storage from the start, and any other type gets the default mapping the first time a
session uses it. The session tests run on it; the test-only storage they used is gone. Tests still store through the
session's internal `storeDocument`. What is left for document storage:

- the public `store`, `insert`, `update` and `delete` on `DocumentSession`, on top of `storeDocument` and
  `DocumentOperation` (which already reports inserted, updated and deleted documents to the change set);
- the versioned operations that read `session.concurrencyChecks`: built in #37, see "Versions and optimistic
  concurrency" in `DOCUMENTS.md`.

Since #37 the seam also carries what a write takes from its session (`StorageSession`: the tenant, the versions the
session knows, its correlation id, causation id, user name and headers), `hardDelete`, `metadataHandler`, and
`identityType`: the type whose identity map and versions a storage's documents live in, which for a sub-class of a
document hierarchy is the hierarchy's own type.
