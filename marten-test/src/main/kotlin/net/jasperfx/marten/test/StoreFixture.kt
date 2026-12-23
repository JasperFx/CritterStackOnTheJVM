package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.weasel.schema.AutoCreate
import javax.sql.DataSource

/**
 * A store shared by every test class that asks for it, built once per test run on first use and closed when the run
 * ends: Marten.Testing's `StoreFixture`. A subclass names its schema and configures the store:
 *
 * ```java
 * public final class OrdersFixture extends StoreFixture {
 *     public OrdersFixture() { super("orders_tests"); }
 *     @Override protected void configure(StoreOptions.Builder options) {
 *         options.registerDocumentType(Order.class);
 *     }
 * }
 * ```
 *
 * Each fixture class needs a schema name of its own, never `public`. The store creates and migrates its schema as it
 * goes (`AutoCreate.ALL`, which [configure] may change) and reports to [sql]. [MartenExtension] keeps one instance per
 * fixture class for the run; a fixture needs a public constructor with no parameter for that.
 *
 * Nothing here uses JUnit: under another test framework, keep an instance for the run and [close] it at the end.
 */
abstract class StoreFixture protected constructor(schemaName: String) : AutoCloseable {
    /** The schema the fixture's store lives in. */
    val schemaName: String = TestSchemas.checked(schemaName)

    /**
     * The SQL the store sends, recorded and not echoed: `sql.setEcho(true)` writes it to the test's output.
     * [MartenExtension] clears it before each test.
     */
    val sql: TestSqlLogger = TestSqlLogger(echo = false)

    private val lock = Any()
    @Volatile private var built: DocumentStore? = null

    /** The store, built on first use. */
    val store: DocumentStore
        get() = built ?: synchronized(lock) {
            built ?: build().also { store ->
                initialize(store)
                StoreData.populate(store, initialData())
                built = store
            }
        }

    /** True once [store] was asked for. */
    val isStoreBuilt: Boolean get() = built != null

    /** The data source of the store: the test run's database ([TestDatabase.current]) unless overridden. */
    protected open fun dataSource(): DataSource = TestDatabase.current().dataSource()

    /** The store's settings beyond its schema. A fixture that sets its own observer gives up [sql]. */
    protected open fun configure(options: StoreOptions.Builder) {}

    /** Runs once, right after the store is built and before anyone uses it. */
    protected open fun initialize(store: DocumentStore) {}

    /**
     * The data the store starts from: Marten's `StoreOptions.InitialData`. Stored once the store is built and
     * [initialize] has run, and again by every [resetAllData]. None by default.
     */
    protected open fun initialData(): List<InitialData> = emptyList()

    /**
     * Delete every document and every event of the fixture's store, keeping its tables, then store [initialData]
     * again: Marten's `Advanced.ResetAllData()`.
     */
    fun resetAllData() = StoreData.resetAllData(store, initialData())

    private fun build(): DocumentStore {
        val options = StoreOptions.builder(dataSource())
            .databaseSchemaName(schemaName)
            .autoCreate(AutoCreate.ALL)
            .observer(sql)
            .migrationLogger(sql)
        configure(options)
        return options.buildStore()
    }

    override fun close() {
        built?.close()
    }
}

/**
 * The store most tests share: every setting at its default, in the schema [SCHEMA]. Marten.Testing's
 * `DefaultStoreFixture`. Whatever an earlier run left in the schema is removed once, when the store is built, and
 * never again: tests on it name the document types they need emptied ([MartenTest.clearedBeforeEachTest],
 * [StoreContext.clearedBeforeEachTest]).
 */
class DefaultStoreFixture : StoreFixture(SCHEMA) {
    override fun initialize(store: DocumentStore) {
        store.advanced.clean.completelyRemoveAll()
    }

    companion object {
        /** Marten's default store works in `public`; a JVM test helper never does. */
        const val SCHEMA: String = "integration"
    }
}
