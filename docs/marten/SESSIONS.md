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
  `forTransaction`.
- **No automatic dirty checking.** A document is written because it was stored, never because it changed.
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
| `READ_COMMITTED` | a pooled connection in autocommit, one round trip, returned | its own transaction on its own connection; re-run by the store's write retry rules, each attempt on a new connection | **nothing** |
| `REPEATABLE_READ`, `SERIALIZABLE` | on the held transaction | on the held transaction, **one attempt**, then commit | a connection and its transaction, from the first read until `saveChanges()` or `close()` |

A repeatable-read or serializable session has one snapshot: what it reads does not change while it is open. Its
save is never re-run, because a re-run would write decisions made on a snapshot that is gone (marten#5528); a
`40001` reaches the caller as `ConcurrentUpdateException`. After a save, committed or failed, the connection goes back
to the pool and the next call starts a new transaction and a new snapshot.

The held levels set the isolation on the connection with JDBC's `setTransactionIsolation`, as `OwnedTransactions`
does, and rely on the pool to reset it when the connection is returned. *(inferred)*: HikariCP resets the isolation
of a returned connection; another pool has to do the same, or be given connections whose default is read committed.

An owned session inside an active Spring transaction on the same `DataSource` fails fast with
`AmbientTransactionException`, like every owned-mode command (spike 2 Q6).

## The unit of work

What can be queued on a `DocumentSession`:

| Call | Marten | |
|---|---|---|
| `queueOperation(StorageOperation)` | `QueueOperation` | any operation, written by the same composite in the same transaction. **This is the seam an outbox uses** |
| `queueSqlCommand(sql, values...)` | `QueueSqlCommand` | one statement with `?` placeholders; every value is bound as a parameter |
| `queueSqlCommand(placeholder, sql, values...)` | the `char placeholder` overload | for SQL that uses `?` itself (the `jsonb` operators) |
| `eject(document)`, `ejectAllOfType(type)` | `Eject`, `EjectAllOfType` | below |
| `ejectAllPendingChanges()` | `EjectAllPendingChanges` | discards everything queued; the identity map is kept |
| `pendingChanges` | `PendingChanges` | a snapshot: `operations()`, `inserted()`, `updated()`, `deleted()`, `operationsFor(type)`, `hasOutstandingWork()` |

`queueSqlCommand` follows Marten's rule: one statement per call. A trailing semicolon is dropped and a statement that
holds another one is refused. The SQL is the application's own text; a value never goes into it. A `null` value is
bound without a type, so where PostgreSQL cannot tell the type from the SQL the statement gives it one (`?::text`).

`saveChanges()`, in order (Marten's `SaveChangesAsync`):

1. Nothing pending: return. No round trip, no connection, no listener call.
2. Every listener's `beforeSaveChanges(session)`. A listener may queue more work. An exception stops the save:
   nothing is sent and the pending work is kept.
3. The pending operations are built into one composite statement and sent.
4. The commit.
5. Every listener's `afterCommit(session, changeSet)`.
6. The unit of work is empty again.

**When a save fails, nothing was committed and the pending work is kept**, so the caller may eject what failed and
save again. A kept operation writes its command again on the next save, from the document as it is then.

### One round trip, counted on the wire

`SessionUnitOfWorkTests` counts pgJDBC's `Sync` messages with `WireCounter`, on a store over a single connection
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
- The event store's batched reads (stream state, fetch for writing) join the same composite through the batch's
  internal `query(QueryHandler)`.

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
| A session for another tenant has its own map | below |

**The aggregate identity map.** `StoreOptions.events.useIdentityMapForAggregates` (on by default, as Marten's
`Events.UseIdentityMapForAggregates`) keeps the aggregate a session fetched for writing in that session, in a
lightweight session too. It is the session's identity map, so an identity session's `load` returns the same instance.
Fetch-for-writing uses it when it lands; today the session side exists and is tested.

## Tenants

`session.tenantId` is the session's tenant as the store keeps it. `session.forTenant(other)` is Marten's `ForTenant`:

- It **shares the unit of work, the transaction and the listeners** of the session it came from: one
  `saveChanges()`, on either, writes the work of both in one composite.
- It has **an identity map of its own**, because a conjoined document belongs to its tenant (marten#4801).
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
a cancel request on a second socket. Its allocation per execute is not measured here: that needs a JMH run, which
was not made (see the delivery notes on #33). *(inferred)* from pgJDBC's source: one `TimerTask` per execute.

## Listeners

`DocumentSessionListener` is a Java interface whose methods all have no-op defaults: Marten's
`IDocumentSessionListener`.

| Callback | When |
|---|---|
| `beforeSaveChanges(session)` | once per `saveChanges()` that has pending work, before anything is sent |
| `afterCommit(session, changeSet)` | after the commit, with what was written. Never after a failed save, and never when there was nothing to save |

- Store-wide: `StoreOptions.Builder.listener(...)`. Per session: `SessionOptions.Builder.listener(...)`, or
  `session.listeners.add(...)` while it is open. The store's run first, each group in the order it was added.
- An `afterCommit` exception reaches the caller of `saveChanges()`; the commit stands and the unit of work is clean.
- A tenant session's save calls the listeners with the session it came from.
- **JasperFx's store-agnostic listeners** (`net.jasperfx.documents`): `DocumentCommitListener` (`afterCommit`) and
  `DocumentSaveListener` (adds `beforeSaveChanges`), over `DocumentSessionOperations` and `DocumentChangeSet`.
  Register one with `StoreOptions.Builder.commitListener(...)` (Marten's `AddCommitListener`) or
  `session.addSaveListener(...)`; it runs in order with the store's own.
- The callbacks for a document being loaded or added arrive with document storage.

There is no logger on a session and no `IMartenLogger`: `StoreObserver` (#10) is the hook for metrics, tracing and
logging. The composite SQL of every save and read is written at debug level, as SQL text with its `?` placeholders
and **never a bound value**, to the JDK's `System.Logger` named `net.jasperfx.marten.sql`. There is no hook for
mapping exceptions.

## Correlation

A session carries `correlationId`, `causationId`, `lastModifiedBy` and headers (`setHeader`, `getHeader`,
`headers`). They are copied onto the events the session appends, for the metadata the store keeps
(`StoreOptions.events`).

`CorrelationSource` is a Java interface with two defaulted methods, set with
`StoreOptions.Builder.correlationSource(...)`. A new session asks it once for its starting correlation and causation
ids. The default returns nothing, and **a value the caller sets on the session wins**. A tracing integration returns
the current trace and span there; the store depends on no tracing library.

## Internals

| Piece | Where | |
|---|---|---|
| The lifetimes | `marten/.../sessions/SessionLifetimes.kt` | `AutoClosingLifetime` (read committed), `HeldTransactionLifetime` (repeatable read, serializable), `BoundLifetime` (inside one attempt of a transaction someone else runs: the command pipeline's) |
| The session | `marten/.../sessions/SessionImpl.kt` | one class for both kinds; a tenant session shares its parent's `SessionCore` |
| The unit of work | `weasel`'s `UnitOfWork` | `removeIf` (eject) and `rewind` (a failed save keeps its work) were added for sessions |
| The storage seam | `marten/.../storage/DocumentStorage.kt` | what a session needs from the storage of one document type |

### The document storage seam

`load`, `loadMany` and the identity map need a stored document, and document mapping is the next node
(`snapshot-documents`). Sessions are built against the internal `DocumentStorage<T>`: the document type, the key for
checking its schema objects, `identity(document)`, a load handler, a load-many handler and an upsert operation, each
taking the session's tenant id. A store finds a type's storage in its `DocumentStorageRegistry` (a `ClassLookup`,
#27).

Today a store has no storage of its own. The session tests register a test-only one (`TestDocumentStorage`, a table
of `tenant_id`, `id`, `data`) and store through the session's internal `storeDocument`. What is left for document
storage:

- implement `DocumentStorage<T>` for a mapped type and build it on first use in `DocumentStorageRegistry`;
- the public `store`, `insert`, `update` and `delete` on `DocumentSession`, on top of `storeDocument` and
  `DocumentOperation` (which already reports inserted, updated and deleted documents to the change set);
- the versioned operations that read `session.concurrencyChecks`.
