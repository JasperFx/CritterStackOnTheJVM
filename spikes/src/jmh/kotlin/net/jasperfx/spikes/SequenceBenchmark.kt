package net.jasperfx.spikes

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.spikes.sequences.BuyerTag
import net.jasperfx.spikes.sequences.ItemPicked
import net.jasperfx.spikes.sequences.Parcel
import net.jasperfx.spikes.sequences.SeatTag
import net.jasperfx.spikes.sequences.SequenceStudy
import net.jasperfx.spikes.sequences.StudyModel
import net.jasperfx.spikes.sequences.Way
import net.jasperfx.weasel.testing.Db
import org.openjdk.jmh.annotations.*
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * What a good save pays for each [Way] of knowing its sequences (#54), against local PostgreSQL: a whole `saveChanges()`
 * of the store, from the open session to the rollback, so that identical saves replay forever. Only the sending of the
 * page differs between the ways; NOTICE and SPLIT also build a second unit of work, so their allocation is an upper
 * bound. `commits = true` commits instead, for the time of a whole save on this machine.
 *
 * `./gradlew :spikes:jmh -Pjmh.includes=SequenceBenchmark -Pjmh.fork=5`, alone on the machine.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
open class SequenceBenchmark {
    @Param("ONE_EVENT", "HUNDRED_EVENTS", "TWENTY_FIVE_STREAMS", "EVENTS_AND_DOCUMENTS", "TAGGED", "QUICK_START")
    lateinit var shape: String

    @Param("TODAY", "HANDLER", "NOTICE", "SPLIT")
    lateinit var way: String

    @Param("false")
    var commits: Boolean = false

    private lateinit var store: DocumentStore
    private lateinit var pool: HikariDataSource
    private lateinit var study: SequenceStudy
    private val ids = List(25) { UUID.randomUUID() }
    private val hundred = Array(100) { ItemPicked("sku-$it", it) }
    private val seat = SeatTag(UUID.randomUUID())
    private val buyer = BuyerTag(UUID.randomUUID())

    @Setup
    fun setup() {
        val schema = "spike_sequence_benchmark"
        val quick = shape == "QUICK_START"
        TestSchemas.drop(TestDataSource(), schema)
        store = StudyModel.options(TestDataSource(), schema, if (quick) EventAppendMode.QUICK else EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, tagged = shape == "TAGGED")
        store.lightweightSession().use { s ->
            for (id in ids) s.events.startStream(id, hundred[0])
            s.store(Parcel(title = "stored"))
            s.saveChanges()
        }
        pool = Db.dataSource(maxPool = 1)
        study = SequenceStudy(store, pool, Way.valueOf(way), rollbackInsteadOfCommit = !commits).also { it.record = false }
    }

    @TearDown
    fun tearDown() { store.close(); pool.close() }

    @Benchmark
    fun save() {
        study.session().use { s ->
            add(s)
            s.saveChanges()
        }
    }

    private fun add(s: DocumentSession) {
        when (shape) {
            "ONE_EVENT" -> s.events.append(ids[0], hundred[0])
            "HUNDRED_EVENTS" -> s.events.append(ids[0], *hundred)
            "TWENTY_FIVE_STREAMS" -> for (id in ids) s.events.append(id, hundred[0])
            "EVENTS_AND_DOCUMENTS" -> {
                s.events.append(ids[0], hundred[0], hundred[1], hundred[2])
                val first = UUID.randomUUID()
                val second = UUID.randomUUID()
                s.store(Parcel(first, first.toString()), Parcel(second, second.toString()))
            }
            "TAGGED" -> s.events.append(ids[0], tagged(s, 0), tagged(s, 1), tagged(s, 2))
            "QUICK_START" -> s.events.startStream(UUID.randomUUID(), *Array<Any>(10) { hundred[it] })
        }
    }

    private fun tagged(s: DocumentSession, i: Int) = s.events.buildEvent(hundred[i]).also { it.withTags(listOf(seat, buyer)) }
}
