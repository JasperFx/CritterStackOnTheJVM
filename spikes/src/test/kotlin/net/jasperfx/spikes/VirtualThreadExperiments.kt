package net.jasperfx.spikes

import jdk.jfr.Recording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Issue #52, questions 4 and 5: what still pins a virtual thread to its carrier on the JDK in use, and what an
 * interrupt or a cancelled coroutine does to work that is blocked. No database. The tables are written to
 * `build/spike-results/`; `docs/spikes/04-concurrency-primitives/FINDINGS.md` quotes them.
 */
class VirtualThreadExperiments {
    /** Its initializer blocks, so the thread that first uses it blocks under the JVM's own native frame. */
    private object SlowToInitialize { init { Thread.sleep(PAUSE) } fun touch() = Unit }
    private object SlowForAnother { init { Thread.sleep(PAUSE * 3) } fun touch() = Unit }

    @Test
    fun `what pins a virtual thread`() {
        val monitor = Object()
        val lock = ReentrantLock()
        val cases = linkedMapOf<String, () -> Unit>(
            "sleep inside `synchronized`" to { synchronized(monitor) { Thread.sleep(PAUSE) } },
            "wait to enter a `synchronized` another thread holds" to {
                whileAnotherThread({ held -> synchronized(monitor) { held(); Thread.sleep(PAUSE) } }) { synchronized(monitor) { } }
            },
            "`Object.wait`" to { synchronized(monitor) { monitor.wait(PAUSE) } },
            "wait for a `ReentrantLock`" to {
                whileAnotherThread({ held -> lock.withLock { held(); Thread.sleep(PAUSE) } }) { lock.withLock { } }
            },
            "`BlockingQueue.poll` with a timeout" to { ArrayBlockingQueue<Any>(1).poll(PAUSE, TimeUnit.MILLISECONDS) },
            "read from a socket" to { withSilentSocket { it.soTimeout = PAUSE.toInt(); runCatching { it.getInputStream().read() } } },
            "sleep in a method called through reflection" to { javaClass.getMethod("sleepBriefly").invoke(this) },
            "sleep inside a class initializer" to { SlowToInitialize.touch() },
            "wait for a class another thread is initializing" to {
                val started = CountDownLatch(1)
                val first = Thread.ofPlatform().start { started.countDown(); SlowForAnother.touch() }
                started.await(); Thread.sleep(PAUSE); SlowForAnother.touch(); first.join()
            },
            "sleep in a callback from native code (the C library's `qsort`)" to { sortWithASleepingComparator() },
        )
        val pinned = cases.mapValues { (_, body) -> pinnedReasons(body) }
        Results.line("virtual-thread-pinning", buildString {
            appendLine("JDK ${Runtime.version()}, `jdk.VirtualThreadPinned` with no threshold\n")
            appendLine("| The virtual thread blocks in | Pins its carrier | The JVM's reason |\n|---|---|---|")
            for ((case, reasons) in pinned) appendLine("| $case | ${if (reasons.isEmpty()) "no" else "**yes**"} | ${reasons.joinToString()} |")
        }.trimEnd())
        assertEquals(cases.keys.drop(7), pinned.filterValues { it.isNotEmpty() }.keys.toList())
    }

    @Test
    fun `what an interrupt does to a thread that reads from a socket`() {
        val rows = listOf(true, false).map { virtual ->
            var outcome = "still reading 300 ms later"
            var closed = false
            withSilentSocket { socket ->
                val reader = (if (virtual) Thread.ofVirtual() else Thread.ofPlatform().daemon()).start {
                    outcome = runCatching { socket.getInputStream().read() }.fold({ "read $it" }, { "`${it.javaClass.simpleName}: ${it.message}`" })
                }
                Thread.sleep(PAUSE)
                reader.interrupt()
                reader.join(300)
                closed = socket.isClosed
                Triple(virtual, outcome, closed)
            }
        }
        Results.line("interrupt-socket-read", buildString {
            appendLine("| Thread | After `interrupt()` | The socket is closed |\n|---|---|---|")
            for ((virtual, outcome, closed) in rows) appendLine("| ${if (virtual) "virtual" else "platform"} | $outcome | ${if (closed) "**yes**" else "no"} |")
        }.trimEnd())
        assertEquals(listOf(true, false), rows.map { it.third })
    }

    @Test
    fun `what cancelling a coroutine does to a blocking call`() = runBlocking {
        fun millis(start: Long) = Duration.ofNanos(System.nanoTime() - start).toMillis()
        suspend fun cancelAfterStart(block: suspend () -> Unit): Long {
            val job = CoroutineScope(Dispatchers.IO).launch { block() }
            Thread.sleep(PAUSE)
            val start = System.nanoTime()
            job.cancelAndJoin()
            return millis(start)
        }
        val plain = cancelAfterStart { Thread.sleep(1_000) }
        val interruptible = cancelAfterStart { runInterruptible { Thread.sleep(1_000) } }
        Results.line("coroutine-cancellation", buildString {
            appendLine("| A coroutine blocked for 1,000 ms, cancelled after $PAUSE ms | `cancelAndJoin` returned after |\n|---|---:|")
            appendLine("| called directly | $plain ms |\n| inside `runInterruptible` | $interruptible ms |")
        }.trimEnd())
        assertTrue(plain > 700) { "the blocking call was cut short: $plain ms" }
        assertTrue(interruptible < 300) { "the blocking call was not interrupted: $interruptible ms" }
    }

    fun sleepBriefly() = Thread.sleep(PAUSE)

    /** The reasons of the pinned events of one virtual thread that runs [body]. */
    private fun pinnedReasons(body: () -> Unit): Set<String> {
        val file = Files.createTempFile("pinned", ".jfr")
        try {
            Recording().use { recording ->
                recording.enable("jdk.VirtualThreadPinned").withoutThreshold().withStackTrace()
                recording.start()
                val subject = Thread.ofVirtual().name("subject").start(body)
                subject.join()
                recording.stop()
                recording.dump(file)
                return jdk.jfr.consumer.RecordingFile.readAllEvents(file)
                    .filter { it.eventType.name == "jdk.VirtualThreadPinned" && it.thread?.javaThreadId == subject.threadId() }
                    .map { it.getString("pinnedReason") }.toSortedSet()
            }
        } finally {
            Files.delete(file)
        }
    }

    private fun whileAnotherThread(holds: (held: () -> Unit) -> Unit, body: () -> Unit) {
        val held = CountDownLatch(1)
        val holder = Thread.ofPlatform().start { holds(held::countDown) }
        held.await()
        body()
        holder.join()
    }

    private fun <T> withSilentSocket(body: (Socket) -> T): T =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { socket -> server.accept().use { body(socket) } }
        }

    private fun sortWithASleepingComparator() = Arena.ofConfined().use { arena ->
        val linker = Linker.nativeLinker()
        val qsort = linker.downcallHandle(linker.defaultLookup().find("qsort").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS))
        val compare = MethodHandles.lookup().findStatic(VirtualThreadExperiments::class.java, "compareSlowly",
            MethodType.methodType(Int::class.java, MemorySegment::class.java, MemorySegment::class.java))
        val callback = linker.upcallStub(compare, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS), arena)
        qsort.invokeWithArguments(arena.allocateFrom(ValueLayout.JAVA_INT, 2, 1), 2L, 4L, callback)
        Unit
    }

    companion object {
        private const val PAUSE = 50L

        @JvmStatic
        fun compareSlowly(a: MemorySegment, b: MemorySegment): Int { Thread.sleep(PAUSE); return a.address().compareTo(b.address()) }
    }
}
