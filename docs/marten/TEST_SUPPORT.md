# Test support (#35)

What Marten gives an application's tests (`Advanced.Clean`, the harness classes of Marten.Testing, the test output
logger, `HostExtensions`), for the JVM. Marten is the reference: `src/Marten.Testing/Harness`,
`src/Marten/Schema/IDocumentCleaner.cs`, `src/Marten/HostExtensions.cs`.

## The module

| | |
|---|---|
| Gradle module | `marten-test` |
| Artifact | `net.jasperfx:marten-test` |
| Package | `net.jasperfx.marten.test` |
| Depends on | `marten` (api), and JUnit Jupiter's API at compile time only |

It is its own module so that no production jar carries a JUnit dependency: nothing in `marten` or `weasel` depends on
it. JUnit Jupiter is `compileOnlyApi`, so the application's own JUnit is the one that runs; only `MartenExtension`,
`@MartenTest` and the base contexts touch JUnit, and the other helpers work under any test framework. It is built
and tested against JUnit 6.0.3; it has not been run on a JUnit 5 version.

The name follows the JVM's convention for a library's test companion (`spring-boot-test`, `reactor-test`,
`kotlinx-coroutines-test`). **The name and coordinates are provisional**: they are the plan lead's answer, for the
maintainer to confirm, and a rename is mechanical until the first publish.

The store-level cleaners are not in this module: they are on the store (`store.advanced.clean`), as in Marten. The
Spring helpers are in `critterstack-spring`, as Marten's `HostExtensions` are in Marten itself.

## What stands for what

| JVM | Marten | |
|---|---|---|
| `store.advanced.clean.deleteAllDocuments()` | `DeleteAllDocumentsAsync` | Empties every `mt_` table in the store's schemas except `mt_event_projection_floors` and `mt_event_range_marks`. As in Marten that includes the event tables; the event sequence is not restarted |
| `…clean.deleteDocumentsByType(type)` | `DeleteDocumentsByTypeAsync` | Maps the type and creates its table if need be, then empties it |
| `…clean.deleteDocumentsExcept(types…)` | `DeleteDocumentsExceptAsync` | Empties every other mapped type. A mapped type with no table yet is passed over |
| `…clean.completelyRemove(type)` | `CompletelyRemoveAsync` | Drops the type's table. Its next use creates it again |
| `…clean.deleteAllEventData()`, `deleteSingleEventStream`, `completelyRemoveAll()` | the same names | Since #32 (`STORE_OPTIONS.md`) |
| `InitialData` | `IInitialData` | A set of data a test run starts from: a Java functional interface, `populate(store)` (#36, below) |
| `StoreData.resetAllData(store, sets…)`, `fixture.resetAllData()`, `resetAllData()` in a `StoreContext` | `Advanced.ResetAllData()`, `host.ResetAllMartenDataAsync()` | `deleteAllDocuments()`, `deleteAllEventData()`, then each set in order |
| `TestDatabase` | `ConnectionSource` | Where the helpers find the database (below) |
| `StoreFixture`, `DefaultStoreFixture` | `StoreFixture`, `DefaultStoreFixture` | A store shared across test classes, built once per run and closed at its end. The default one is in the schema `integration` and removes what an earlier run left, once |
| `@MartenTest` | `IntegrationContext` / `StoreContext<T>` as an annotation | No base class: the store, a session, the fixture and the logger are test method parameters |
| `StoreContext<F>` | `StoreContext<T>` | `store`, `session`, `fixture`, `sql`, `documentTracking`, `clearedBeforeEachTest()`, `beforeTest()` |
| `IntegrationContext` | `IntegrationContext` | On `DefaultStoreFixture`; `storeOptions(configure)` replaces the store for one test, `separateStore()`, `openSession(tracking)` |
| `DestructiveIntegrationContext`, `@MartenTest(destructive = true)` | `DestructiveIntegrationContext` | Removes every schema object of the store before and after each test |
| `OneOffConfigurationsContext` | `OneOffConfigurationsContext` | Stores built from the test's own settings, in a schema named for the test class; the schema is dropped each time `storeOptions` builds a store |
| `TestResources` | `DisposableTracker` | Closes what a test opened, each once, the last first |
| `TestSqlLogger` | `TestOutputMartenLogger` | A `StoreObserver` and a `MigrationLogger`: each composite's SQL once per round trip, schema changes apart. **Never a bound value** |
| `WireCounter`, `SingleConnectionDataSource` | (none) | Round trips counted from pgJDBC's own log; one connection so that only the session's traffic is counted |
| `SessionRequests.during(session, work)` | `IQuerySession.RequestCount` | The session's own count around one piece of work |
| `SpringStores.documentStore(context)` (`critterstack-spring`) | `host.DocumentStore()`, `DocumentStore<T>()` | The store bean, or the one with a given bean name |
| `SpringStores.cleanAllMartenData(context)` | `host.CleanAllMartenDataAsync()` | `deleteAllDocuments()` then `deleteAllEventData()` |

Not ported: `BugIntegrationContext` (a one-off context in a schema called `bugs`: `OneOffConfigurationsContext("bugs")`
says the same).

## An application's test

A fixture names the schema and configures the store. One instance serves the whole test run.

```java
public final class BillingFixture extends StoreFixture {
    public BillingFixture() { super("billing_tests"); }

    @Override
    protected void configure(StoreOptions.Builder options) {
        options.registerDocumentType(Invoice.class);
        options.document(Ledger.class, mapping -> mapping.useNumericRevisions(true));
    }
}
```

The annotation form. `Invoice` is emptied before each test; every other type is left alone.

```java
@MartenTest(fixture = BillingFixture.class, clearedBeforeEachTest = Invoice.class)
class InvoiceTests {
    @Test
    void an_invoice_is_loaded_by_its_id(DocumentStore store, DocumentSession session, TestSqlLogger sql) {
        UUID id = UUID.randomUUID();
        // … store the invoice and saveChanges() …
        assertEquals(new Invoice(id, "ada", 12), session.load(Invoice.class, id));
        assertEquals(2, sql.statements().size());   // the save and the load: one composite each
    }
}
```

The base-class form, in Kotlin, and a store of the test's own:

```kotlin
class LedgerTests : StoreContext<BillingFixture>(BillingFixture::class.java) {
    override fun clearedBeforeEachTest() = listOf(Ledger::class.java)

    @Test fun a_ledger_keeps_its_revision() { … session.load(Ledger::class.java, id) … }
}

class RevisionTests : OneOffConfigurationsContext() {          // schema "revisiontests"
    @Test fun revisions_start_at_one() {
        storeOptions { it.document(Ledger::class.java) { m -> m.useNumericRevisions(true) } }
        … session …
    }
}
```

A test class that runs once per configuration (a base class with a leaf for each) overrides
`OneOffConfigurationsContext.configureEveryStore(options)`: every store `storeOptions` builds starts from those
settings, and the test's own callback runs after them and wins. The port's event tests use it to run a class under
each append mode (`AppendModeContext`).

`marten-javac-it/src/test/java/plainjava/PlainJavaTestSupportTests.java` is this written out and run: an
application's tests in plain Java (javac, no Kotlin compiler), with its own `TestDatabase` provider.

### Why declare the types to clear

A shared store is not emptied between tests, on purpose, as in Marten. So a test that counts or orders the documents of a type passes only while it runs before its neighbours. Name the
types the assertions depend on (`clearedBeforeEachTest`), and write the other tests so they do not care what else is
in the table (load by the ids they stored).

## Where the database comes from

A helper never names a host, a port or a database, and never works in `public` (`TestSchemas.checked` refuses it).
`TestDatabase.current()` answers, in this order:

1. the one `TestDatabase` the test classpath provides through `ServiceLoader`
   (`META-INF/services/net.jasperfx.marten.test.TestDatabase`);
2. the environment: `MARTEN_TEST_DATABASE_URL` (a JDBC URL), with `MARTEN_TEST_DATABASE_USER` and
   `MARTEN_TEST_DATABASE_PASSWORD` where the URL does not carry them.

With neither it throws, saying both. A fixture or a one-off context may override `dataSource()` instead.

In this repository the provider is `LaneTestDatabase` in marten's test fixtures: the Compose database, or the lane's
own where `SPIKE_DATABASE` names one, on PostgreSQL latest or 15 as `-Dspike.pg` says. The existing tests take the
lane database the same way, through `Db`.

**Testcontainers.** A container gives a URL, a user and a password, which is what `TestDatabase.of` takes. The
connections it opens set `idle_in_transaction_session_timeout`, which the store's startup check asks for.

```java
public final class ContainerDatabase implements TestDatabase {
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");
    static { POSTGRES.start(); }

    private final TestDatabase database =
        TestDatabase.of(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());

    @Override public DataSource dataSource() { return database.dataSource(); }
}
```

*(Not run against a Testcontainers container: `TestDatabase.of` is tested with the Compose database's URL, user and
password standing in. The repository has no Testcontainers dependency.)*

## The test logger

`TestSqlLogger` is a `StoreObserver`, on the callback `executing(sql)` that #35 added to weasel: one call per round
trip, for a read and a write alike, with the text the driver receives. That text holds a `?` for every value, so it
can be written out as it is. Marten's logger prints each parameter under the command. This one does not, and a
failure is written as its exception class, its SQLSTATE and the server's primary message only: the detail line
(`Key (id)=(…) already exists.`) can quote a value and is left out.

A fixture attaches one to its store with the echo off: it records (`sql.statements()`, `sql.executedSql()`,
`sql.schemaChanges()`, `sql.failures()`), and `sql.setEcho(true)` writes each line to standard output, which the test
runner captures per test. `MartenExtension` clears it before each test. On a store of your own:

```java
TestSqlLogger sql = new TestSqlLogger();
DocumentStore store = StoreOptions.builder(dataSource).observer(sql).migrationLogger(sql).buildStore();
```

## Counting round trips

```java
try (WireCounter wire = new WireCounter()) {
    session.saveChanges();
    assertEquals(2, wire.roundTrips());   // the composite, and COMMIT
}
```

The counter reads pgJDBC's FINEST log (`Sync` is a round trip), so open it only around the measured call, and run
counted tests one at a time or count one thread (`WireCounter.forThisThread()`). Give the store a
`SingleConnectionDataSource` for an exact count: over a pool, the pool's own traffic is counted too. A store's first
command pays its startup and schema checks, so count after a warm-up command.

A store with a numeric id is the exception (#38): it reserves HiLo blocks ahead on a virtual thread of its own, which
asks for a connection while the test's thread may hold the only one. Run such a store on the ordinary data source
and count one thread (`WireCounter.forThisThread()`), or close the store first: a closed store prefetches nothing
and its sessions go on working (`HiloSequenceTests` counts a reservation that way).

`weasel`'s test fixtures keep a counter of their own (`net.jasperfx.weasel.testing.WireCounter`, with the named-parse
and binary-result counts the driver experiments need). The database layer's test run must not depend on `marten`, so
the two stay apart.

## Initial data and reset (#36)

```java
public final class OrdersFixture extends StoreFixture {
    public OrdersFixture() { super("orders_tests"); }

    @Override protected void configure(StoreOptions.Builder options) { options.registerDocumentType(Country.class); }

    @Override protected List<InitialData> initialData() {
        return List.of(store -> {
            try (DocumentSession session = store.lightweightSession()) {
                session.store(new Country("NO", "Norway"), new Country("SE", "Sweden"));
                session.saveChanges();
            }
        });
    }
}
```

- **`InitialData`** is Marten's `IInitialData`: one method, `populate(DocumentStore)`, so a lambda. A set stores its
  data with the public session calls and is responsible for not duplicating it (fixed ids, or `store`, which
  replaces).
- **A fixture's sets** (`StoreFixture.initialData()`) are stored once, when the fixture's store is built and
  `initialize` has run, and again by every reset.
- **Reset** is Marten's `Advanced.ResetAllData()`: every document and every event deleted, the tables kept, then the
  sets in order. `fixture.resetAllData()` and, in a `StoreContext`, `resetAllData()` use the fixture's sets;
  `StoreData.resetAllData(store, sets…)` takes any store and any sets, and `StoreData.populate(store, sets)` stores
  sets and deletes nothing. A set that fails fails the reset; what the sets before it stored stays.
- **They live in this module, not in `StoreOptions`.** In Marten the sets are a store option and a hosted service
  stores them when the application starts. The JVM store has no host of its own, so data stored at an application's
  start is the application's own code (a Spring `ApplicationRunner`, say), and the sets here are for tests.
- Under Spring: `StoreData.resetAllData(SpringStores.documentStore(context), sets…)`. `critterstack-spring` does not
  depend on this module, so there is no `SpringStores.resetAllMartenData`.

Measured by `ResetAllDataTests` (`:marten-test:test`) and, from plain Java, `PlainJavaDocumentCallsTests`.

## A Spring application

```java
@BeforeEach
void emptyTheStore(@Autowired ApplicationContext context) {
    SpringStores.cleanAllMartenData(context);
}
```

`SpringStores` (`critterstack-spring`, Spring Framework only) finds the `DocumentStore` bean, or a named one, and
cleans it. From Kotlin: `context.documentStore()`, `context.cleanAllMartenData()`. A Testcontainers connection for
a Spring Boot test (`@ServiceConnection`) belongs to the starter (#12) and is not here.

## State in this module

`TestDatabase.current()` is looked up once per JVM, and a test run's fixtures are kept in JUnit's root context.
That is deliberate, and it is test support, not a store: the rule of `NoSharedMutableStateTests` covers `jasperfx`,
`jasperfx-kotlin`, `weasel` and `marten`, and nothing in those depends on this module.

## A handler with no store

`StubEventStream<T>` (`net.jasperfx.events`, in `jasperfx`, #48) is the handle of a fetch for writing with an aggregate and
no database: hand it to the code under test, then read `eventsAppended()`. JasperFx has the same class.

## Left to later nodes

- The daemon and projection helpers (`PauseAllDaemonsAsync`, `WaitForNonStaleProjectionDataAsync`): with the daemon.
- `@ServiceConnection` for Spring Boot: with the starter (#12).

## What the port's own tests use

Moved onto the helpers in #35: the session tests (four classes on `StoreContext` with a `SessionsFixture` each),
`DocumentStorageTests` (on `StoreContext`), `StoreCleanerAndStatisticsTests` and the new `DocumentCleanerTests` (on
`OneOffConfigurationsContext`), and the one-connection data source and wire counter of the session, document and
pipeline-on-sessions tests. `StoreTesting.dropSchema` and the session tests' own `SessionTestStore` and
`SingleConnectionDataSource` are deleted.

Kept, and why:

- `DocumentStoreStorageTests`, `StoreStartupCheckTests` and `TwoStoresTests` build their stores themselves: the
  builder, the AutoCreate rule, the connection's settings and two databases are what they test, which a context
  that builds the store would hide. They drop their schemas with `TestSchemas.drop`.
- `StoreTesting` (`relationExists`, `martenObjects`, `scalarLong`, `appendEvents`): reading the catalog, and seeding
  events under any tenant by calling the store's function for the tests of the store-level calls (the store's own
  append is `session.events`). Not something Marten ships to applications.
- `PipelineStore` (it was `SpikeStore`, in `public`, until #43): the store of the command pipeline's and the
  executor's tests, a `StoreFixture` in the schema `command_pipeline` with two tables of its own, plus the
  pipelines those tests build over their own pools.
- `TestDataSource`: the repository's lane-aware data source, now also what `LaneTestDatabase` hands the helpers.
