package net.jasperfx.interop

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.CausationIdMetadata
import net.jasperfx.marten.CorrelationIdMetadata
import net.jasperfx.marten.CreatedAtMetadata
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.HiloSequence
import net.jasperfx.marten.LastModifiedByMetadata
import net.jasperfx.marten.LastModifiedMetadata
import net.jasperfx.marten.SoftDeletedAtMetadata
import net.jasperfx.marten.SoftDeletedMetadata
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.TenantIdMetadata
import net.jasperfx.marten.Version
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.membertypes.TaskPriority
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.testing.Db
import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// The JVM twins of the console's fixtures (interop/dotnet/MartenInterop/Fixtures.cs): same simple names, so the alias
// the JVM computes for each can be compared with the one .NET Marten stored.
//
// These fixtures run against .NET stores on Marten's DEFAULT casing, which stores a member under its .NET name
// (`TaskId`). The JVM store's default is the JVM name (`taskId`) and it has no setting for .NET's, so every member
// here says its stored name with @JsonProperty: what a JVM application sharing a database with a default .NET store
// has to write. The fixture of every supported member type is separate, and runs against .NET stores on camel and
// snake case with no annotation on its members: marten's test fixtures, `net.jasperfx.marten.testing.membertypes`.
data class TaskDetails(@JsonProperty("Notes") val notes: String, @JsonProperty("Counts") val counts: Map<String, Int>)

data class TaskStarted(
    @JsonProperty("TaskId") val taskId: UUID,
    @JsonProperty("Title") val title: String,
    @JsonProperty("Priority") val priority: TaskPriority,
    @JsonProperty("Escalation") val escalation: TaskPriority?,
    @JsonProperty("StartedAt") val startedAt: OffsetDateTime,
    @JsonProperty("Estimate") val estimate: BigDecimal,
    @JsonProperty("Weight") val weight: Double,
    @JsonProperty("Budget") val budget: Long,
    @JsonProperty("AssigneeNumber") val assigneeNumber: Int?,
    @JsonProperty("Labels") val labels: List<String>,
    @JsonProperty("Details") val details: TaskDetails,
)

data class TaskNoted(@JsonProperty("Note") val note: String, @JsonProperty("Number") val number: Int)

data class TaskCompleted(
    @JsonProperty("TaskId") val taskId: UUID,
    @JsonProperty("CompletedOn") val completedOn: LocalDate,
    @JsonProperty("Elapsed") val elapsed: Duration,
    @JsonProperty("OnTime") val onTime: Boolean,
)

class HTTPRequestLogged
class Shipment { class Dispatched }

data class Address(@JsonProperty("Street") val street: String, @JsonProperty("City") val city: String)

data class InteropUser(
    @JsonProperty("Id") val id: UUID,
    @JsonProperty("UserName") val userName: String,
    @JsonProperty("Age") val age: Int,
    @JsonProperty("Priority") val priority: TaskPriority,
    @JsonProperty("Joined") val joined: OffsetDateTime,
    @JsonProperty("Tags") val tags: List<String>,
    @JsonProperty("Address") val address: Address?,
)

// The document shapes of the first step of document storage (#34): the console's InteropLedger, InteropNote and
// InteropTenantLedger, mapped in JvmStoreSchema.optionsFor as Shapes.Baseline maps them.

data class InteropLedger(@JsonProperty("Id") val id: UUID, @JsonProperty("Owner") val owner: String, @JsonProperty("Balance") val balance: Int)

data class InteropNote(@JsonProperty("Id") val id: String, @JsonProperty("Text") val text: String)

data class InteropTenantLedger(@JsonProperty("Id") val id: UUID, @JsonProperty("Owner") val owner: String, @JsonProperty("Balance") val balance: Int)

// The id kinds of the public session calls (#36): the console's InteropCoupon, keyed by a strong-typed id around a
// Guid, and InteropDailyTotal, keyed by a day. Mapped with the defaults on both sides.

/** .NET's `readonly record struct InteropCouponCode(Guid Value)`: System.Text.Json writes it as `{"Value": …}`. */
data class InteropCouponCode(@JsonProperty("Value") val value: UUID)

data class InteropCoupon(
    @JsonProperty("Id") val id: InteropCouponCode,
    @JsonProperty("Description") val description: String,
    @JsonProperty("PercentOff") val percentOff: Int,
)

data class InteropDailyTotal(@JsonProperty("Id") val id: LocalDate, @JsonProperty("Orders") val orders: Int)

// The documents of #37: the console's twins, mapped in JvmStoreSchema.optionsFor as Shapes.Baseline maps them. Where
// .NET reads a marker interface (IVersioned, IRevisioned, ISoftDeleted, ITracked), the JVM twin carries the member
// annotation, since the JVM has no marker interfaces.

private val NO_ID = UUID(0L, 0L)

/** `DateTimeOffset.MinValue`: what a .NET `DateTimeOffset` member holds before anything set it. A .NET member that is not nullable cannot read a null. */
val DOTNET_MIN_TIME: OffsetDateTime = OffsetDateTime.of(1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)

/** Optimistic concurrency on a Guid version held in a member: .NET's `IVersioned`. */
class InteropContract(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Terms") var terms: String = "",
    @Version @JsonProperty("Version") var version: UUID = NO_ID,
)

/** Numeric revisions in an `int` member, on an immutable type: .NET's `IRevisioned`, and an `integer` column. */
data class InteropMeter(
    @JsonProperty("Id") val id: UUID,
    @JsonProperty("Reading") val reading: Int,
    @Version @JsonProperty("Version") val version: Int = 0,
)

/** Soft-deleted, carrying its deletion: .NET's `ISoftDeleted`. */
class InteropArchive(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Title") var title: String = "",
    @SoftDeletedMetadata @JsonProperty("Deleted") var deleted: Boolean = false,
    @SoftDeletedAtMetadata @JsonProperty("DeletedAt") var deletedAt: OffsetDateTime? = null,
)

/** The session's tracking metadata (.NET's `ITracked`) and both timestamps in members. */
class InteropAudit(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Text") var text: String = "",
    @CorrelationIdMetadata @JsonProperty("CorrelationId") var correlationId: String? = null,
    @CausationIdMetadata @JsonProperty("CausationId") var causationId: String? = null,
    @LastModifiedByMetadata @JsonProperty("LastModifiedBy") var lastModifiedBy: String? = null,
    @LastModifiedMetadata @JsonProperty("LastModified") var lastModified: OffsetDateTime = DOTNET_MIN_TIME,
    @CreatedAtMetadata @JsonProperty("CreatedAt") var createdAt: OffsetDateTime = DOTNET_MIN_TIME,
)

/** The root of a hierarchy of three sub-classes in one table, one of them nested. */
open class InteropVehicle {
    @JsonProperty("Id") var id: UUID = NO_ID
    @JsonProperty("Make") var make: String = ""
}

class InteropTruck : InteropVehicle() {
    @JsonProperty("Axles") var axles: Int = 0
}

class InteropBus : InteropVehicle() {
    @JsonProperty("Seats") var seats: Int = 0
}

/** Holds a nested sub-class, whose default alias comes from both names. */
class InteropDepot {
    class Trailer : InteropVehicle() {
        @JsonProperty("Length") var length: Int = 0
    }
}

/** Soft-deleted under conjoined tenancy, with the tenant id and the deletion in members. */
class InteropTenantArchive(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Title") var title: String = "",
    @TenantIdMetadata @JsonProperty("TenantId") var tenantId: String? = null,
    @SoftDeletedMetadata @JsonProperty("Deleted") var deleted: Boolean = false,
)

/** No informational column: the table is the id and the data. */
class InteropBare(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Text") var text: String = "")

/** Every document feature that adds a column, on one table: for the schema parity checks. */
open class InteropEverything {
    @JsonProperty("Id") var id: UUID = NO_ID
    @JsonProperty("Text") var text: String = ""
}

class InteropEverythingChild : InteropEverything() {
    @JsonProperty("Number") var number: Int = 0
}

/** The console's `FixtureData`, value for value. */
object FixtureData {
    fun started(): TaskStarted = TaskStarted(
        UUID.fromString(StoredForm.TASK_ID), "Port the event store", TaskPriority.High, null,
        OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 123_000_000, ZoneOffset.ofHours(2)), BigDecimal("12.50"), 0.75, 9_007_199_254_740_993L,
        null, listOf("jvm", "interop"), TaskDetails("first \"quoted\" note", linkedMapOf("open" to 3, "closed" to 1)),
    )

    fun noted(number: Int): TaskNoted = TaskNoted("note $number", number)

    fun completed(): TaskCompleted = TaskCompleted(
        UUID.fromString(StoredForm.TASK_ID), LocalDate.of(2026, 3, 9), Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4).plusMillis(5), true,
    )

    fun user(id: UUID): InteropUser = InteropUser(
        id, "ada", 36, TaskPriority.Normal, OffsetDateTime.of(2025, 12, 31, 23, 59, 58, 0, ZoneOffset.UTC), listOf("admin", "ops"), Address("1 Main St", "Austin"),
    )
}

/**
 * The fixtures as the JVM store writes them: the store's serializer (#31), with its default settings, over the JVM
 * twins, whose members carry their .NET names. What the JVM sends to the database in these tests comes from here; [StoredForm] is what Marten wrote,
 * measured, and `DotnetWritesJvmReadsTests` holds the two against each other.
 */
object WrittenForm {
    val serializer: StoreSerializer = DocumentStore.forOptions(StoreOptions.builder(NoDatabase).build()).serializer

    val TASK_STARTED: String get() = serializer.toJson(FixtureData.started())

    fun taskNoted(number: Int): String = serializer.toJson(FixtureData.noted(number))

    val TASK_COMPLETED: String get() = serializer.toJson(FixtureData.completed())

    fun user(id: UUID): String = serializer.toJson(FixtureData.user(id))
}

/**
 * The stored JSON of the console's fixtures, as Marten 10 wrote it (measured, and pinned here).
 *
 * The store's serializer (#31) writes these for the same values ([WrittenForm]) and reads them back into the JVM
 * twins, whose members are named with `@JsonProperty`: `DotnetWritesJvmReadsTests` checks both.
 */
object StoredForm {
    const val TASK_ID = "0b1c2d3e-4f50-4617-8293-a4b5c6d7e8f9"

    /** `FixtureData.Started()`: member names as declared, enums as integers, a null written out, a decimal with its scale. */
    const val TASK_STARTED = """{"TaskId":"$TASK_ID","Title":"Port the event store","Priority":2,"Escalation":null,
        "StartedAt":"2026-03-04T05:06:07.123+02:00","Estimate":12.50,"Weight":0.75,"Budget":9007199254740993,
        "AssigneeNumber":null,"Labels":["jvm","interop"],
        "Details":{"Notes":"first \"quoted\" note","Counts":{"open":3,"closed":1}}}"""

    fun taskNoted(number: Int) = """{"Note":"note $number","Number":$number}"""

    /** `FixtureData.Completed()`: DateOnly as `yyyy-MM-dd`, TimeSpan as `d.hh:mm:ss.fffffff`. */
    const val TASK_COMPLETED = """{"TaskId":"$TASK_ID","CompletedOn":"2026-03-09","Elapsed":"1.02:03:04.0050000","OnTime":true}"""

    /** `FixtureData.User(id)`. */
    fun user(id: UUID) = """{"Id":"$id","UserName":"ada","Age":36,"Priority":1,"Joined":"2025-12-31T23:59:58+00:00",
        "Tags":["admin","ops"],"Address":{"Street":"1 Main St","City":"Austin"}}"""
}

/** One `mt_events` row, as the JVM reads it. */
class StoredEvent(
    val sequence: Long, val id: UUID, val version: Long, val type: String, val dotnetType: String?, val tenantId: String?,
    val timestamp: OffsetDateTime, val isArchived: Boolean, val data: String,
    val correlationId: String?, val causationId: String?, val headers: String?, val userName: String?,
)

/** A stream's events in version order, through weasel's batched query. The schema is the connection's `currentSchema`. */
class StoredEvents(private val stream: UUID) : QueryHandler<List<StoredEvent>> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select seq_id, id, version, type, mt_dotnet_type, tenant_id, timestamp, is_archived, data::text, ")
            .append("correlation_id, causation_id, headers::text, user_name from mt_events where stream_id = ").appendParameter(stream)
            .append(" order by version")
    }

    override fun handle(rs: ResultSet, index: Int): List<StoredEvent> = buildList {
        while (rs.next()) {
            add(StoredEvent(rs.getLong(1), rs.getObject(2, UUID::class.java), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getObject(7, OffsetDateTime::class.java), rs.getBoolean(8), rs.getString(9),
                rs.getString(10), rs.getString(11), rs.getString(12), rs.getString(13)))
        }
    }
}

/** One `mt_streams` row. */
class StoredStream(val type: String?, val version: Long, val tenantId: String?, val isArchived: Boolean)

class StoredStreamRow(private val stream: UUID) : QueryHandler<StoredStream> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select type, version, tenant_id, is_archived from mt_streams where id = ").appendParameter(stream)
    }

    override fun handle(rs: ResultSet, index: Int): StoredStream? =
        if (rs.next()) StoredStream(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getBoolean(4)) else null
}

/** The metadata columns of one `mt_doc_interopuser` row: `mt_version` and `mt_dotnet_type`. */
class StoredUserMetadata(private val id: UUID) : QueryHandler<Pair<UUID?, String?>> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select mt_version, mt_dotnet_type from mt_doc_interopuser where id = ").appendParameter(id)
    }

    override fun handle(rs: ResultSet, index: Int): Pair<UUID?, String?>? =
        if (rs.next()) Pair(rs.getObject(1, UUID::class.java), rs.getString(2)) else null
}

/** The `data` column of one `mt_doc_interopuser` row, as text. */
class StoredUserData(private val id: UUID) : QueryHandler<String> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select data::text from mt_doc_interopuser where id = ").appendParameter(id)
    }

    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

/** A pool whose connections resolve unqualified names in [schema]: the harness's readers of a row name tables without one. */
fun dataSourceIn(schema: String, maxPool: Int = 4): HikariDataSource = Db.dataSource(maxPool = maxPool, extra = mapOf("currentSchema" to schema))

/** The server's major version (18, 15), for the heading of a findings file. */
fun postgresMajor(): Long = Db.scalarLong("select current_setting('server_version_num')::bigint") / 10000

// The numeric ids of #38: the console's twins. The shape "numeric-ids" registers the first three on both sides, and
// "numeric-ids-outside-the-schema" the last two. Each side stores new documents with the id left for its store to
// assign, so the ids are settable.

/** An int id on the default HiLo settings. The sequence's row is named for the class, as .NET's is for its type. */
class InteropCounter(@JsonProperty("Id") var id: Int = 0, @JsonProperty("Name") var name: String = "")

/** A long id in blocks of five under a name of its own: .NET's `[HiloSequence(MaxLo = 5, SequenceName = "interop_tallies")]`. */
@HiloSequence(maxLo = 5, sequenceName = "interop_tallies")
class InteropTally(@JsonProperty("Id") var id: Long = 0L, @JsonProperty("Name") var name: String = "")

/** .NET's `readonly record struct InteropBillNumber(int Value)`. */
data class InteropBillNumber(@JsonProperty("Value") val value: Int)

/** A strong-typed int id. On the store's HiLo settings, because Marten refuses a type's own for a strong-typed id. */
class InteropBill(@JsonProperty("Id") var id: InteropBillNumber = InteropBillNumber(0), @JsonProperty("Customer") var customer: String = "")

/** An int id neither store can write: .NET's has no setter. */
data class InteropStub(@JsonProperty("Id") val id: Int, @JsonProperty("Text") val text: String)

/** .NET's `readonly record struct InteropParcelNumber(long Value)`. */
data class InteropParcelNumber(@JsonProperty("Value") val value: Long)

/** A strong-typed long id, registered with no plain numeric id beside it. */
class InteropParcel(@JsonProperty("Id") var id: InteropParcelNumber = InteropParcelNumber(0L), @JsonProperty("Destination") var destination: String = "")

// The document of #39: the console's InteropPatched and its part, registered on both sides in the baseline.

class InteropPatchedPart(
    @JsonProperty("Code") var code: String = "",
    @JsonProperty("Size") var size: Int = 0,
    @JsonProperty("Note") var note: String? = null,
)

/** Every kind of member a patch reaches: numbers of each kind, a nested object, an array, lists and maps. */
class InteropPatched(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Name") var name: String = "",
    @JsonProperty("Alias") var alias: String? = null,
    @JsonProperty("Count") var count: Int = 0,
    @JsonProperty("Total") var total: Long = 0L,
    @JsonProperty("Ratio") var ratio: Double = 0.0,
    @JsonProperty("Factor") var factor: Float = 0f,
    @JsonProperty("Price") var price: BigDecimal = BigDecimal.ZERO,
    @JsonProperty("Part") var part: InteropPatchedPart? = null,
    @JsonProperty("Numbers") var numbers: IntArray = IntArray(0),
    @JsonProperty("Tags") var tags: MutableList<String> = ArrayList(),
    @JsonProperty("Parts") var parts: MutableList<InteropPatchedPart> = ArrayList(),
    @JsonProperty("Scores") var scores: MutableMap<String, Int> = LinkedHashMap(),
    @JsonProperty("PartsByKey") var partsByKey: MutableMap<String, InteropPatchedPart> = LinkedHashMap(),
)
