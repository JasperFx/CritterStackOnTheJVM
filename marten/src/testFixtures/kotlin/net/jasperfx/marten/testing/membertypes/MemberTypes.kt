package net.jasperfx.marten.testing.membertypes

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// The JVM twins, in Kotlin, of the .NET fixture of every supported member type (#31:
// interop/dotnet/MartenInterop/MemberTypes.cs). A member here has the name its .NET twin is stored under on a
// camel-case .NET store (the .NET name with a lower-case first letter) and the JVM type that stores the same JSON;
// the values in [MemberTypeData] are the .NET fixture's values. The Java twins are the records in JavaMemberTypes.
// Change the three together.

/**
 * .NET's `TaskPriority { Low, Normal, High }`: the same order, so the same integers, and the same names, so the same
 * strings and dictionary keys. Kotlin's conventions allow constants in this spelling; the Java twin keeps Java's
 * (`HIGH`) and names each constant with `@JsonProperty`.
 */
enum class TaskPriority { Low, Normal, High }

/** .NET's `OrderStatus { New, InProgress, OnHold }`. */
enum class OrderStatus { New, InProgress, OnHold }

data class Money(val amount: BigDecimal, val currency: String)

data class LineItem(val sku: String, val quantity: Int, val price: Money, val status: OrderStatus)

/** .NET's `[JsonPolymorphic(TypeDiscriminatorPropertyName = "$type")]` hierarchy. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "\$type")
@JsonSubTypes(JsonSubTypes.Type(Circle::class, name = "circle"), JsonSubTypes.Type(Rectangle::class, name = "rectangle"))
sealed interface Figure

data class Circle(val radius: Double) : Figure

data class Rectangle(val width: Double, val height: Double) : Figure

/** The event of every supported member type. Its alias is `member_types_recorded`, like the .NET twin's. */
class MemberTypesRecorded(
    val text: String,
    val letter: Char,
    val unicode: String,
    val noText: String?,
    @JsonProperty("explicit_name") val renamed: String,

    val flag: Boolean,
    val off: Boolean,
    val isActive: Boolean,
    val tinyNumber: UByte,
    val signedTiny: Byte,
    val smallNumber: Short,
    val number: Int,
    val bigNumber: Long,
    val lowestNumber: Long,
    val unsigned: ULong,
    val huge: BigInteger,
    val noNumber: Int?,
    val maybeNumber: Int?,

    val ratio: Float,
    val measure: Double,
    val wholeMeasure: Double,
    val price: BigDecimal,
    val floats: List<Float>,
    val doubles: DoubleArray,
    val decimals: List<BigDecimal>,

    val identifier: UUID,
    val emptyIdentifier: UUID,
    val noIdentifier: UUID?,

    val priority: TaskPriority,
    val status: OrderStatus,
    val noPriority: TaskPriority?,
    val maybeStatus: OrderStatus?,
    val statuses: List<OrderStatus>,

    val offsetMoment: OffsetDateTime,
    val utcOffsetMoment: OffsetDateTime,
    val negativeOffsetMoment: OffsetDateTime,
    val noMoment: OffsetDateTime?,
    val utcMoment: Instant,
    val wholeUtcMoment: Instant,
    val localMoment: LocalDateTime,
    val day: LocalDate,
    val timeOfDay: LocalTime,
    val wholeTimeOfDay: LocalTime,
    val elapsed: Duration,
    val shortElapsed: Duration,
    val negativeElapsed: Duration,

    val payload: ByteArray,
    val emptyPayload: ByteArray,
    val link: URI,

    val labels: List<String>,
    val numbers: List<Int>,
    val items: List<LineItem>,
    val tags: Set<String>,
    val grid: List<List<Int>>,
    val empty: List<String>,
    val noList: List<String>?,
    val sparse: List<Int?>,

    val counts: Map<String, Int>,
    val prices: Map<String, Money>,
    val byId: Map<UUID, String>,
    val byPriority: Map<TaskPriority, Int>,
    val byNumber: Map<Int, String>,
    val extra: Map<String, Any?>,

    val total: Money,
    val noMoney: Money?,
    val outline: Figure,
    val figures: List<Figure>,
)

/** The document twin: stored in `mt_doc_membertypesdocument`. */
data class MemberTypesDocument(val id: UUID, val name: String, val revision: Int, val members: MemberTypesRecorded)

object MemberTypeData {
    val identifier: UUID = UUID.fromString("7f0a3b52-9c1d-4e6f-8a2b-0c4d5e6f7a8b")

    const val UNICODE: String = "Zażółć \"gęślą\" \\ jaźń / 日本語 🎉 <tag> & 'q' \t tab \n line"

    /** The .NET fixture's `MemberTypeData.Matrix()`, value for value. */
    fun matrix(): MemberTypesRecorded = MemberTypesRecorded(
        text = "plain text",
        letter = 'x',
        unicode = UNICODE,
        noText = null,
        renamed = "renamed",

        flag = true,
        off = false,
        isActive = true,
        tinyNumber = 200u,
        signedTiny = -7,
        smallNumber = -12345,
        number = Int.MAX_VALUE,
        bigNumber = 9_007_199_254_740_993L,
        lowestNumber = Long.MIN_VALUE,
        unsigned = ULong.MAX_VALUE,
        huge = BigInteger("123456789012345678901234567890"),
        noNumber = null,
        maybeNumber = 42,

        ratio = 0.1f,
        measure = 0.75,
        wholeMeasure = 3.0,
        price = BigDecimal("12.50"),
        floats = listOf(
            0f, 1f, 0.1f, 2.5f, 9999999f, 1e7f, 16777216f, 123456789f, 1e8f, 1e9f, 1e10f, 0.001f, 0.0001f, 1e-5f,
            Float.MAX_VALUE, Float.MIN_VALUE, -3.5f,
        ),
        doubles = doubleArrayOf(
            0.0, -0.0, 1.0, 3.0, 0.1, 1.0 / 3.0, 0.001, 0.00015, 0.0001, 0.00001, 0.000015, 1.5e-7, 1e14, 1e15, 1e16, 1e17,
            123456789012345678.0, 123456789012345680000.0, 1e21, 1e22, 1e23, Double.MAX_VALUE, Double.MIN_VALUE, -2.5,
        ),
        decimals = listOf(
            BigDecimal("12.50"), BigDecimal("100"), BigDecimal("0.000"), BigDecimal("79228162514264337593543950335"),
            BigDecimal("0.0000000000000000000000000001"), BigDecimal("-1.5"),
        ),

        identifier = identifier,
        emptyIdentifier = UUID(0L, 0L),
        noIdentifier = null,

        priority = TaskPriority.High,
        status = OrderStatus.InProgress,
        noPriority = null,
        maybeStatus = OrderStatus.OnHold,
        statuses = listOf(OrderStatus.New, OrderStatus.InProgress),

        offsetMoment = OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 123_000_000, ZoneOffset.ofHours(2)),
        utcOffsetMoment = OffsetDateTime.of(2025, 12, 31, 23, 59, 58, 123_456_700, ZoneOffset.UTC),
        negativeOffsetMoment = OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutes(-5, -30)),
        noMoment = null,
        utcMoment = Instant.parse("2026-03-04T05:06:07.120Z"),
        wholeUtcMoment = Instant.parse("2026-01-01T00:00:00Z"),
        localMoment = LocalDateTime.of(2026, 3, 4, 5, 6, 0),
        day = LocalDate.of(2026, 3, 9),
        timeOfDay = LocalTime.of(13, 14, 15, 16_000_000),
        wholeTimeOfDay = LocalTime.of(8, 30, 0),
        elapsed = Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4).plusMillis(5),
        shortElapsed = Duration.ofSeconds(30),
        negativeElapsed = Duration.ofDays(1).plusMillis(1).negated(),

        payload = byteArrayOf(0, 1, 2, 253.toByte(), 254.toByte(), 255.toByte()),
        emptyPayload = ByteArray(0),
        link = URI("https://example.com/orders/42?expand=lines#top"),

        labels = listOf("jvm", "interop"),
        numbers = listOf(3, 1, 2),
        items = listOf(
            LineItem("SKU-1", 2, Money(BigDecimal("9.99"), "EUR"), OrderStatus.New),
            LineItem("SKU-2", 1, Money(BigDecimal("100"), "USD"), OrderStatus.OnHold),
        ),
        tags = linkedSetOf("a", "b"),
        grid = listOf(listOf(1, 2), listOf(3)),
        empty = emptyList(),
        noList = null,
        sparse = listOf(1, null, 3),

        counts = linkedMapOf("open" to 3, "closed" to 1),
        prices = linkedMapOf("list" to Money(BigDecimal("20.00"), "EUR"), "sale" to Money(BigDecimal("15.5"), "EUR")),
        byId = mapOf(identifier to "matrix"),
        byPriority = linkedMapOf(TaskPriority.High to 1, TaskPriority.Low to 2),
        byNumber = linkedMapOf(7 to "seven", -1 to "minus one"),
        extra = linkedMapOf(
            "s" to "text",
            "n" to 2,
            "big" to 9_007_199_254_740_993L,
            "d" to 1.5,
            "b" to true,
            "nil" to null,
            "list" to listOf(1, "two"),
            "nested" to mapOf("k" to "v"),
        ),

        total = Money(BigDecimal("112.49"), "EUR"),
        noMoney = null,
        outline = Circle(1.5),
        figures = listOf(Rectangle(2.0, 3.5), Circle(1.0)),
    )

    /** The .NET fixture's `MemberTypeData.Document(id)`. */
    fun document(id: UUID): MemberTypesDocument = MemberTypesDocument(id, "member types", 3, matrix())
}
