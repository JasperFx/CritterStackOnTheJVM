package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.extension.ExtendWith
import java.sql.SQLException
import java.util.function.Consumer
import javax.sql.DataSource

/**
 * Base class for tests on a store shared across test classes: Marten.Testing's `StoreContext<T>`. The fixture is
 * built once per test run ([MartenExtension]); a test gets [store] and a [session] of its own, closed after it.
 *
 * ```kotlin
 * class OrderTests : StoreContext<OrdersFixture>(OrdersFixture::class.java) {
 *     override fun clearedBeforeEachTest() = listOf(Order::class.java)
 *
 *     @Test fun an_order_is_loaded() { … session.load(Order::class.java, id) … }
 * }
 * ```
 */
@ExtendWith(MartenExtension::class)
abstract class StoreContext<F : StoreFixture> protected constructor(internal val fixtureType: Class<F>) {
    private var bound: F? = null
    private var opened: DocumentSession? = null

    /** The shared fixture. */
    protected val fixture: F
        get() = bound ?: throw IllegalStateException("${javaClass.name} has no fixture yet: it runs under MartenExtension, which the base class registers")

    /** The store the test works on: the fixture's. Marten's `theStore`. */
    protected open val store: DocumentStore get() = fixture.store

    /** The kind of session [session] opens. Set it before the first use of [session]. Lightweight by default. */
    protected var documentTracking: DocumentTracking = DocumentTracking.NONE

    /** What this test opened; closed after it, the last first. Add what the test builds itself. */
    protected val resources: TestResources = TestResources()

    /** The test's session, opened on first use and closed after the test: Marten's `theSession`. */
    protected val session: DocumentSession
        get() = opened ?: resources.add(store.openSession(SessionOptions.builder().tracking(documentTracking).build())).also { opened = it }

    /** The SQL the store sent during this test. */
    protected val sql: TestSqlLogger get() = fixture.sql

    /**
     * Document types to empty before each test of this class: Marten's `ClearedBeforeEachTest`. The store is shared
     * and deliberately not emptied between tests, so a test that counts or orders the documents of a type passes
     * only while it runs before its neighbours. Name the types the assertions depend on; nothing else is touched.
     */
    protected open fun clearedBeforeEachTest(): List<Class<*>> = emptyList()

    /** Runs before each test, after the declared types were emptied: Marten's `fixtureSetup`. */
    protected open fun beforeTest() {}

    /** Runs after each test, before its resources are closed. */
    protected open fun afterTest() {}

    /** Close the test's session now; the next use of [session] opens a new one. */
    protected fun closeSession() {
        val current = opened ?: return
        opened = null
        resources.remove(current)
        current.close()
    }

    /**
     * Empty the fixture's store of documents and events and store the fixture's initial data again: Marten's
     * `ResetAllData()`. For a test, or a [beforeTest], that needs exactly the data the fixture starts from.
     */
    protected fun resetAllData() = fixture.resetAllData()

    internal fun bind(fixture: StoreFixture) { bound = fixtureType.cast(fixture) }
    internal fun typesToClear(): List<Class<*>> = clearedBeforeEachTest()
    internal fun runBeforeTest() = beforeTest()
    internal fun runAfterTest() = afterTest()

    internal open fun release() {
        opened = null
        resources.closeAll()
    }
}

/**
 * Base class for tests on the default shared store ([DefaultStoreFixture]): Marten.Testing's `IntegrationContext`.
 * Most document tests are written on it. A test that needs other settings builds a store of its own for that test
 * with [storeOptions].
 */
abstract class IntegrationContext : StoreContext<DefaultStoreFixture>(DefaultStoreFixture::class.java) {
    private var oneOff: DocumentStore? = null

    override val store: DocumentStore get() = oneOff ?: fixture.store

    /**
     * Replace the store for this test with one built from [configure], in a schema named for the test class
     * ([TestSchemas.forClass]), and return that schema's name: Marten's `StoreOptions(configure)`. The schema is not
     * emptied; a class whose tests need that is a [OneOffConfigurationsContext].
     */
    protected fun storeOptions(configure: Consumer<StoreOptions.Builder>): String {
        closeSession()
        val options = StoreOptions.builder(TestDatabase.current().dataSource())
            .databaseSchemaName(TestSchemas.forClass(javaClass))
            .autoCreate(AutoCreate.ALL)
            .observer(sql)
            .migrationLogger(sql)
        configure.accept(options)
        val built = resources.add(options.buildStore())
        TestSchemas.checked(built.options.databaseSchemaName)
        oneOff = built
        return built.options.databaseSchemaName
    }

    /**
     * Another store with the settings of the shared one, in the same schema: Marten's `SeparateStore()`. Closed after
     * the test.
     */
    protected fun separateStore(): DocumentStore = resources.add(
        StoreOptions.builder(TestDatabase.current().dataSource()).databaseSchemaName(fixture.schemaName).autoCreate(AutoCreate.ALL).buildStore())

    /** A session of the given kind on [store], closed after the test: Marten's `OpenSession(tracking)`. */
    protected fun openSession(tracking: DocumentTracking): DocumentSession =
        resources.add(store.openSession(SessionOptions.builder().tracking(tracking).build()))

    internal override fun release() {
        oneOff = null
        super.release()
    }
}

/**
 * Base class for tests that change or drop the shared store's schema: Marten.Testing's
 * `DestructiveIntegrationContext`. Every schema object of the store is removed before each test and again after it,
 * so the next class finds the store as a new one would.
 */
abstract class DestructiveIntegrationContext : IntegrationContext() {
    override fun beforeTest() {
        fixture.store.advanced.clean.completelyRemoveAll()
    }

    override fun afterTest() {
        fixture.store.advanced.clean.completelyRemoveAll()
    }
}

/**
 * Base class for tests whose stores are all built from the test's own settings, in a schema of the test class's own:
 * Marten.Testing's `OneOffConfigurationsContext`. Nothing is shared with another class.
 *
 * ```kotlin
 * class RevisionTests : OneOffConfigurationsContext() {
 *     @Test fun revisions_start_at_one() {
 *         storeOptions { it.document(Ledger::class.java) { m -> m.useNumericRevisions(true) } }
 *         … session …
 *     }
 * }
 * ```
 *
 * The schema is named for the class ([TestSchemas.forClass]) unless the constructor is given a name, and is dropped
 * each time [storeOptions] builds a store, so every test starts on an empty one.
 */
@ExtendWith(MartenExtension::class)
abstract class OneOffConfigurationsContext protected constructor(schemaName: String?) {
    /** In the schema named for the test class. */
    protected constructor() : this(null)

    /** The schema every store of this class lives in. */
    val schemaName: String = TestSchemas.checked(schemaName ?: TestSchemas.forClass(javaClass))

    /** What this test opened; closed after it, the last first. */
    protected val resources: TestResources = TestResources()

    /** The SQL the stores of this test sent, recorded and not echoed. */
    protected val sql: TestSqlLogger = TestSqlLogger(echo = false)

    private var current: DocumentStore? = null
    private var opened: DocumentSession? = null

    /** The data source of the stores: the test run's database ([TestDatabase.current]) unless overridden. */
    protected open fun dataSource(): DataSource = TestDatabase.current().dataSource()

    /**
     * Settings every store [storeOptions] builds starts from, ahead of the test's own: for a class whose tests run
     * once per value of one setting (Marten's theories over an append mode, a tenancy style), with a leaf class per
     * value. Nothing by default.
     */
    protected open fun configureEveryStore(options: StoreOptions.Builder) {}

    /**
     * Drop the schema and build the test's store from [configure]: Marten's `StoreOptions(configure)`. The store
     * creates and migrates its schema as it goes (`AutoCreate.ALL`), which [configure] may change.
     */
    protected fun storeOptions(configure: Consumer<StoreOptions.Builder>): DocumentStore = storeOptions(true, configure)

    /** [storeOptions], keeping what is in the schema when [cleanAll] is false. */
    protected fun storeOptions(cleanAll: Boolean, configure: Consumer<StoreOptions.Builder>): DocumentStore =
        try {
            build(cleanAll, configure)
        } catch (e: SQLException) {
            // Marten's context does the same: dropping a schema can deadlock with a neighbour's leftover session.
            if (e.sqlState != DEADLOCK_DETECTED) throw e
            Thread.sleep(250)
            build(cleanAll, configure)
        }

    private fun build(cleanAll: Boolean, configure: Consumer<StoreOptions.Builder>): DocumentStore {
        closeSession()
        val source = dataSource()
        val options = StoreOptions.builder(source).databaseSchemaName(schemaName).autoCreate(AutoCreate.ALL).observer(sql).migrationLogger(sql)
        configureEveryStore(options)
        configure.accept(options)
        if (cleanAll) TestSchemas.drop(source, schemaName)
        val built = resources.add(options.buildStore())
        TestSchemas.checked(built.options.databaseSchemaName)
        current = built
        return built
    }

    /**
     * Another store in the same schema, with the store's default settings and then [configure]: Marten's
     * `SeparateStore(configure)`, for tests of schema detection and migration. Closed after the test.
     */
    @JvmOverloads
    protected fun separateStore(configure: Consumer<StoreOptions.Builder> = Consumer { }): DocumentStore {
        val options = StoreOptions.builder(dataSource()).databaseSchemaName(schemaName)
        configure.accept(options)
        return resources.add(options.buildStore())
    }

    /** The test's store: the one [storeOptions] built last, or one with every default. Marten's `theStore`. */
    protected var store: DocumentStore
        get() = current ?: storeOptions { }
        set(value) {
            closeSession()
            current = value
        }

    /** A lightweight session on [store], opened on first use and closed after the test: Marten's `theSession`. */
    protected val session: DocumentSession
        get() = opened ?: resources.add(store.lightweightSession()).also { opened = it }

    /** Close the test's session now; the next use of [session] opens a new one. */
    protected fun closeSession() {
        val session = opened ?: return
        opened = null
        resources.remove(session)
        session.close()
    }

    internal fun release() {
        opened = null
        current = null
        resources.closeAll()
    }

    private companion object {
        const val DEADLOCK_DETECTED = "40P01"
    }
}
