package net.jasperfx.interop

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventNamingStyle
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation

// Event metadata, event type names and the indexes on the event tables (#43): the JVM twins of
// interop/dotnet/MartenInterop/EventOptionFixtures.cs, under the same simple names, nested ones under the same
// outer class.

/** Two events nested in a class: the smarter naming style names them after it. */
class CargoEvents {
    data class Loaded(val crates: Int = 0)

    data class Unloaded(val crates: Int = 0)
}

/** Mapped to a name of its own in the mapped shape. */
data class CargoWeighed(val kilograms: Int = 0)

/** Mapped to its classic name with a suffix. */
data class CargoSealed(val seal: String = "")

/** Mapped to a name given with a suffix. */
data class CargoInspected(val passed: Boolean = false)

/** Mapped to its classic name with a schema version. */
data class CargoCleared(val port: String = "")

/** Mapped to a name given with a schema version. */
data class CargoReleased(val to: String = "")

/** The store settings of `EventOptionShapes` in EventOptionFixtures.cs, shape by shape. */
object EventOptionShapes {
    /** An index no store defines, made by the harness on `mt_events`. */
    const val OUTSIDE_INDEX = "idx_mt_events_outside_headers"

    const val INDEXES = "event-slice-live-indexes"
    const val IGNORED_INDEX = "event-ignored-index"
    const val NAMES_MAPPED = "event-names-mapped"
    const val NAMES_SMARTER = "event-names-smarter"
    const val NAMES_FULL = "event-names-full"

    /** The metadata shape of one stream identity and one combination: bit 1 correlation id, 2 causation id, 4 headers, 8 user name. */
    fun metadata(keyed: Boolean, bits: Int): String = "event-metadata-" + (if (keyed) "string" else "guid") + "-" + bits

    private val metadataShapes: Map<String, Pair<Boolean, Int>> =
        listOf(false, true).flatMap { keyed -> (0..15).map { bits -> metadata(keyed, bits) to (keyed to bits) } }.toMap()

    // #43, the Quick append mode and the exclusive lock on concurrent appends: four kinds, for both stream identities
    const val QUICK = "quick"
    const val QUICK_METADATA = "quick-metadata"
    const val EXCLUSIVE_LOCK = "exclusive-lock"
    const val QUICK_EXCLUSIVE_LOCK = "quick-exclusive-lock"

    /** The four kinds of append shape: `Quick`, `Quick` with all four metadata settings, and each mode with the exclusive lock. */
    val appendKinds: List<String> = listOf(QUICK, QUICK_METADATA, EXCLUSIVE_LOCK, QUICK_EXCLUSIVE_LOCK)

    /** The append shape of one kind and one stream identity. */
    fun append(kind: String, keyed: Boolean): String = "event-" + kind + "-" + (if (keyed) "string" else "guid")

    private val appendShapes: Map<String, Pair<String, Boolean>> =
        appendKinds.flatMap { kind -> listOf(false, true).map { keyed -> append(kind, keyed) to (kind to keyed) } }.toMap()

    /** #44, the reads under conjoined tenancy: the events conjoined by tenant, for one stream identity. */
    fun conjoined(keyed: Boolean): String = "event-conjoined-" + (if (keyed) "string" else "guid")

    private val conjoinedShapes: Map<String, Boolean> = listOf(false, true).associateBy { conjoined(it) }

    /** #49, several tenants: conjoined events with an inline snapshot, for one stream identity and one append mode. */
    fun tenants(keyed: Boolean, quick: Boolean): String = "event-tenants-" + (if (quick) "quick-" else "") + (if (keyed) "string" else "guid")

    private val tenantShapes: Map<String, Pair<Boolean, Boolean>> =
        listOf(false, true).flatMap { keyed -> listOf(false, true).map { quick -> tenants(keyed, quick) to (keyed to quick) } }.toMap()

    /** The four shapes of [tenants]. Parity shapes. */
    val TENANTS: Set<String> = tenantShapes.keys

    val names: Set<String> = metadataShapes.keys + appendShapes.keys + conjoinedShapes.keys + tenantShapes.keys + setOf(INDEXES, IGNORED_INDEX, NAMES_MAPPED, NAMES_SMARTER, NAMES_FULL)

    private val cargo: List<Class<*>> = listOf(
        CargoEvents.Loaded::class.java, CargoEvents.Unloaded::class.java, CargoWeighed::class.java, CargoSealed::class.java,
        CargoInspected::class.java, CargoCleared::class.java, CargoReleased::class.java,
    )

    /** The .NET full names of the types the full naming style shares: what the JVM maps each to. */
    private val dotnetFullNames: Map<Class<*>, String> = mapOf(
        TripStarted::class.java to "MartenInterop.TripStarted",
        TripLeg::class.java to "MartenInterop.TripLeg",
        TripEnded::class.java to "MartenInterop.TripEnded",
        CargoEvents.Loaded::class.java to "MartenInterop.CargoEvents.Loaded",
        CargoEvents.Unloaded::class.java to "MartenInterop.CargoEvents.Unloaded",
        CargoWeighed::class.java to "MartenInterop.CargoWeighed",
        CargoSealed::class.java to "MartenInterop.CargoSealed",
        CargoInspected::class.java to "MartenInterop.CargoInspected",
        CargoCleared::class.java to "MartenInterop.CargoCleared",
        CargoReleased::class.java to "MartenInterop.CargoReleased",
    )

    /** The settings of [shape], which is one of [names]. */
    fun configure(shape: String, options: StoreOptions.Builder) {
        val metadata = metadataShapes[shape]
        if (metadata != null) {
            val (keyed, bits) = metadata
            EventSliceShapes.configureLive(options, keyed)
            options.events { events ->
                events.correlationIdEnabled(bits and 1 != 0)
                    .causationIdEnabled(bits and 2 != 0)
                    .headersEnabled(bits and 4 != 0)
                    .userNameEnabled(bits and 8 != 0)
            }
            return
        }
        val append = appendShapes[shape]
        if (append != null) {
            val (kind, keyed) = append
            EventSliceShapes.configureLive(options, keyed)
            options.events { events ->
                if (kind == QUICK_METADATA) events.enableAllMetadata()
                if (kind.startsWith(QUICK)) events.appendMode(EventAppendMode.QUICK)
                if (kind.endsWith(EXCLUSIVE_LOCK)) events.useExclusiveLockOnConcurrentAppends(true)
            }
            return
        }
        val conjoined = conjoinedShapes[shape]
        if (conjoined != null) {
            EventSliceShapes.configureLive(options, conjoined)
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            return
        }
        val tenants = tenantShapes[shape]
        if (tenants != null) {
            val (keyed, quick) = tenants
            EventSliceShapes.configureLive(options, keyed)
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED).appendMode(if (quick) EventAppendMode.QUICK else EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS) }
            val trip: Class<out Any> = if (keyed) InteropKeyedTrip::class.java else InteropTrip::class.java
            options.projections { it.snapshot(trip, SnapshotLifecycle.INLINE) }
            options.document(trip) { it.multiTenanted() }
            return
        }
        when (shape) {
            INDEXES -> {
                EventSliceShapes.configureLive(options, keyed = false)
                options.events { it.enableUniqueIndexOnEventId(true).enableEventTypeIndex(true) }
            }
            IGNORED_INDEX -> {
                EventSliceShapes.configureLive(options, keyed = false)
                options.events { it.ignoreIndex(OUTSIDE_INDEX) }
            }
            NAMES_MAPPED -> {
                EventSliceShapes.configureLive(options, keyed = false)
                options.events { events ->
                    events.addEventTypes(cargo)
                        .mapEventType(CargoWeighed::class.java, "cargo_on_scale")
                        .mapEventTypeWithNameSuffix(CargoSealed::class.java, "legacy")
                        .mapEventTypeWithNameSuffix(CargoInspected::class.java, "inspection", "eu")
                        .mapEventTypeWithSchemaVersion(CargoCleared::class.java, 2)
                        .mapEventTypeWithSchemaVersion(CargoReleased::class.java, "release", 3)
                }
            }
            NAMES_SMARTER -> {
                // as the .NET shape: one type is registered before the style is set, and keeps its classic name
                options.events { it.addEventType(CargoEvents.Unloaded::class.java).namingStyle(EventNamingStyle.SMARTER_TYPE_NAME) }
                EventSliceShapes.configureLive(options, keyed = false)
                options.events { it.addEventTypes(cargo) }
            }
            // The JVM's full name of a class is not .NET's, so under this style a shared type is mapped to .NET's
            NAMES_FULL -> {
                options.events { events ->
                    events.namingStyle(EventNamingStyle.FULL_TYPE_NAME)
                    for ((type, name) in dotnetFullNames) events.mapEventType(type, name)
                }
            }
            else -> throw IllegalArgumentException("Not a shape of the event options: " + shape)
        }
    }
}

/**
 * The rows [sql] gives in [schema], each column as text. The text is written in the test that calls this and every
 * value is bound. For the tests of this file's shapes, which run over many schemas: one connection, opened and closed
 * here.
 */
fun rowsIn(schema: String, sql: String, vararg values: Any): List<List<String?>> = dataSourceIn(schema, maxPool = 1).use { ds ->
    ds.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
            s.executeQuery().use { rs ->
                val out = ArrayList<List<String?>>()
                while (rs.next()) out += (1..rs.metaData.columnCount).map { rs.getString(it) }
                out
            }
        }
    }
}

/** Runs [sql], which is written in the test that calls this, in [schema]: for an index the harness makes outside every store. */
fun runIn(schema: String, sql: String) {
    dataSourceIn(schema, maxPool = 1).use { ds -> ds.connection.use { c -> c.createStatement().use { it.execute(sql) } } }
}

/**
 * A statement the server runs, whose answer the store then refuses: Marten's test operation of the same name. A save
 * it fails has read the answers of the statements before it, so its events carry the sequences they drew.
 */
class FailingOperation : StorageOperation {
    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select 1")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        failures.add(ArithmeticException("Boom!"))
    }
}
