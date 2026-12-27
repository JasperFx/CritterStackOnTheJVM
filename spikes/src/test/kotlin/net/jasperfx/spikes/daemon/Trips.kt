package net.jasperfx.spikes.daemon

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.daemon.DaemonMode
import net.jasperfx.events.daemon.DaemonSettings
import net.jasperfx.marten.Casing
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ShardName
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.testing.Db
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

sealed interface TripEvent
data class TripStarted(val day: Int = 0) : TripEvent
data class TripTraveled(val distance: Double = 0.0) : TripEvent
data class TripEnded(val day: Int = 0) : TripEvent
data class TripAborted(val reason: String = "") : TripEvent

/** An event of the same streams that the projection does not handle. */
data class TripNoted(val text: String = "")

class Trip {
    var id: UUID = UUID(0, 0)
    var startedOn: Int = 0
    var endedOn: Int = 0
    var traveled: Double = 0.0
    var legs: Int = 0
    var active: Boolean = false
}

/** The projection of `spikes/dotnet/DaemonBaseline`, event for event. A trip that is aborted has no document. */
open class TripProjection : SingleStreamProjection<Trip, UUID, TripEvent>() {
    override fun evolve(snapshot: Trip?, id: UUID, event: EventEnvelope<out TripEvent>): Trip? {
        val trip = snapshot ?: Trip()
        when (val data = event.data()) {
            is TripStarted -> { trip.active = true; trip.startedOn = data.day }
            is TripTraveled -> { trip.traveled += data.distance; trip.legs++ }
            is TripEnded -> { trip.active = false; trip.endedOn = data.day }
            is TripAborted -> return null
        }
        return trip
    }
}

/** A store, its events and a shard over them, in a schema of the test's own. */
object Trips {
    val SHARD: ShardName = ShardName.compose("Trip")

    fun store(schema: String, dataSource: DataSource, projection: TripProjection = TripProjection()): DocumentStore =
        DocumentStore.forOptions(
            StoreOptions.builder(dataSource)
                .databaseSchemaName(schema)
                .serialization { it.casing(Casing.CAMEL_CASE) }
                .document(Trip::class.java) { it.useNumericRevisions(true) }
                // The store refuses the asynchronous lifecycle. Live gives it the evolver, and writes nothing
                .projections { it.add(projection, ProjectionLifecycle.LIVE) }
                .events { it.addEventType(TripNoted::class.java) }
                .build(),
        )

    /** Short pauses, so that a test does not wait for the production ones. */
    fun settings(mode: DaemonMode = DaemonMode.SOLO): DaemonSettings = DaemonSettings()
        .asyncMode(mode)
        .fastPollingTime(Duration.ofMillis(20))
        .slowPollingTime(Duration.ofMillis(50))
        .staleSequenceThreshold(Duration.ofMillis(500))
        .agentPauseTime(Duration.ofMillis(100))
        .leadershipPollingTime(100)

    fun shard(
        store: DocumentStore,
        mark: HighWaterMark,
        options: AsyncOptions = AsyncOptions(),
        settings: DaemonSettings = settings(),
        leadership: Leadership = Leadership.SOLO,
    ) = ProjectionShard(store, Trip::class.java, SHARD, options, settings, mark, leadership)

    fun node(store: DocumentStore, settings: DaemonSettings = settings(), options: AsyncOptions = AsyncOptions()) =
        DaemonNode(store, settings, listOf(SHARD)) { _, mark, leadership -> shard(store, mark, options, settings, leadership) }

    /** [streams] trips of [legs] legs each, in saves of [perSave] streams. Every seventh ends, every eleventh is aborted. */
    fun append(store: DocumentStore, streams: Int, legs: Int = 3, perSave: Int = 10): List<UUID> {
        val ids = List(streams) { UUID.randomUUID() }
        ids.withIndex().chunked(perSave).forEach { chunk ->
            store.lightweightSession().use { session ->
                for ((n, id) in chunk) {
                    val events = ArrayList<Any>()
                    events += TripStarted(n)
                    repeat(legs) { events += TripTraveled(1.5 * (it + 1)) }
                    if (n % 5 == 0) events += TripNoted("note $n")
                    if (n % 7 == 6) events += TripEnded(n + 1)
                    if (n % 11 == 10) events += TripAborted("weather")
                    session.events.startStream(id, events)
                }
                session.saveChanges()
            }
        }
        return ids
    }

    /** A pool through [port], as an application has one. */
    fun pool(port: Int = Db.directPort, size: Int = 8, extra: Map<String, String> = emptyMap()): HikariDataSource =
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://localhost:" + port + "/" + Db.database
            dataSourceProperties = Db.props(mapOf("options" to "-c idle_in_transaction_session_timeout=60000") + extra)
            maximumPoolSize = size
            minimumIdle = 0
            connectionTimeout = 2_000
            validationTimeout = 1_000
            initializationFailTimeout = -1
        })
}

/** Waits for [condition], and fails with [what] when it does not come. */
fun await(what: String, timeout: Duration = Duration.ofSeconds(20), condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeout.toNanos()
    while (!condition()) {
        if (System.nanoTime() > deadline) throw AssertionError("$what: not within $timeout")
        Thread.sleep(10)
    }
}
