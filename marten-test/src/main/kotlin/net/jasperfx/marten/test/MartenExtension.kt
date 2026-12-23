package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.SessionOptions
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.junit.jupiter.api.extension.TestInstancePostProcessor
import java.lang.annotation.Inherited
import java.lang.reflect.Modifier
import kotlin.reflect.KClass

/**
 * A test class on a shared store, with no base class: the JUnit Jupiter form of Marten.Testing's `IntegrationContext`
 * and `StoreContext<T>`.
 *
 * ```java
 * @MartenTest(clearedBeforeEachTest = Invoice.class)
 * class InvoiceTests {
 *     @Test
 *     void an_invoice_is_loaded(DocumentStore store, DocumentSession session) { … }
 * }
 * ```
 *
 * A test method or constructor may ask for the [DocumentStore], a [DocumentSession] or a [QuerySession] (opened for
 * the test and closed after it), the fixture itself, or its [TestSqlLogger].
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@ExtendWith(MartenExtension::class)
annotation class MartenTest(
    /** The shared store the class runs on. One instance per fixture class serves the whole test run. */
    val fixture: KClass<out StoreFixture> = DefaultStoreFixture::class,

    /**
     * Document types emptied before each test: Marten's `ClearedBeforeEachTest`. The store is shared and is not
     * emptied between tests, so name the types the class's assertions count or order; every other type is left alone.
     */
    val clearedBeforeEachTest: Array<KClass<*>> = [],

    /** The kind of session a test is handed. Lightweight by default. */
    val tracking: DocumentTracking = DocumentTracking.NONE,

    /**
     * Remove every schema object of the store before and after each test: Marten's `DestructiveIntegrationContext`.
     * For a class that changes or drops the shared schema.
     */
    val destructive: Boolean = false,
)

/**
 * The JUnit Jupiter extension behind [MartenTest] and the base contexts ([StoreContext], [IntegrationContext],
 * [OneOffConfigurationsContext]). It keeps one [StoreFixture] per fixture class for the whole test run and closes it
 * when the run ends, empties the declared document types before each test, and closes what a test opened after it.
 */
class MartenExtension : TestInstancePostProcessor, BeforeEachCallback, AfterEachCallback, ParameterResolver {

    override fun postProcessTestInstance(testInstance: Any, context: ExtensionContext) {
        if (testInstance is StoreContext<*>) testInstance.bind(fixture(context, testInstance.fixtureType))
    }

    override fun beforeEach(context: ExtensionContext) {
        val instance = context.requiredTestInstance
        if (instance is OneOffConfigurationsContext) return
        val annotation = annotationOf(context)
        val fixture = fixtureFor(context, instance)
        val types = LinkedHashSet<Class<*>>()
        annotation?.clearedBeforeEachTest?.forEach { types.add(it.java) }
        if (instance is StoreContext<*>) types.addAll(instance.typesToClear())
        // The store is built here, before the class's first test, so that whatever its fixture does once (dropping
        // what an earlier run left, say) has happened by the time a test looks at the database.
        val clean = fixture.store.advanced.clean
        if (annotation?.destructive == true) clean.completelyRemoveAll()
        for (type in types) clean.deleteDocumentsByType(type)
        fixture.sql.clear()
        if (instance is StoreContext<*>) instance.runBeforeTest()
    }

    override fun afterEach(context: ExtensionContext) {
        val instance = context.requiredTestInstance
        when (instance) {
            is OneOffConfigurationsContext -> instance.release()
            is StoreContext<*> -> {
                try {
                    instance.runAfterTest()
                } finally {
                    instance.release()
                }
            }
            else -> if (annotationOf(context)?.destructive == true) fixtureFor(context, instance).store.advanced.clean.completelyRemoveAll()
        }
    }

    override fun supportsParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Boolean {
        val type = parameterContext.parameter.type
        return type == DocumentStore::class.java || type == DocumentSession::class.java || type == QuerySession::class.java ||
            type == TestSqlLogger::class.java || isFixture(type)
    }

    override fun resolveParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Any {
        val type = parameterContext.parameter.type
        if (isFixture(type)) return fixture(extensionContext, type.asSubclass(StoreFixture::class.java))
        val fixture = fixtureFor(extensionContext, extensionContext.testInstance.orElse(null))
        return when (type) {
            DocumentStore::class.java -> fixture.store
            TestSqlLogger::class.java -> fixture.sql
            QuerySession::class.java -> closedWith(extensionContext, fixture.store.querySession())
            else -> {
                val tracking = annotationOf(extensionContext)?.tracking ?: DocumentTracking.NONE
                closedWith(extensionContext, fixture.store.openSession(SessionOptions.builder().tracking(tracking).build()))
            }
        }
    }

    private fun isFixture(type: Class<*>): Boolean =
        StoreFixture::class.java.isAssignableFrom(type) && !Modifier.isAbstract(type.modifiers)

    /** The fixture a test class runs on: its context's, or the one its [MartenTest] names. */
    private fun fixtureFor(context: ExtensionContext, instance: Any?): StoreFixture {
        if (instance is StoreContext<*>) return fixture(context, instance.fixtureType)
        if (instance is OneOffConfigurationsContext) throw IllegalStateException(
            "${instance.javaClass.name} builds its own stores: use its store and session members, not a parameter")
        val type: Class<out StoreFixture> = annotationOf(context)?.fixture?.java ?: DefaultStoreFixture::class.java
        return fixture(context, type)
    }

    /** Close [resource] when [context] ends: after the test for a method parameter. */
    private fun <T : AutoCloseable> closedWith(context: ExtensionContext, resource: T): T {
        val store = context.getStore(NAMESPACE)
        val resources = store.get(RESOURCES, Closing::class.java) ?: Closing(TestResources()).also { store.put(RESOURCES, it) }
        resources.resources.add(resource)
        return resource
    }

    companion object {
        private val NAMESPACE: ExtensionContext.Namespace = ExtensionContext.Namespace.create(MartenExtension::class.java)
        private const val RESOURCES = "resources"
        private val creation = Any()

        /**
         * The shared fixture of [type] for this test run: built on first use, the same instance for every class that
         * asks, and closed when the run ends.
         */
        @JvmStatic
        fun <F : StoreFixture> fixture(context: ExtensionContext, type: Class<F>): F {
            val store = context.root.getStore(NAMESPACE)
            val existing = store.get(type, Closing::class.java)
            if (existing != null) return type.cast(existing.fixture)
            synchronized(creation) {
                store.get(type, Closing::class.java)?.let { return type.cast(it.fixture) }
                val constructor = try {
                    type.getDeclaredConstructor()
                } catch (e: NoSuchMethodException) {
                    throw IllegalStateException("${type.name} needs a constructor with no parameter to be a shared StoreFixture", e)
                }
                constructor.trySetAccessible()
                val created = constructor.newInstance()
                store.put(type, Closing(created))
                return created
            }
        }

        private fun annotationOf(context: ExtensionContext): MartenTest? {
            var type: Class<*>? = context.requiredTestClass
            while (type != null) {
                type.getAnnotation(MartenTest::class.java)?.let { return it }
                type = type.enclosingClass
            }
            return null
        }
    }

    /**
     * What JUnit closes when a context's store ends. JUnit 5.13 and later close an [AutoCloseable]; earlier versions
     * close only a `CloseableResource`, so this is both.
     */
    @Suppress("DEPRECATION")
    private class Closing(private val closeable: AutoCloseable) : AutoCloseable, ExtensionContext.Store.CloseableResource {
        val fixture: StoreFixture? get() = closeable as? StoreFixture
        val resources: TestResources get() = closeable as TestResources
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            closeable.close()
        }
    }
}
