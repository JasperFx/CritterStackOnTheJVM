# The store in a Spring application

Two layers: `critterstack-spring-boot-starter` for a Spring Boot 4 application (#12), with
`critterstack-spring-boot-starter-modulith` in its place where the events go to Spring Modulith (#13), and under them
`critterstack-spring`, which needs only the Spring Framework and has mode C's `DocumentSession` (#11). The transaction modes themselves are
spike 2's: `docs/spikes/02-transaction-ownership/FINDINGS.md`.

## The Spring Boot starter

One dependency, `net.jasperfx:critterstack-spring-boot-starter`, and a `DataSource` as any Boot application has one. The
application says what the store holds in code, and what differs between deployments in properties:

```java
@Bean
StoreOptionsCustomizer orders() {
    return options -> options
        .registerDocumentType(Order.class)
        .events(events -> events.addEventType(OrderPlaced.class));
}
```

`critterstack-spring-boot-sample` is a small application on it, whose tests run it in all three transaction modes on a
PostgreSQL that Testcontainers starts (`@ServiceConnection`).

### The beans

| Bean | When | |
|---|---|---|
| `DocumentStore` | there is one `DataSource` (or a primary one), or a `critterstack.datasource.url`; and no `DocumentStore` of the application's | takes the application's `StoreObserver` and `CorrelationSource` beans, where there is one of each. Closed with the context, before the pool |
| `CommandPipeline` | there is one store, whoever built it; no `CommandPipeline` of the application's | runs in the configured transaction mode, with the application's `DocumentSessionListener` beans on its sessions |
| `DocumentSession` | the mode is `joined`, and the application has none | the session of the current transaction, below, with the same listeners |
| `CritterStackSchemaInitializer` | there is one store | applies the schema at startup, below |
| the health contributor `critterstack` | Actuator's health is on the classpath; off with `management.health.critterstack.enabled=false` | one round trip: the server answers. It does not look at the schema |
| the endpoint `critterstack` | Actuator is on the classpath and the endpoint is exposed | how the store is configured. Read-only; it sends nothing to the database, and never shows the connection's URL or user |

`StoreOptionsCustomizer` beans are called in their `@Order`, after the properties, so a customizer wins over a property.

**There is no session to inject** in the modes `owned` and `spring-started`: a session belongs to one unit of work and one
thread. Inject the `DocumentStore` and open one, or let the `CommandPipeline` hand one to a handler. An application that
injects one anyway is told so when it starts.

**A second store** is a bean of the application's that is no default candidate, as Boot does it for a second
`DataSource`. The starter leaves it alone, its schema included:

```java
@Bean(defaultCandidate = false)
@Qualifier("reporting")
DocumentStore reporting(DataSource dataSource) { … }
```

### The properties

| Property | Default | |
|---|---|---|
| `critterstack.store-name` | `Marten` | in log messages and metrics, and for the advisory lock of the migrations |
| `critterstack.database-schema-name` | `public` | the store's schema |
| `critterstack.command-timeout` | `5s` | |
| `critterstack.write-retry-rules` | `beyond-marten` | or `marten-parity`. The default needs a session timeout, below |
| `critterstack.schema.auto-create` | `create-or-update` | or `all`, `create-only`, `none`: what the store may do at first use |
| `critterstack.schema.on-startup` | `apply`; `none` when `auto-create` is `none` | or `assert`, which changes nothing and fails the startup over a difference, or `none` |
| `critterstack.transactions.mode` | `owned` | or `spring-started`, `joined` |
| `critterstack.transactions.transaction-manager` | the only one | a bean name, required in the opt-in modes when there are several |
| `critterstack.datasource.url`, `.username`, `.password`, `.hikari.*` | not set | a connection pool of the store's own, beside the application's `DataSource`. Only in the mode `owned`: no Spring transaction can include work on it |

Stream identity, tenancy, JSON names, mappings and projections are not properties. They decide how the code reads the
data, so they are set in a customizer.

### The transaction modes

| `critterstack.transactions.mode` | Who has the transaction | Choose it when |
|---|---|---|
| `owned` (mode A) | the store starts, commits and retries its own | nothing else writes in the same transaction. A command inside a Spring transaction on the same `DataSource` is refused, and the message names this property |
| `spring-started` (mode B) | the pipeline starts a Spring transaction for each command, and retries it | a handler also writes with `JdbcTemplate` or an `EntityManager`, or events go to Spring Modulith |
| `joined` (mode C) | the calling `@Transactional` method, and nothing is retried | the application already has its transactions |

The property sets the mode of the `CommandPipeline` bean. An explicit session from the store owns its transaction in every
mode. For one pipeline in another mode, build it: `CommandPipeline.builder(store).transactionStrategy(…)`.

The startup fails, with what to change, when

- the mode is opt-in and there is no transaction manager, several with none named, or one of another `DataSource`;
- the mode is opt-in and the store has a connection pool of its own;
- the mode is `owned` and there is a Spring Modulith event sink, whose publications would not be part of the store's
  transaction (spike 2 Q4). [Spring Modulith](#spring-modulith) has refusals of its own.

A transaction manager that does not say which `DataSource` it manages passes the startup, and is checked at each command.

**In a JPA application** Boot's transaction manager is a `JpaTransactionManager`, and both opt-in modes work with it
(measured in `docs/spikes/02-transaction-ownership/JPA_FINDINGS.md`):

- `owned` when entities and events need not commit together;
- `spring-started` when a command's handler also writes entities: one connection and one transaction, and the command is
  still retried;
- `joined` when existing `@Transactional` services add documents or events. Nothing is retried.

In a web application set `spring.jpa.open-in-view=false` with `spring-started`. With it on, which is Boot's default, a web
request keeps one connection for all of a command's attempts, so when that connection dies every retry meets the dead one:
the caller waits for all of them and gets the failure, with nothing stored. The starter logs a warning at startup.

### The schema at startup

Every table and function is created and changed by the store's own migration, under its advisory lock. It is one of Boot's
database initializers: it runs after Flyway, Liquibase and the SQL scripts, and before the beans that depend on database
initialization (the pipeline, the session, `JdbcTemplate`, JPA). A bean that uses the `DocumentStore` while it is being
created asks for that order itself, with `@DependsOnDatabaseInitialization`.

In production, with the schema applied by a deployment step, set `auto-create=none` and `on-startup=assert`.

### The session timeout

The default retry rules need `idle_in_transaction_session_timeout` on the store's connections, and a startup without it
fails. Set it for the database role, or on the pool:

```properties
spring.datasource.hikari.data-source-properties.options=-c idle_in_transaction_session_timeout=30s
```

### Not there yet

- Named stores (#21).
- Lifecycle components. The store has nothing to start today; `close()` stops its background work. The daemon will be a
  `SmartLifecycle` in a phase below the web server's.

## Spring Modulith

One dependency, `net.jasperfx:critterstack-spring-boot-starter-modulith`: the starter above, with Spring Modulith and its
JDBC event publication registry. Set the transaction mode, and the events the application appends reach module listeners:

```properties
critterstack.transactions.mode=spring-started
```

```java
@ApplicationModuleListener
void on(OrderPlaced event) { … }

@ApplicationModuleListener
void on(EventEnvelope<OrderPlaced> event) { … } // with its stream, version, tenant and the rest of its metadata
```

`EventEnvelope<T>` (`net.jasperfx.events`) is JasperFx's `IEvent<T>`. A listener names either, as a Wolverine handler does.

Modulith's rows commit with the events or not at all: a save that is refused, run again or rolled back leaves no
publication. After the commit Modulith runs the listener on another thread in a transaction of its own, and keeps the
publication until it returns. An event nobody listens to costs no row.

`critterstack-spring-boot-sample-modulith` is an application of two modules on this starter alone, tested in both modes.

### What is published

**Every save that belongs to a Spring transaction** (the owner's decision on #13, 2026-12-26):

| Published | Not published |
|---|---|
| `CommandPipeline.execute(…)` and `handle(…)`, in the modes `spring-started` and `joined` | a session the application opens from the `DocumentStore`: its transaction is its own |
| the injected `DocumentSession` of the mode `joined`, `forTenant(…)` and an explicit `saveChanges()` included | what a bulk insert, a rebuild or another process writes |

- **An event is published once, by the save that writes it,** however it was appended: a start, an append of any kind,
  or a stream fetched for writing.
- **Events appended during a save are not published, because there are none:** the store refuses an append from an inline
  projection or from a session listener ([EVENTS.md](../marten/EVENTS.md)).
- **A decider's events** (`handle`) are JSON under a type name. They are published as the class registered under that
  name, and what is stored stays the decider's JSON. A name no class has is refused with `UnknownEventTypeException`:
  register the class with `events.addEventType(…)`. Without this integration a decider needs no class.
- **A listener of a family:** Java's generics are invariant, so take `EventEnvelope<? extends OrderEvent>`. The event
  alone needs no such thing: `on(OrderEvent event)`.
- **A catch-all hears both:** `on(Object event)` is told of the event and of its envelope.

### What an envelope knows, and when

A module listener runs after the commit and reads everything, the version and the sequence included. A listener that is
told sooner (`@EventListener`, or `BEFORE_COMMIT`) is told before the save is sent:

| | `version()` before the save |
|---|---|
| a start, `appendExpectingVersion`, `appendOptimistic`, `appendExclusive`, a fetch for writing, `handle` | known |
| a plain `append` | **0, which in JasperFx says "not known yet"**: the server gives the version. It is no version, and never a guess |

`sequence()` is always the server's, so it is 0 there.

The publication holds what was known, and leaves out what was not. **An envelope read back from its publication**, for a
resubmission, asks the store for what is missing the first time a listener calls `version()` or `sequence()`: one round
trip on a connection of its own, at most once for each envelope, with or without a transaction. It is not read with the
publication, because Modulith also reads publications nobody is told of: to filter them, and to log the unfinished ones
when the application closes.

### Listeners that take part in the save

- **An exception of a synchronous listener fails the save, and the transaction with it,** also when the caller catches it:
  publications of that save may be in the transaction already. So does any other save that failed.
- **`BEFORE_COMMIT` in the mode `joined`:** such a listener hears of an explicit `saveChanges()`, and not of the events the
  session flushes at the end. The flush is itself such a callback, and Spring asks for them once, before the first runs.
  `AFTER_COMMIT`, which `@ApplicationModuleListener` is, hears of all.
- **A savepoint rolled back after an explicit `saveChanges()`** takes back the events and Modulith's rows. Spring still
  tells the `AFTER_COMMIT` listeners when the outer transaction commits, as it does for any event published in a nested
  transaction. Save after the nested part instead.

### More than one outbox

Publishing is a `DocumentSessionListener`, Marten's `IDocumentSessionListener`: `PublishIncomingEventsBeforeCommit`, named
for the listener Wolverine adds to Marten's sessions. The starter puts **every `DocumentSessionListener` bean**, in its
`@Order`, on the sessions of its `CommandPipeline` and on the injected `DocumentSession`. So a second outbox is a second bean:

```java
@Bean DocumentSessionListener shippingOutbox() {
    return new DocumentSessionListener() {
        @Override public void beforeSaveChanges(DocumentSession session) {
            for (EventEnvelope<?> event : session.getPendingChanges().events()) { … } // Marten's GetEvents()
        }
    };
}
```

What it queues with `session.queueOperation(…)` rides the save's composite, with no round trip more.

- These listeners are not on the store. One the application also adds in a `StoreOptionsCustomizer` runs twice.
- A listener takes its session from the call. It cannot have the `DocumentSession` injected, which is built with it.
- To publish nothing to Modulith, exclude `CritterStackModulithAutoConfiguration`.

### The round trips

The store writes Modulith's publications in the composite of the save, so publishing adds no round trip, whatever the
number of events and listeners: a transaction of the injected session is two, the save (with the `BEGIN`) and the `COMMIT`,
and so is an `execute` that reads nothing. Without the fold-in Modulith sends each insert by itself.
Counted on the wire for `handle`, which reads the stream first, with two listeners:

| Events in the command | Fold-in on (the default) | `critterstack.modulith.fold-in=false` |
|---|---|---|
| 1 | 3 | 5 |
| 5 | 3 | 13 |

A composite holds at most 255 statements, a publication is one of them, and each further page is a round trip more.

The row is the one Modulith's own insert writes, column by column (`PublicationFoldInTests`). Only the publications of the
event being published by the store are folded in. Modulith writes the others itself, as before: those of the
application's own events, and those a synchronous listener causes. Finding, completing and resubmitting publications are
Modulith's own code.

### The beans

| Bean | When | |
|---|---|---|
| `PublishIncomingEventsBeforeCommit` | the application has none | the session listener that publishes. The application's own is used in its place, without the fold-in unless it is given the `PublicationFoldIn` |
| `EventSerializer` | the application has none; it replaces Modulith's default | the store's JSON for publications, with the context's `JacksonModule` beans added. The modules change nothing the store itself writes |
| `PublicationFoldIn` | Modulith's JDBC registry is there, and `critterstack.modulith.fold-in` is not `false` | put in front of Modulith's repository bean, which stays the only one |

The serializer writes **every** publication, those of the application's own events included, in the store's format: with
`EnumStorage.AS_STRING` not set, an enum is a number. It reads the rows Modulith's default serializer left, except a
`java.time.Duration` (`PT1H30M` there, `01:30:00` here). An application that has incomplete publications with one either
completes them before it moves to this starter, or declares an `EventSerializer` bean of its own that reads them.

**A listener of `EventEnvelope` needs this serializer.** Modulith's default cannot write one, and with it the publication
fails, and the save too. An envelope's `java.time` metadata, headers and data are written by the store's rules; its tags are
not written.

### What is refused at startup

| | What to do |
|---|---|
| the mode `owned`, the default | set `spring-started` or `joined` |
| Modulith's registry for MongoDB or Neo4j, or its JDBC registry on another `DataSource` than the store's: its rows would not be in the store's transaction | use the JDBC registry on the store's `DataSource`. To accept it, declare the `PublishIncomingEventsBeforeCommit` bean yourself |
| `spring.modulith.events.jdbc.use-legacy-structure=true` with the fold-in on | move to Modulith's current table, or turn the fold-in off |
| a `spring.modulith.events.jdbc.schema` that is not one name, with the fold-in on | give one name, in double quotes when it is not all lower case, or turn the fold-in off |

Modulith's **JPA registry** is accepted. It writes its own rows, in the store's transaction, with no fold-in. Where
Hibernate creates its table, `serialized_event` is a `varchar(255)`, too short for most envelopes: make it `text`. Modulith
2.2's events do not start without some registry.

### The table

`event_publication` is Modulith's. The store neither creates, migrates nor checks it. Modulith creates it, unless
`spring.modulith.events.jdbc.schema-initialization.enabled=false`, and then a migration of the application's does. The order at startup is
Flyway, Modulith's initializer, the store's schema, then the beans that use the database. Name its schema
(`spring.modulith.events.jdbc.schema`); Modulith's initializer needs two connections of the pool at once.

### Supported versions

Spring Modulith 2.2, the line of Spring Boot 4.2. The insert is a copy of Modulith's, so each supported minor is compared
with it: `./gradlew modulithCompatibilityTest` runs the tests of the integration on each version in `modulithVersions`
(root `build.gradle.kts`, one line for each), and is part of `localGate`. `-PmodulithVersion=…` tries one that is not in the list.
There is no check of Modulith's version at run time.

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
| The aggregate write cache is read and never filled | a fetch for writing takes the aggregate a session of the store's own put there (`events.cacheAggregatesForWriting`), and nothing goes back, because the commit is Spring's and comes after the save (#48) |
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

An aggregate the nested method fetched for writing goes with it too: the next `fetchLatest` reads the stream again, and
none of the events that were rolled back are in it (#48).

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
