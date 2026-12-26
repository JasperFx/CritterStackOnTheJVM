package net.jasperfx.critterstack.micrometer

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.StoreObserver
import org.openjdk.jmh.annotations.*
import java.util.UUID
import java.util.concurrent.TimeUnit

/** What the module costs a store (#15): nothing, everything wired with nobody listening, and a listening registry. */
enum class Wiring {
    /** The store alone. */
    NONE,

    /** All three types on the store, over an observation registry with no handler, a composite meter registry with no child and the no-op tracer. */
    NOBODY_LISTENS,

    /** The same with Micrometer's meter handler and a simple registry. */
    METERS,
    ;

    fun meters(): MeterRegistry = if (this == METERS) SimpleMeterRegistry() else CompositeMeterRegistry()

    fun observations(meters: MeterRegistry): ObservationRegistry = ObservationRegistry.create().also {
        if (this == METERS) it.observationConfig().observationHandler(DefaultMeterObservationHandler.builder(meters).build())
    }
}

/** The callbacks of one save that commits, with no store and no database: the observer's own cost. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
open class ObserverCallbacksBenchmark {
    @Param lateinit var wiring: Wiring
    private lateinit var observer: StoreObserver

    @Setup
    fun setup() {
        val meters = wiring.meters()
        observer = if (wiring == Wiring.NONE) StoreObserver.NONE else MicrometerStoreObserver(wiring.observations(meters), meters)
    }

    @Benchmark
    fun callbacks() {
        val o = observer
        o.commandStarted(CommandKind.UnitOfWork)
        o.phaseStarted(Phase.Acquire, 1)
        o.phaseStarted(Phase.Begin, 1)
        o.phaseStarted(Phase.Execute, 1)
        o.executing("select 1")
        o.flushed(CommandKind.UnitOfWork, 1, 2)
        o.phaseStarted(Phase.Commit, 1)
        o.phaseStarted(Phase.AfterCommit, 1)
        o.committed(CommandKind.UnitOfWork, 1, 1)
    }
}

/**
 * One session and its save, a start of a stream with two events, against PostgreSQL (`docker compose up -d`), in the
 * schema `micrometer_benchmark`. The time is a commit's, so read the allocation (`gc.alloc.rate.norm`).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 2)
@Measurement(iterations = 6, time = 2)
@Fork(1)
open class SaveBenchmark {
    data class Opened(val name: String)
    data class Added(val amount: Int)

    @Param lateinit var wiring: Wiring
    private lateinit var pool: HikariDataSource
    private lateinit var store: DocumentStore
    private val opened = Opened("a")
    private val added = Added(1)

    @Setup
    fun setup() {
        pool = HikariDataSource(HikariConfig().apply { dataSource = TestDataSource(); maximumPoolSize = 2 })
        val meters = wiring.meters()
        store = DocumentStore.forOptions(StoreOptions.builder(pool).databaseSchemaName("micrometer_benchmark").also {
            if (wiring != Wiring.NONE) {
                it.observer(MicrometerStoreObserver(wiring.observations(meters), meters))
                    .listener(EventAppendMetrics(meters))
                    .correlationSource(TraceContextCorrelationSource(Tracer.NOOP))
            }
        }.build())
        store.advanced.clean.completelyRemoveAll()
    }

    @TearDown
    fun tearDown() {
        store.advanced.clean.completelyRemoveAll()
        store.close()
        pool.close()
    }

    @Benchmark
    fun save() {
        store.lightweightSession().use {
            it.events.startStream(UUID.randomUUID(), opened, added)
            it.saveChanges()
        }
    }
}
