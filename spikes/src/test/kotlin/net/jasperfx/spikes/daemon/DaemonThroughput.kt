package net.jasperfx.spikes.daemon

import net.jasperfx.projections.AsyncOptions
import net.jasperfx.weasel.testing.Db
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Duration

/**
 * A daemon catching up on events that are all there, Marten's and this one's in turn: `./gradlew :spikes:daemonThroughput`.
 * Not a test, and no part of any gate.
 *
 * The events are written once. Before each run the documents and the progression are removed and the tables vacuumed.
 * Each process makes [RUNS] runs, so the first is cold and the later ones are not; the processes of the two runtimes
 * alternate. Both sides have the same pool, batch size and hopper.
 */
object DaemonThroughput {
    private const val SCHEMA = "spike_daemon_throughput"
    private const val RUNS = 6
    private const val PROCESSES = 3

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "jvm") return child(args[1].toInt())
        val results = File(DotnetDaemon.directory, "throughput.md")
        results.writeText("| events | streams | batch | runtime | process | run | ms | events/s | CPU ms | allocated/event |\n|---|---|---|---|---|---|---|---|---|---|\n")
        for ((streams, legs) in listOf(20_000 to 8, 400 to 480)) {
            seed(streams, legs)
            for (batch in listOf(500, 5_000)) for (process in 1..PROCESSES) {
                Jvm(batch).use { jvm -> runs(results, streams, batch, "JVM", process, jvm::catchUp) }
                DotnetDaemon(SCHEMA, Db.directPort, "--batch", "$batch", "--hopper", "${batch * 2}", "--timing", "default").use { net ->
                    runs(results, streams, batch, ".NET", process) {
                        val answer = net.ask("catchup")
                        net.ask("stop")
                        listOf("events", "milliseconds", "cpuMilliseconds", "allocatedBytes").map { answer[it].asDouble() }
                    }
                }
            }
        }
    }

    private fun runs(results: File, streams: Int, batch: Int, runtime: String, process: Int, catchUp: () -> List<Double>) {
        for (run in 1..RUNS) {
            Db.exec("truncate spike_daemon_throughput.mt_doc_trip")
            Db.exec("delete from spike_daemon_throughput.mt_event_progression where name = 'Trip:All'")
            Db.exec("vacuum analyze spike_daemon_throughput.mt_event_progression")
            Db.exec("checkpoint")
            val (events, millis, cpu, allocated) = catchUp()
            Consistency.check(SCHEMA, events.toLong())
            results.appendText("| %.0f | %d | %d | %s | %d | %d | %.0f | %.0f | %.0f | %.0f |%n".format(events, streams, batch, runtime, process, run, millis, events * 1000 / millis, cpu, allocated / events))
        }
    }

    private fun seed(streams: Int, legs: Int) {
        Db.exec("drop schema if exists spike_daemon_throughput cascade")
        Trips.pool().use { pool ->
            Trips.store(SCHEMA, pool).use { store ->
                store.storage.applyAllConfiguredChangesToDatabase()
                Trips.append(store, streams, legs)
            }
        }
        Db.exec("vacuum analyze spike_daemon_throughput.mt_events")
        Db.exec("vacuum analyze spike_daemon_throughput.mt_streams")
    }

    /** A process of this side, as [DotnetDaemon] is one of the other. */
    private class Jvm(batch: Int) : AutoCloseable {
        private val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx2g", "-cp", System.getProperty("java.class.path"),
            DaemonThroughput::class.java.name, "jvm", "$batch",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val input = process.outputStream.bufferedWriter()
        private val output = process.inputStream.bufferedReader()

        fun catchUp(): List<Double> {
            input.write("catchup\n")
            input.flush()
            while (true) {
                val line = output.readLine() ?: throw AssertionError("the process ended")
                if (line.startsWith("answer ")) return line.removePrefix("answer ").split(' ').map(String::toDouble)
            }
        }

        override fun close() { input.close(); process.waitFor() }
    }

    private fun child(batch: Int) {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        Trips.pool().use { pool ->
            Trips.store(SCHEMA, pool).use { store ->
                while (readlnOrNull() != null) {
                    val end = Db.scalarLong("select max(seq_id) from spike_daemon_throughput.mt_events")
                    val allocated = threads.totalThreadAllocatedBytes
                    val cpu = system.processCpuTime
                    val start = System.nanoTime()
                    val node = Trips.node(store, net.jasperfx.events.daemon.DaemonSettings(), AsyncOptions().batchSize(batch).maximumHopperSize(batch * 2))
                    node.start()
                    await("the end", Duration.ofMinutes(10)) { node.shard.position == end }
                    val millis = (System.nanoTime() - start) / 1e6
                    println("answer $end $millis ${(system.processCpuTime - cpu) / 1e6} ${threads.totalThreadAllocatedBytes - allocated}")
                    node.close()
                }
            }
        }
    }
}
