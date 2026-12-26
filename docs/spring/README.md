# The store in a Spring application

The integration is `critterstack-spring` (Spring Framework only). This page covers mode C's `DocumentSession` (#11).
The transaction modes themselves are spike 2's: `docs/spikes/02-transaction-ownership/FINDINGS.md`.

## One `DocumentSession` for the current transaction (mode C)

`TransactionBoundSession` is a `DocumentSession` to inject into singletons. It hands every call to the session of the
current Spring transaction, as Spring's shared `EntityManager` does for JPA.

```java
@Bean DocumentSession documentSession(DocumentStore store) { return new TransactionBoundSession(store); }

@Transactional
public void place(Order order) {
    session.store(order);                                       // queued
    jdbc.update("insert into audit values (?)", order.id());    // same transaction, same connection
}                                                               // one round trip for the session, then the commit
```

The rules, each a test of `TransactionBoundSessionTests`; those that depend on the transaction manager run under
`JpaTransactionManager` too, in `JpaBoundSessionTests`:

| Rule | |
|---|---|
| One session per transaction | opened at the first call, bound with `TransactionSynchronizationManager.bindSynchronizedResource`, closed with the transaction. `REQUIRES_NEW` has its own, and the outer one is back afterwards |
| One flush | in `beforeCommit`: one round trip for everything queued. A method that queues documents and events costs 2 round trips, the flush and the commit; one that only reads is not flushed; a rolled back one sends nothing for its queued work |
| A failed flush fails the commit | the transaction rolls back and the caller gets the session's exception (`ConcurrencyException`), or a `SessionFlushException` around one Spring would not roll back for |
| No flush before a query | a read sees what the transaction has written, not what is queued |
| `saveChanges()` flushes in the middle | one round trip, no commit. The documents carry their new versions at once, so they can be stored again. A save that fails dooms the transaction, also when its caller swallows the exception |
| Outside a transaction every call throws | `IllegalTransactionStateException`, reads included; `store`, `serializer`, `close()` and `toString()` work |
| The transaction must be the store's `DataSource`'s | one of another `DataSource` is refused: the store's work would run in autocommit |
| Listeners hear of the real commit | `afterCommit` runs after Spring's commit, never after a rollback |

`new TransactionBoundSession(store, options)` takes a `SessionOptions` (tenant, tracking, timeout, listeners). An
isolation level in them is refused, because `@Transactional(isolation = …)` sets it. The options' timeout is the
session's; `@Transactional(timeout = …)` is not read by it.

### Nested transactions

A `PROPAGATION_NESTED` method shares the outer session. When it is rolled back, what it queued is dropped and what the
outer transaction had queued stays. Two cases cannot be undone in the session, and then the outer commit fails with
the reason instead of storing half of the work:

- the nested method called `saveChanges()`, and that save carried work queued before it. Call `saveChanges()` before
  starting such a method;
- the nested method added events to a stream the outer transaction was already appending to.

### Other callbacks of the transaction

The flush runs at Spring's lowest precedence, which is also the default of a `@TransactionalEventListener(phase =
BEFORE_COMMIT)`.

- A listener that runs after the flush finds a session that takes no more writes, and its exception fails the commit.
  Give it an `@Order`.
- A listener that is the first to use the session has no flush left behind it. It has to call `saveChanges()`. If it
  does not, the transaction is rolled back, the reason is logged, and the commit throws `UnexpectedRollbackException`.
  **Under `JpaTransactionManager` the last part is missing:** everything is rolled back and the reason is logged as an
  error, but the caller's commit reports success (measured).
- After the commit, write in a new transaction (`REQUIRES_NEW`).

Two facts behind this, both measured (Spring Framework 7.1.1, pgJDBC 42.7.15):

- Spring rolls back when a `beforeCommit` callback throws an unchecked exception, **except a `TransactionException`**:
  it takes that for a failed `COMMIT`, does not roll back, and what the transaction wrote is committed when the
  connection is given back. The session never lets one out of its flush.
- pgJDBC's `commit()` **returns normally when the server answers `ROLLBACK`**, as it does after a failed statement. A
  failed statement alone is therefore no failed commit; Spring's rollback-only mark is needed beside it.

### What it does not do

- **Tombstones.** The sequence numbers of a save that succeeded are not filled when the transaction rolls back later
  for another reason. The session never hears why the transaction ended.
- **Schema.** Creating a missing table at the first use of a type runs on a connection of its own, outside the
  transaction, while the transaction holds its own. Apply the schema at startup.

## Rules of both joined modes

- **A failure the caller swallows still fails the commit (mode C).** Once a write of the store's was sent and failed,
  the transaction cannot commit. The commit throws `UnexpectedRollbackException` under `JdbcTransactionManager`, and
  `SessionFlushException` around the first failure under `JpaTransactionManager`, which does not read Spring's mark on
  the connection. In a `NESTED` method only that scope is rolled back. Not covered: under `JpaTransactionManager`, a
  command that fails inside another `beforeCommit` callback which swallows the failure *(inferred)*.
- **The transaction manager must be the one of the store's `DataSource` (modes B and C)**, the same object. Another
  one is refused with `IllegalTransactionStateException` before the store sends anything.
- **Mode B sends an `EntityManager`'s changes before it commits**, with `status.flush()`. A connection that dies on them
  has committed nothing, and the command is run again. It costs no round trip of its own.
- **Mode B under JPA** is measured in `docs/spikes/02-transaction-ownership/JPA_FINDINGS.md` (#14).

## How it is built

`JoinedSession` (`net.jasperfx.marten.sessions`) is the store's side: a session on a `TransactionStrategy` that does
not own its transactions, with the flush, the savepoints and the reason a commit must be refused. It is meant for
framework integrations. An application's own session still joins no transaction (#19). `SessionOfTransaction` is the
Spring side.
