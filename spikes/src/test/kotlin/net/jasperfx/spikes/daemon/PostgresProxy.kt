package net.jasperfx.spikes.daemon

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * A proxy in front of PostgreSQL that reads the frontend's messages, so that a test can cut a connection exactly at a
 * statement. It belongs to the test that made it: nothing else on the machine goes through it, which is why these
 * tests are not `disruptive` as those that use the shared Toxiproxy are.
 *
 * It also records the [trips] a client makes, by one rule for pgJDBC and Npgsql: a round trip starts with a message
 * sent while the server owes no answer. So statements sent together count once, however many Syncs they have.
 */
class PostgresProxy(private val targetPort: Int) : AutoCloseable {
    /** What happens to a connection that executes a statement the test waits for. */
    enum class Fault {
        /** The server never sees the statement. */
        BEFORE,

        /** The server carries it out, and its answer is lost. */
        ANSWER_LOST,
    }

    /** One round trip: the connection it was on, in the order they were opened, and the statements executed in it. */
    class Trip(val connection: Int, val statements: MutableList<String> = CopyOnWriteArrayList()) {
        val startedAt: Long = System.nanoTime()

        /** When the server had answered all of it, or 0. */
        @Volatile var endedAt: Long = 0

        override fun toString() = "$connection: " + statements.joinToString("; ")
    }

    private class Trigger(val matches: (String) -> Boolean, val fault: Fault, var skip: Int)

    private val server = ServerSocket().also { it.bind(InetSocketAddress("127.0.0.1", 0)) }
    private val connections: MutableSet<Link> = ConcurrentHashMap.newKeySet()

    @Volatile private var trigger: Trigger? = null
    @Volatile private var refusing = false

    private val opened = AtomicInteger()

    /** Every round trip so far, the startup of a connection left out. Clear it to measure from here on. */
    val trips: MutableList<Trip> = CopyOnWriteArrayList()

    /** How many connections a trigger has cut. */
    val cuts = AtomicInteger()

    val port: Int get() = server.localPort

    init {
        Thread.ofVirtual().name("proxy-accept").start {
            while (!server.isClosed) try { accept(server.accept()) } catch (_: IOException) { /* closed */ }
        }
    }

    /** The next execution, after [skip] others, of a statement whose text satisfies [matches] is cut. */
    fun cutNext(fault: Fault, skip: Int = 0, matches: (String) -> Boolean) { trigger = Trigger(matches, fault, skip) }

    fun cutNextCommit(fault: Fault, skip: Int = 0) = cutNext(fault, skip) { it.trim().equals("COMMIT", ignoreCase = true) }

    /** Every open connection is cut, and new ones are refused until [restore]. */
    fun goAway() { refusing = true; cutAll() }

    fun restore() { refusing = false }

    fun cutAll() { for (link in connections) link.close() }

    /** On the connections open now nothing passes any more, and nobody is told. New connections work. */
    fun stallOpenConnections() { for (link in connections) link.stalled = true }

    override fun close() { server.close(); cutAll() }

    private fun accept(client: Socket) {
        if (refusing) { client.close(); return }
        val target = try { Socket("127.0.0.1", targetPort) } catch (_: IOException) { client.close(); return }
        client.tcpNoDelay = true
        target.tcpNoDelay = true
        val link = Link(client, target, opened.incrementAndGet())
        connections.add(link)
        for (pump in listOf(link::frontend, link::backend)) Thread.ofVirtual().name("proxy-pump").start {
            try { pump() } catch (_: IOException) { /* either side went away */ } finally {
                link.close(); connections.remove(link)
            }
        }
    }

    private inner class Link(private val client: Socket, private val target: Socket, private val number: Int) {
        private val statements = HashMap<String, String>()
        @Volatile private var loseAnswer = false
        @Volatile var stalled = false
        private val closed = CountDownLatch(1)
        private val owed = AtomicInteger(1) // the startup is answered with a ReadyForQuery too
        @Volatile private var trip = Trip(number)
        private var open = false // a trip has begun and nothing of it asks for an answer yet

        fun close() { client.close(); target.close(); closed.countDown() }

        private fun passStall() { if (stalled) closed.await() }

        fun frontend() {
            val input = DataInputStream(client.getInputStream().buffered(1 shl 16))
            val output = target.getOutputStream().buffered(1 shl 16)
            startup(input, output)
            while (true) {
                val type = input.read()
                if (type < 0) return
                val length = input.readInt()
                val body = ByteArray(length - 4).also(input::readFully)
                val executed = when (type.toChar()) {
                    'P' -> { statements[text(body, 0)] = text(body, end(body, 0) + 1); null }
                    'B' -> statements[text(body, end(body, 0) + 1)]
                    'Q' -> text(body, 0)
                    else -> null
                }
                if (executed != null && isTriggered(executed)) {
                    cuts.incrementAndGet()
                    if (!loseAnswer) return
                }
                record(type.toChar(), executed)
                passStall()
                output.write(type)
                output.write(intBytes(length))
                output.write(body)
                if (input.available() == 0) output.flush()
            }
        }

        private fun record(type: Char, executed: String?) {
            if (type == 'p' || type == 'X') return // the password, and the goodbye, which has no answer
            if (owed.get() == 0 && !open) trip = Trip(number).also { trips.add(it); open = true }
            if (executed != null) trip.statements.add(executed)
            if (type == 'S' || type == 'Q') { owed.incrementAndGet(); open = false }
        }

        private fun isTriggered(sql: String): Boolean = synchronized(this@PostgresProxy) {
            val waiting = trigger ?: return false
            if (!waiting.matches(sql)) return false
            if (waiting.skip-- > 0) return false
            trigger = null
            if (waiting.fault == Fault.ANSWER_LOST) loseAnswer = true
            true
        }

        /** The untyped packets: an encryption request is refused here, and the startup itself goes on to the server. */
        private fun startup(input: DataInputStream, output: OutputStream) {
            while (true) {
                val length = input.readInt()
                val body = ByteArray(length - 4).also(input::readFully)
                val code = ((body[0].toInt() and 0xFF) shl 24) or ((body[1].toInt() and 0xFF) shl 16) or ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                if (code == SSL_REQUEST || code == GSS_REQUEST) {
                    client.getOutputStream().run { write('N'.code); flush() }
                    continue
                }
                output.write(intBytes(length))
                output.write(body)
                output.flush()
                return
            }
        }

        private fun intBytes(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

        fun backend() {
            val input = DataInputStream(target.getInputStream().buffered(1 shl 16))
            val output = client.getOutputStream().buffered(1 shl 16)
            while (true) {
                val type = input.read()
                if (type < 0) return
                val length = input.readInt()
                val body = ByteArray(length - 4).also(input::readFully)
                if (loseAnswer) return
                passStall()
                if (type == 'Z'.code) { trip.endedAt = System.nanoTime(); owed.decrementAndGet() }
                output.write(type)
                output.write(intBytes(length))
                output.write(body)
                if (input.available() == 0) output.flush()
            }
        }

        private fun end(body: ByteArray, from: Int): Int { var i = from; while (body[i] != 0.toByte()) i++; return i }
        private fun text(body: ByteArray, from: Int) = String(body, from, end(body, from) - from, Charsets.UTF_8)
    }

    private companion object {
        const val SSL_REQUEST = 80877103
        const val GSS_REQUEST = 80877104
    }
}
