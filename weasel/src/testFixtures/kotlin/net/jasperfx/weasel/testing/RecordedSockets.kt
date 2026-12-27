package net.jasperfx.weasel.testing

import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Records every byte pgJDBC writes to the server: a socket factory for the driver's `socketFactory` property. Where
 * [WireCounter] counts messages from the driver's log, this compares two ways of sending the same work byte for byte.
 *
 * ```
 * val sent = SentBytes("ordinary")
 * Db.connect(extra = sent.properties()).use { c -> sent.reset(); …; sent.take() }
 * ```
 */
class SentBytes(private val name: String) : AutoCloseable {
    private val bytes = ByteArrayOutputStream()

    init { recordings[name] = bytes }

    fun properties() = mapOf("socketFactory" to RecordingSocketFactory::class.java.name, "socketFactoryArg" to name)

    /** What was sent since the last call, or since the connection opened. */
    fun take(): ByteArray = synchronized(bytes) { bytes.toByteArray().also { bytes.reset() } }

    fun reset() { take() }

    override fun close() { recordings.remove(name) }

    internal companion object {
        val recordings = ConcurrentHashMap<String, ByteArrayOutputStream>()
    }
}

/** One message to the server: its type letter, and where it stands in what was sent. */
private inline fun forEachMessage(sent: ByteArray, action: (type: Char, from: Int, to: Int) -> Unit) {
    var at = 0
    while (at < sent.size) {
        val length = java.nio.ByteBuffer.wrap(sent, at + 1, 4).int
        action(sent[at].toInt().toChar(), at, at + 1 + length)
        at += 1 + length
    }
}

/**
 * The types of the messages in [sent], a letter each: `P` Parse, `B` Bind, `D` Describe, `E` Execute, `S` Sync, `Q` Query,
 * `C` Close.
 */
fun messageTypes(sent: ByteArray): String = buildString { forEachMessage(sent) { type, _, _ -> append(type) } }

/**
 * [sent] without the messages that close a named statement or a portal. The driver sends those with whatever it sends
 * next, and for a statement nobody uses any longer and the portal of a refused one that is once the garbage collector has
 * found it, so where they stand says nothing about the work compared. [closedPortals] counts them. A Sync right behind
 * them is theirs too: the driver puts it between a close and a simple query, `BEGIN` say.
 */
fun withoutCloses(sent: ByteArray): ByteArray = ByteArrayOutputStream(sent.size).also { kept ->
    var closing = false
    forEachMessage(sent) { type, from, to ->
        if (type != 'C' && !(closing && type == 'S')) kept.write(sent, from, to - from)
        closing = type == 'C'
    }
}.toByteArray()

/** How many messages of [sent] close a portal. */
fun closedPortals(sent: ByteArray): Int {
    var closed = 0
    forEachMessage(sent) { type, from, _ -> if (type == 'C' && sent[from + 5].toInt().toChar() == 'P') closed++ }
    return closed
}

/** Made by the driver, by name. */
class RecordingSocketFactory(private val name: String) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        private var recorded: OutputStream? = null
        override fun getOutputStream(): OutputStream = recorded ?: Recorder(super.getOutputStream(), SentBytes.recordings[name]!!).also { recorded = it }
    }

    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()

    private class Recorder(out: OutputStream, private val to: ByteArrayOutputStream) : FilterOutputStream(out) {
        override fun write(b: Int) { synchronized(to) { to.write(b) }; out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { synchronized(to) { to.write(b, off, len) }; out.write(b, off, len) }
    }
}
