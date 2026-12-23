package net.jasperfx.marten

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import net.jasperfx.marten.json.StoreMapper
import net.jasperfx.marten.testing.JsonShape
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.membertypes.Circle
import net.jasperfx.marten.testing.membertypes.Figure
import net.jasperfx.marten.testing.membertypes.JavaMemberTypes
import net.jasperfx.marten.testing.membertypes.Rectangle
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdSerializer
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

/**
 * The store's serializer (#31, docs/marten/JSON.md): one Jackson configuration with two settings. No database.
 *
 * Adapted from Marten where a fact has a JVM counterpart, with the fact's name kept:
 * `CoreTests.marten_serializers_are_weasel_core_serializers`, `CoreTests.newtonsoft_date_parse_handling` and
 * `CoreTests.Bug_5376_renamed_enum_member` (its serializer half; the query half belongs to the query model). The rest
 * are the JVM serializer's own. The whole member-type matrix against Marten's output is `MemberTypeMatrixTests`.
 */
class StoreSerializerTests {
    private fun serializer(configure: (SerializationOptions.Builder) -> Unit = {}): StoreSerializer =
        DocumentStore.forOptions(StoreOptions.builder(NoDatabase).serialization { configure(it) }.build()).serializer

    private val default = serializer()
    private val strings = serializer { it.enumStorage(EnumStorage.AS_STRING) }
    private val camel = serializer { it.casing(Casing.CAMEL_CASE) }
    private val snake = serializer { it.casing(Casing.SNAKE_CASE) }

    class Target(val id: UUID, val name: String, val number: Int)

    enum class Colour { RED, DARK_BLUE, GREEN }

    data class Order(val orderId: UUID, val customerName: String?, val lineCount: Int, val colour: Colour, val isRush: Boolean)

    // ---------------------------------------------------------------- Marten's marten_serializers_are_weasel_core_serializers

    @Test
    fun round_trips_through_the_weasel_core_contract() {
        val target = Target(UUID.randomUUID(), "shared", 3)

        val json = default.toJson(target)

        val typed = default.fromJson(json, Target::class.java)
        assertEquals(target.id, typed.id)
        assertEquals("shared", typed.name)
        assertEquals(3, typed.number)

        val untyped = default.fromJson(json, Target::class.java as java.lang.reflect.Type) as Target
        assertEquals(target.id, untyped.id)

        assertEquals("shared", default.fromJson(json.toByteArray(Charsets.UTF_8), Target::class.java).name)
        assertEquals("shared", default.fromJson(default.toJsonBytes(target), Target::class.java).name)
        assertEquals("shared", default.fromJson<Target>(json).name)
    }

    @Test
    fun enum_storage_and_casing_read_the_same_through_either_contract() {
        assertEquals(EnumStorage.AS_INTEGER, default.enumStorage)
        assertEquals(Casing.DEFAULT, default.casing)
        val other = serializer { it.enumStorage(EnumStorage.AS_STRING).casing(Casing.SNAKE_CASE) }
        assertEquals(EnumStorage.AS_STRING, other.enumStorage)
        assertEquals(Casing.SNAKE_CASE, other.casing)
        assertEquals("StoreSerializer(enumStorage=AS_STRING, casing=SNAKE_CASE)", other.toString())
    }

    @Test
    fun string_reads_use_marten_deserialization_options() {
        // an untyped value is read the same way from a string and from bytes
        val json = """{"Id":"${UUID.randomUUID()}","Name":"x","Number":1}"""
        val type = object : TypeReference<Map<String, Any?>>() {}.type
        assertEquals(default.fromJson(json, type), default.fromJson(json.toByteArray(), type))
    }

    // ---------------------------------------------------------------- Marten's newtonsoft_date_parse_handling

    class Holder(val offset: OffsetDateTime, val utc: Instant, val unspecified: LocalDateTime)

    @Test
    fun a_DateTimeOffset_keeps_its_own_offset_not_the_hosts() {
        val original = OffsetDateTime.of(2026, 3, 15, 8, 30, 0, 0, ZoneOffset.ofHours(5))

        val json = default.toJson(Holder(original, Instant.EPOCH, LocalDateTime.MIN))
        val roundTripped = default.fromJson(json, Holder::class.java).offset

        assertEquals(ZoneOffset.ofHours(5), roundTripped.offset)
        assertEquals(original, roundTripped)
    }

    @Test
    fun declared_DateTime_members_keep_their_kind_and_ticks() {
        val original = Holder(
            OffsetDateTime.of(2026, 3, 15, 8, 30, 0, 0, ZoneOffset.ofHours(5)),
            Instant.parse("2026-03-15T08:30:00.1234567Z"),
            LocalDateTime.of(2026, 3, 15, 8, 30, 0, 765_432_100),
        )

        val json = default.toJson(original)
        assertEquals("""{"Offset":"2026-03-15T08:30:00+05:00","Utc":"2026-03-15T08:30:00.1234567Z","Unspecified":"2026-03-15T08:30:00.7654321"}""", json)
        val roundTripped = default.fromJson(json, Holder::class.java)

        assertEquals(original.utc, roundTripped.utc)
        assertEquals(original.unspecified, roundTripped.unspecified)
    }

    // ---------------------------------------------------------------- Marten's Bug_5376_renamed_enum_member

    enum class Zorgvorm {
        HUISARTS,

        @JsonProperty("apotheek-houdend")
        APOTHEEK,
    }

    class Aanlevering(val id: UUID, val zorgvorm: Zorgvorm)

    @Test
    fun can_be_found_by_the_member_it_was_stored_as() {
        val json = strings.toJson(Aanlevering(UUID.randomUUID(), Zorgvorm.APOTHEEK))

        assertTrue(json.contains("apotheek-houdend"), json)
        assertEquals(Zorgvorm.APOTHEEK, strings.fromJson(json, Aanlevering::class.java).zorgvorm)
        // what a query against the stored JSON compares with
        assertEquals("apotheek-houdend", strings.storedEnumValue(Zorgvorm.APOTHEEK))
        assertEquals("Huisarts", strings.storedEnumValue(Zorgvorm.HUISARTS))
    }

    @Test
    fun the_declared_name_no_longer_matches_a_renamed_member() {
        val thrown = assertThrows(JacksonException::class.java) {
            strings.fromJson("""{"Id":"${UUID.randomUUID()}","Zorgvorm":"Apotheek"}""", Aanlevering::class.java)
        }
        assertTrue(thrown.message!!.contains("Apotheek"), thrown.message)
    }

    // ---------------------------------------------------------------- casing

    private val order = Order(UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"), "Ada", 2, Colour.DARK_BLUE, true)

    @Test
    fun the_default_casing_stores_the_names_a_default_Marten_store_stores() {
        assertEquals(
            """{"OrderId":"0f8fad5b-d9cb-469f-a165-70867728950e","CustomerName":"Ada","LineCount":2,"Colour":1,"IsRush":true}""",
            default.toJson(order),
        )
        assertEquals(order, default.fromJson(default.toJson(order), Order::class.java))
    }

    @Test
    fun camel_case_stores_the_jvm_names() {
        assertEquals(
            """{"orderId":"0f8fad5b-d9cb-469f-a165-70867728950e","customerName":"Ada","lineCount":2,"colour":1,"isRush":true}""",
            camel.toJson(order),
        )
        assertEquals(order, camel.fromJson(camel.toJson(order), Order::class.java))
    }

    @Test
    fun snake_case_stores_lower_snake_case() {
        assertEquals(
            """{"order_id":"0f8fad5b-d9cb-469f-a165-70867728950e","customer_name":"Ada","line_count":2,"colour":1,"is_rush":true}""",
            snake.toJson(order),
        )
        assertEquals(order, snake.fromJson(snake.toJson(order), Order::class.java))
    }

    @Test
    fun member_names_are_matched_exactly() {
        // System.Text.Json matches a name exactly, and so does a query against the stored JSON: a member in another
        // case is another member, which is skipped, and the one that is missing is null
        val read = default.fromJson("""{"orderId":"0f8fad5b-d9cb-469f-a165-70867728950e","customername":"Ada","LineCount":2,"Colour":1,"IsRush":true}""", Lenient::class.java)
        assertNull(read.orderId)
        assertNull(read.customerName)
        assertEquals(2, read.lineCount)
    }

    class Lenient(val orderId: UUID?, val customerName: String?, val lineCount: Int?)

    class Renamed(@JsonProperty("explicit_name") val renamed: String, val plainName: String, @JsonIgnore val secret: String? = null)

    @Test
    fun a_name_given_with_JsonProperty_is_kept_under_every_casing() {
        val value = Renamed("a", "b", "never stored")
        assertEquals("""{"explicit_name":"a","PlainName":"b"}""", default.toJson(value))
        assertEquals("""{"explicit_name":"a","plainName":"b"}""", camel.toJson(value))
        assertEquals("""{"explicit_name":"a","plain_name":"b"}""", snake.toJson(value))
        for (s in listOf(default, camel, snake)) {
            val read = s.fromJson(s.toJson(value), Renamed::class.java)
            assertEquals("a", read.renamed)
            assertEquals("b", read.plainName)
            assertNull(read.secret)
        }
    }

    @Test
    fun dictionary_keys_are_never_renamed() {
        val value = mapOf("someKey" to 1, "Other_Key" to 2, "UPPER" to 3)
        for (s in listOf(default, camel, snake)) assertEquals("""{"someKey":1,"Other_Key":2,"UPPER":3}""", s.toJson(value))
    }

    @Test
    fun the_json_names_of_a_type_are_what_a_query_has_to_use() {
        assertEquals(
            linkedMapOf("orderId" to "OrderId", "customerName" to "CustomerName", "lineCount" to "LineCount", "colour" to "Colour", "isRush" to "IsRush"),
            default.jsonNames(Order::class.java),
        )
        assertEquals(listOf("order_id", "customer_name", "line_count", "colour", "is_rush"), snake.jsonNames(Order::class.java).values.toList())
        assertEquals(listOf("orderId", "customerName", "lineCount", "colour", "isRush"), camel.jsonNames(Order::class.java).values.toList())

        // @JsonProperty names are reported as given, and an ignored member is not reported
        assertEquals(linkedMapOf("renamed" to "explicit_name", "plainName" to "PlainName"), default.jsonNames(Renamed::class.java))
        assertEquals(linkedMapOf("renamed" to "explicit_name", "plainName" to "plain_name"), snake.jsonNames(Renamed::class.java))

        // a Java record
        assertEquals(linkedMapOf("amount" to "Amount", "currency" to "Currency"), default.jsonNames(JavaMemberTypes.Money::class.java))
        assertEquals(linkedMapOf("sku" to "sku", "quantity" to "quantity", "price" to "price", "status" to "status"), camel.jsonNames(JavaMemberTypes.LineItem::class.java))
    }

    // ---------------------------------------------------------------- enums

    class Paint(val colour: Colour, val maybe: Colour?, val all: List<Colour>, val counts: Map<Colour, Int>)

    private val paint = Paint(Colour.DARK_BLUE, null, listOf(Colour.RED, Colour.GREEN), linkedMapOf(Colour.GREEN to 2, Colour.DARK_BLUE to 1))

    @Test
    fun an_enum_is_stored_as_its_ordinal_by_default() {
        assertEquals("""{"Colour":1,"Maybe":null,"All":[0,2],"Counts":{"Green":2,"DarkBlue":1}}""", default.toJson(paint))
        assertEquals(1, default.storedEnumValue(Colour.DARK_BLUE))
    }

    @Test
    fun an_enum_stored_as_a_string_takes_the_name_of_its_dotnet_twin() {
        assertEquals("""{"Colour":"DarkBlue","Maybe":null,"All":["Red","Green"],"Counts":{"Green":2,"DarkBlue":1}}""", strings.toJson(paint))
        assertEquals("DarkBlue", strings.storedEnumValue(Colour.DARK_BLUE))
    }

    @Test
    fun a_dictionary_key_is_the_enums_name_in_both_modes() {
        for (s in listOf(default, strings)) {
            val read = s.fromJson("""{"Colour":0,"Maybe":null,"All":[],"Counts":{"Green":2,"DarkBlue":1}}""", Paint::class.java)
            assertEquals(mapOf(Colour.GREEN to 2, Colour.DARK_BLUE to 1), read.counts)
        }
    }

    @Test
    fun either_stored_form_is_read_in_either_mode() {
        for (s in listOf(default, strings)) {
            for (json in listOf(
                """{"Colour":1,"Maybe":2,"All":[0,"Green"],"Counts":{}}""",
                """{"Colour":"DarkBlue","Maybe":"Green","All":["Red",2],"Counts":{}}""",
            )) {
                val read = s.fromJson(json, Paint::class.java)
                assertEquals(Colour.DARK_BLUE, read.colour, json)
                assertEquals(Colour.GREEN, read.maybe, json)
                assertEquals(listOf(Colour.RED, Colour.GREEN), read.all, json)
            }
        }
    }

    @Test
    fun an_enum_name_is_read_in_any_letter_case() {
        for (text in listOf("DarkBlue", "darkblue", "DARKBLUE", "darkBlue")) {
            assertEquals(Colour.DARK_BLUE, strings.fromJson("\"$text\"", Colour::class.java), text)
        }
    }

    @Test
    fun an_unknown_enum_value_is_an_error_not_a_null() {
        for (json in listOf("\"Purple\"", "\"DARK_BLUE\"", "7", "-1")) {
            assertThrows(JacksonException::class.java, { strings.fromJson(json, Colour::class.java) }, json)
        }
    }

    enum class Level(@get:JsonValue val code: Int) { LOW(10), HIGH(20) }

    @Test
    fun an_enum_that_declares_its_own_values_keeps_them() {
        // a .NET enum with explicit values: the JVM twin says so with @JsonValue
        assertEquals("[20,10]", default.toJson(listOf(Level.HIGH, Level.LOW)))
        assertEquals(Level.HIGH, default.fromJson("20", Level::class.java))
        assertEquals(20, default.storedEnumValue(Level.HIGH))
    }

    // ---------------------------------------------------------------- nulls, missing and unknown members

    data class Optional(val name: String?, val count: Int?, val tags: List<String>?, val nested: Order?)

    @Test
    fun nulls_are_written() {
        assertEquals("""{"Name":null,"Count":null,"Tags":null,"Nested":null}""", default.toJson(Optional(null, null, null, null)))
        assertEquals("null", default.toJson(null))
    }

    @Test
    fun a_null_and_a_missing_member_are_read_as_null() {
        assertEquals(Optional(null, null, null, null), default.fromJson("""{"Name":null,"Count":null,"Tags":null,"Nested":null}""", Optional::class.java))
        assertEquals(Optional(null, null, null, null), default.fromJson("{}", Optional::class.java))
    }

    data class WithDefaults(val name: String = "unnamed", val count: Int = 7, val tags: List<String> = listOf("a"))

    @Test
    fun a_missing_member_takes_a_kotlin_default_and_a_null_does_not() {
        assertEquals(WithDefaults(), default.fromJson("{}", WithDefaults::class.java))
        assertEquals(WithDefaults(name = "x"), default.fromJson("""{"Name":"x"}""", WithDefaults::class.java))
        // a stored null is a null: for a member that cannot be null it is an error, never the default
        assertThrows(JacksonException::class.java) { default.fromJson("""{"Name":null}""", WithDefaults::class.java) }
        assertThrows(JacksonException::class.java) { default.fromJson("""{"Tags":null}""", WithDefaults::class.java) }
    }

    class Strict(val name: String, val count: Int, val note: String?)

    @Test
    fun a_missing_member_without_a_default() {
        // Kotlin: a nullable member is null and a number is zero; any other member that cannot be null is an error
        val read = default.fromJson("""{"Name":"x"}""", Strict::class.java)
        assertNull(read.note)
        assertEquals(0, read.count)
        val thrown = assertThrows(JacksonException::class.java) { default.fromJson("""{"Count":1}""", Strict::class.java) }
        assertTrue(thrown.message!!.contains("Name"), thrown.message)

        // a Java record has no nullability to enforce: null, and zero
        val item = default.fromJson("{}", JavaMemberTypes.LineItem::class.java)
        assertNull(item.sku())
        assertEquals(0, item.quantity())
    }

    @Test
    fun a_null_for_a_primitive_is_read_as_zero() {
        // Jackson cannot tell a missing primitive from a null one, and a missing one has to be zero (above); System.Text.Json refuses the null
        assertEquals(0, default.fromJson("""{"Sku":"s","Quantity":null,"Price":null,"Status":0}""", JavaMemberTypes.LineItem::class.java).quantity())
        assertEquals(0, default.fromJson("""{"Id":"${UUID.randomUUID()}","Name":"x","Number":null}""", Target::class.java).number)
    }

    @Test
    fun a_member_the_class_does_not_have_is_skipped() {
        val read = default.fromJson("""{"Id":"0f8fad5b-d9cb-469f-a165-70867728950e","Name":"x","Number":1,"AddedLater":{"Deep":[1,2]},"Another":null}""", Target::class.java)
        assertEquals("x", read.name)
    }

    @Test
    fun only_strict_json_is_read() {
        for (json in listOf("""{"Name":"x",}""", """{'Name':'x'}""", """{Name:"x"}""", """{"Name":"x"} trailing""", """// c
            {"Name":"x"}""", """{"Count":NaN}""")) {
            assertThrows(JacksonException::class.java, { default.fromJson(json, Optional::class.java) }, json)
        }
    }

    // ---------------------------------------------------------------- Kotlin and Java types

    object NothingHappened

    class Empty

    @Test
    fun a_type_with_no_members_is_an_empty_object() {
        assertEquals("{}", default.toJson(NothingHappened))
        assertSame(NothingHappened, default.fromJson("{}", NothingHappened::class.java))
        assertEquals("{}", default.toJson(Empty()))
        default.fromJson("{}", Empty::class.java)
    }

    @Test
    fun a_java_record_is_stored_like_a_kotlin_data_class() {
        val item = JavaMemberTypes.LineItem("SKU-1", 2, JavaMemberTypes.Money(BigDecimal("9.90"), "EUR"), JavaMemberTypes.Status.ON_HOLD)
        assertEquals("""{"Sku":"SKU-1","Quantity":2,"Price":{"Amount":9.90,"Currency":"EUR"},"Status":2}""", default.toJson(item))
        assertEquals("""{"sku":"SKU-1","quantity":2,"price":{"amount":9.90,"currency":"EUR"},"status":"OnHold"}""",
            serializer { it.casing(Casing.CAMEL_CASE).enumStorage(EnumStorage.AS_STRING) }.toJson(item))
        for (s in listOf(default, strings, camel, snake)) assertEquals(item, s.fromJson(s.toJson(item), JavaMemberTypes.LineItem::class.java))
    }

    @Test
    fun a_type_with_type_arguments_is_read() {
        val json = default.toJson(listOf(order, order.copy(lineCount = 9)))
        val read = default.fromJson<List<Order>>(json)
        assertEquals(listOf(2, 9), read.map { it.lineCount })
        @Suppress("UNCHECKED_CAST")
        val viaType = default.fromJson(json, object : TypeReference<List<Order>>() {}.type) as List<Order>
        assertEquals(read, viaType)
    }

    // ---------------------------------------------------------------- numbers

    class Numbers(val whole: Double, val ratio: Float, val price: BigDecimal, val big: Long, val huge: BigInteger, val doubles: DoubleArray, val floats: FloatArray, val boxed: List<Double>, val any: Map<String, Any?>)

    @Test
    fun a_whole_double_is_written_without_a_fraction_wherever_it_is() {
        val value = Numbers(3.0, 2.0f, BigDecimal("12.50"), 9_007_199_254_740_993L, BigInteger("123456789012345678901234567890"),
            doubleArrayOf(1.0, 0.00001), floatArrayOf(1f, 1e9f), listOf(2.0, 1e17), linkedMapOf("d" to 4.0, "f" to 5.0f, "list" to listOf(6.0), "i" to 7))
        assertEquals(
            """{"Whole":3,"Ratio":2,"Price":12.50,"Big":9007199254740993,"Huge":123456789012345678901234567890,""" +
                """"Doubles":[1,1E-05],"Floats":[1,1E+09],"Boxed":[2,1E+17],"Any":{"d":4,"f":5,"list":[6],"i":7}}""",
            default.toJson(value),
        )
    }

    @Test
    fun a_decimal_keeps_its_scale_and_never_takes_an_exponent() {
        assertEquals("[12.50,100,0.000,0.0000000000000000000000000001,1000000]",
            default.toJson(listOf(BigDecimal("12.50"), BigDecimal("100"), BigDecimal("0.000"), BigDecimal("1E-28"), BigDecimal("1E+6"))))
        assertEquals(BigDecimal("12.50"), default.fromJson("12.50", BigDecimal::class.java))
    }

    @Test
    fun a_number_that_is_not_a_json_number_is_refused() {
        for (value in listOf<Any>(Double.NaN, Double.POSITIVE_INFINITY, Float.NaN, listOf(Double.NEGATIVE_INFINITY))) {
            val thrown = assertThrows(Exception::class.java) { default.toJson(value) }
            assertTrue(generateSequence(thrown as Throwable?) { it.cause }.any { it.message?.contains("cannot be stored as JSON") == true }, "$value: $thrown")
        }
    }

    @Test
    fun an_untyped_number_is_a_long_or_a_double() {
        val read = default.fromJson<Map<String, Any?>>("""{"n":2,"big":9007199254740993,"d":1.5,"list":[1,"two"],"nested":{"k":true},"nil":null}""")
        assertEquals(2L, read["n"])
        assertEquals(9_007_199_254_740_993L, read["big"])
        assertEquals(1.5, read["d"])
        assertEquals(listOf(1L, "two"), read["list"])
        assertEquals(mapOf("k" to true), read["nested"])
        assertTrue(read.containsKey("nil"))
    }

    @Test
    fun whatever_the_store_writes_it_reads() {
        // Jackson's defaults stop at a 20,000,000-character string and a 1,000-digit number
        val long = "x".repeat(20_000_001)
        assertEquals(long.length, default.fromJson(default.toJson(long), String::class.java).length)
        val huge = BigInteger.TEN.pow(1500)
        assertEquals(huge, default.fromJson(default.toJson(huge), BigInteger::class.java))
        val key = "k".repeat(50_001)
        assertEquals(1, default.fromJson<Map<String, Int>>(default.toJson(mapOf(key to 1)))[key])
    }

    // ---------------------------------------------------------------- dates and times, in a member

    class Times(
        val instant: Instant,
        val offset: OffsetDateTime,
        val zoned: ZonedDateTime,
        val local: LocalDateTime,
        val day: LocalDate,
        val time: LocalTime,
        val elapsed: Duration,
    )

    @Test
    fun dates_and_times_are_text_in_System_Text_Jsons_forms() {
        val times = Times(
            Instant.parse("2026-03-04T05:06:07.120Z"),
            OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneOffset.UTC),
            ZonedDateTime.of(2026, 7, 1, 12, 0, 0, 0, ZoneId.of("Europe/Warsaw")),
            LocalDateTime.of(2026, 3, 4, 5, 6),
            LocalDate.of(2026, 3, 9),
            LocalTime.of(13, 14, 15, 16_000_000),
            Duration.ofMinutes(90),
        )
        val json = default.toJson(times)
        assertEquals(
            """{"Instant":"2026-03-04T05:06:07.12Z","Offset":"2026-03-04T05:06:07+00:00","Zoned":"2026-07-01T12:00:00+02:00",""" +
                """"Local":"2026-03-04T05:06:00","Day":"2026-03-09","Time":"13:14:15.0160000","Elapsed":"01:30:00"}""",
            json,
        )
        val read = default.fromJson(json, Times::class.java)
        assertEquals(times.instant, read.instant)
        assertEquals(times.offset, read.offset)
        // the offset is stored, the zone's name is not
        assertEquals(times.zoned.toOffsetDateTime(), read.zoned.toOffsetDateTime())
        assertEquals(times.local, read.local)
        assertEquals(times.day, read.day)
        assertEquals(times.time, read.time)
        assertEquals(times.elapsed, read.elapsed)
    }

    @Test
    fun a_date_is_never_a_number_and_a_number_is_never_a_date() {
        assertThrows(JacksonException::class.java) { default.fromJson("1767225600", Instant::class.java) }
        assertThrows(JacksonException::class.java) { default.fromJson("\"not a date\"", OffsetDateTime::class.java) }
        assertThrows(JacksonException::class.java) { default.fromJson("\"PT30S\"", Duration::class.java) }
        assertThrows(JacksonException::class.java) { default.fromJson("30", Duration::class.java) }
    }

    @Test
    fun date_and_time_keys_are_text_too() {
        assertEquals("""{"2026-03-09":1}""", default.toJson(mapOf(LocalDate.of(2026, 3, 9) to 1)))
    }

    // ---------------------------------------------------------------- the other scalars

    class Scalars(val id: UUID, val letter: Char, val payload: ByteArray, val link: URI, val text: String)

    @Test
    fun scalars_take_System_Text_Jsons_forms() {
        val value = Scalars(UUID.fromString("0F8FAD5B-D9CB-469F-A165-70867728950E"), 'x', byteArrayOf(0, 1, 2, -3, -2, -1), URI("https://example.com/a?b=c#d"), "Zażółć 日本語 🎉 <tag> & \"q\"")
        val json = default.toJson(value)
        assertEquals(
            """{"Id":"0f8fad5b-d9cb-469f-a165-70867728950e","Letter":"x","Payload":"AAEC/f7/","Link":"https://example.com/a?b=c#d","Text":"Zażółć 日本語 🎉 <tag> & \"q\""}""",
            json,
        )
        val read = default.fromJson(json, Scalars::class.java)
        assertEquals(value.id, read.id)
        assertEquals('x', read.letter)
        assertArrayEquals(value.payload, read.payload)
        assertEquals(value.link, read.link)
        assertEquals(value.text, read.text)
        // System.Text.Json escapes what the JVM writes as is; both are the same JSON string
        assertEquals(value.text, default.fromJson("\"Za\\u017C\\u00F3\\u0142\\u0107 \\u65E5\\u672C\\u8A9E \\uD83C\\uDF89 \\u003Ctag\\u003E \\u0026 \\u0022q\\u0022\"", String::class.java))
    }

    // ---------------------------------------------------------------- polymorphism

    class Drawing(val outline: Figure, val figures: List<Figure>)

    @Test
    fun a_polymorphic_member_carries_its_discriminator() {
        val drawing = Drawing(Circle(1.5), listOf(Rectangle(2.0, 3.5), Circle(1.0)))
        val json = snake.toJson(drawing)
        // the discriminator's name and its values are not renamed by the casing
        assertEquals("""{"outline":{"${'$'}type":"circle","radius":1.5},"figures":[{"${'$'}type":"rectangle","width":2,"height":3.5},{"${'$'}type":"circle","radius":1}]}""", json)
        val read = snake.fromJson(json, Drawing::class.java)
        assertEquals(drawing.outline, read.outline)
        assertEquals(drawing.figures, read.figures)
    }

    @Test
    fun a_discriminator_is_read_wherever_jsonb_put_it() {
        // jsonb sorts an object's members by length and then by name: "$type" comes after "Width"
        assertEquals(Rectangle(2.0, 3.5), default.fromJson("""{"Width":2,"${'$'}type":"rectangle","Height":3.5}""", Figure::class.java))
    }

    // ---------------------------------------------------------------- modules

    /** A type the application does not own. */
    class Point(val x: Int, val y: Int)

    private class PointSerializer : StdSerializer<Point>(Point::class.java) {
        override fun serialize(value: Point, gen: JsonGenerator, ctxt: SerializationContext) { gen.writeString("${value.x},${value.y}") }
    }

    private class PointDeserializer : StdDeserializer<Point>(Point::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Point =
            p.string.split(',').let { Point(it[0].toInt(), it[1].toInt()) }
    }

    class Pin(val label: String, val at: Point, val colour: Colour)

    @Test
    fun a_module_says_how_a_type_the_application_does_not_own_is_stored() {
        val module = SimpleModule("geometry").addSerializer(Point::class.java, PointSerializer()).addDeserializer(Point::class.java, PointDeserializer())
        val withModule = serializer { it.addModule(module).casing(Casing.SNAKE_CASE) }

        val json = withModule.toJson(Pin("here", Point(3, 4), Colour.GREEN))
        // the module's form for its type; the store's names and enums around it
        assertEquals("""{"label":"here","at":"3,4","colour":2}""", json)
        assertEquals(4, withModule.fromJson(json, Pin::class.java).at.y)

        // and a store without the module is not affected: a mapper is one store's
        assertEquals("""{"Label":"here","At":{"X":3,"Y":4},"Colour":2}""", default.toJson(Pin("here", Point(3, 4), Colour.GREEN)))
    }

    @Test
    fun only_the_modules_that_were_named_are_in_the_mapper() {
        // Jackson's Kotlin module can be discovered from the classpath (it has a service entry); the store never asks
        assertEquals(listOf("tools.jackson.module.kotlin.KotlinModule", StoreMapper.MODULE_NAME), default.moduleNames)
        val withModule = serializer { it.addModule(SimpleModule("geometry")).addModule(SimpleModule("money")) }
        assertEquals(listOf("tools.jackson.module.kotlin.KotlinModule", StoreMapper.MODULE_NAME, "geometry", "money"), withModule.moduleNames)
    }

    // ---------------------------------------------------------------- one store, one serializer

    @Test
    fun a_store_builds_its_serializer_without_a_connection_and_keeps_it() {
        val store = DocumentStore.forOptions(StoreOptions.builder(NoDatabase).serialization { it.enumStorage(EnumStorage.AS_STRING) }.build())
        assertSame(store.serializer, store.serializer)
        assertEquals(EnumStorage.AS_STRING, store.serializer.enumStorage)
        assertEquals("\"DarkBlue\"", store.serializer.toJson(Colour.DARK_BLUE))
    }

    @Test
    fun two_stores_with_different_settings_do_not_affect_each_other() {
        val first = DocumentStore.forOptions(StoreOptions.builder(NoDatabase).storeName("first").serialization { it.casing(Casing.SNAKE_CASE).enumStorage(EnumStorage.AS_STRING) }.build())
        val second = DocumentStore.forOptions(StoreOptions.builder(NoDatabase).storeName("second").build())

        assertEquals("""{"order_id":"0f8fad5b-d9cb-469f-a165-70867728950e","customer_name":"Ada","line_count":2,"colour":"DarkBlue","is_rush":true}""", first.serializer.toJson(order))
        assertEquals("""{"OrderId":"0f8fad5b-d9cb-469f-a165-70867728950e","CustomerName":"Ada","LineCount":2,"Colour":1,"IsRush":true}""", second.serializer.toJson(order))
        assertFalse(first.serializer === second.serializer)
    }

    @Test
    fun the_serializer_is_safe_to_share_between_threads() {
        val expected = JsonShape.canonical(default.toJson(order))
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val threads = (1..8).map {
            Thread.ofVirtual().start {
                repeat(2_000) {
                    val json = default.toJson(order)
                    if (JsonShape.canonical(json) != expected || default.fromJson(json, Order::class.java) != order) failures += json
                }
            }
        }
        threads.forEach { it.join() }
        assertEquals(emptyList<String>(), failures.toList())
    }
}
