package net.jasperfx.marten.test

import net.jasperfx.marten.QuerySession
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * Counts what pgJDBC puts on the wire, from the driver's own FINEST log: one `Sync` is one round trip. The measure
 * behind "one `saveChanges()` is one round trip".
 *
 * ```java
 * try (WireCounter wire = new WireCounter()) {
 *     session.saveChanges();
 *     assertEquals(2, wire.roundTrips());   // the composite, and COMMIT
 * }
 * ```
 *
 * Open it only around the measured call: it turns the driver's logger to FINEST, which is slow, and puts it back on
 * [close]. The logger is one per JVM, so run counted tests one at a time, or count one thread ([forThisThread]).
 * For an exact count, give the store a [SingleConnectionDataSource]: a pool's own traffic is counted too. A store's
 * first command pays its startup and storage checks, so count after a warm-up command.
 */
class WireCounter private constructor(private val onlyThread: Thread?, private val excludeThread: Thread?) : Handler(), AutoCloseable {
    /** Counts every thread's messages. */
    constructor() : this(null, null)

    private val syncs = AtomicInteger()
    private val parses = AtomicInteger()
    private val binds = AtomicInteger()
    private val executes = AtomicInteger()
    private val frontend = ConcurrentLinkedQueue<String>()
    private val logger = Logger.getLogger("org.postgresql")
    private val oldLevel = logger.level
    private val oldUseParent = logger.useParentHandlers

    init {
        level = Level.ALL
        logger.level = Level.FINEST
        logger.useParentHandlers = false
        logger.addHandler(this)
    }

    /** Round trips: how many `Sync` messages were sent. */
    fun roundTrips(): Int = syncs.get()

    /** `Parse` messages: statements the server was asked to parse. */
    fun parses(): Int = parses.get()

    /** `Bind` messages: one per statement executed. */
    fun binds(): Int = binds.get()

    /** `Execute` messages. */
    fun executes(): Int = executes.get()

    /** Every frontend message as the driver logged it, in order. A `Parse` line holds the statement's text. */
    fun messages(): List<String> = ArrayList(frontend)

    /** Start counting again from zero. */
    fun reset() {
        syncs.set(0); parses.set(0); binds.set(0); executes.set(0)
        frontend.clear()
    }

    override fun publish(record: LogRecord) {
        if (onlyThread != null && Thread.currentThread() !== onlyThread) return
        if (excludeThread != null && Thread.currentThread() === excludeThread) return
        val raw = record.message ?: return
        val message = try {
            if (record.parameters.isNullOrEmpty()) raw else java.text.MessageFormat.format(raw, *record.parameters)
        } catch (_: Exception) {
            raw
        }
        if (!message.contains("FE=>")) return
        frontend.add(message.trim())
        when {
            message.contains("FE=> Sync") -> syncs.incrementAndGet()
            message.contains("FE=> Parse") -> parses.incrementAndGet()
            message.contains("FE=> Bind") -> binds.incrementAndGet()
            message.contains("FE=> Execute") -> executes.incrementAndGet()
        }
    }

    override fun flush() {}

    /** Stop counting and give the driver's logger its level back. */
    override fun close() {
        logger.removeHandler(this)
        logger.level = oldLevel
        logger.useParentHandlers = oldUseParent
    }

    companion object {
        /** Counts only what the calling thread sends (the driver logs on the thread that sends). */
        @JvmStatic
        fun forThisThread(): WireCounter = WireCounter(Thread.currentThread(), null)

        /** Counts every thread but [thread]: a test's own polling, say. */
        @JvmStatic
        fun excluding(thread: Thread): WireCounter = WireCounter(null, thread)

        /** How many round trips [work] made on any thread. */
        @JvmStatic
        fun roundTripsOf(work: Runnable): Int = WireCounter().use { wire ->
            work.run()
            wire.roundTrips()
        }
    }
}

/** A session's own count of round trips: Marten's `IQuerySession.RequestCount`, around one piece of work. */
object SessionRequests {
    /** How many requests [session] made while [work] ran. */
    @JvmStatic
    fun during(session: QuerySession, work: Runnable): Int {
        val before = session.requestCount
        work.run()
        return session.requestCount - before
    }
}

/**
 * A [DataSource] over ONE physical connection, handed out to one caller at a time and never closed by them. It makes
 * two things measurable: what a session sends on the wire, with no pool traffic in between ([WireCounter]), and
 * whether a session holds a connection between calls (asking for the connection while it is out fails).
 *
 * It returns the connection to autocommit and read committed without asking the driver for its state, which would
 * send a statement of its own and spoil the count. Close it when the test class is done.
 */
class SingleConnectionDataSource(source: DataSource) : DataSource, AutoCloseable {
    /** Over one connection of the test run's database ([TestDatabase.current]). */
    constructor() : this(TestDatabase.current().dataSource())

    private val physical: Connection = source.connection
    private val inUse = AtomicBoolean()
    private val handedOut = AtomicInteger()

    /** How many times the connection was handed out. */
    fun checkouts(): Int = handedOut.get()

    /** True while a caller has the connection. */
    val isCheckedOut: Boolean get() = inUse.get()

    override fun getConnection(): Connection {
        if (!inUse.compareAndSet(false, true)) throw SQLException("the single connection is already checked out: something holds it")
        handedOut.incrementAndGet()
        val closed = AtomicBoolean()
        val isolationChanged = AtomicBoolean()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "close" -> {
                    if (closed.compareAndSet(false, true)) {
                        // What a pool does with a returned connection. The isolation is tracked here and not asked of
                        // the driver, which would send a statement of its own and spoil the wire counts.
                        if (!physical.autoCommit) { physical.rollback(); physical.autoCommit = true }
                        if (isolationChanged.get()) physical.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                        inUse.set(false)
                    }
                    null
                }
                "setTransactionIsolation" -> {
                    isolationChanged.set(true)
                    physical.transactionIsolation = args[0] as Int
                    null
                }
                "isClosed" -> closed.get()
                else -> try {
                    method.invoke(physical, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as Connection
    }

    override fun close() = physical.close()
    override fun getConnection(username: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("marten-test")
    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
