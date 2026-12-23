package net.jasperfx.marten

import net.jasperfx.marten.testing.JsonShape
import net.jasperfx.marten.testing.membertypes.JavaMemberTypes
import net.jasperfx.marten.testing.membertypes.MemberTypeData
import net.jasperfx.marten.testing.membertypes.MemberTypeShapes
import net.jasperfx.marten.testing.membertypes.MemberTypesDocument
import net.jasperfx.marten.testing.membertypes.MemberTypesRecorded
import net.jasperfx.marten.testing.membertypes.OrderStatus
import net.jasperfx.marten.testing.membertypes.TaskPriority
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration
import java.time.ZoneOffset

/**
 * The fixture of every supported member type (#31) against what Marten 10 wrote for it: the interop console's
 * `serialize-matrix` answers, kept under `marten-10-json/`, for the four settings in [MemberTypeShapes]. No database
 * and no .NET SDK: the interop harness (`MemberTypeRoundTripTests`) checks that the kept answers are current, and
 * runs the same comparison through the database in both directions.
 *
 * The comparison is token for token ([JsonShape]): a member more or less, a `3.0` for a `3`, a `Z` for a `+00:00`
 * or an enum's name for its ordinal is a difference.
 */
class MemberTypeMatrixTests {
    companion object {
        @JvmStatic fun shapes(): List<String> = MemberTypeShapes.all
    }

    private fun keptEvent(shape: String): String = MemberTypeShapes.kept(shape)["event"].asString()

    private fun keptDocument(shape: String): String = MemberTypeShapes.kept(shape)["document"].asString()

    private fun assertSameJson(expected: String, actual: String) = assertEquals(emptyList<String>(), JsonShape.differences(expected, actual))

    /**
     * The same JSON but for the one negative zero in the fixture. Read from Marten's raw text, `-0` becomes the
     * JVM's `0.0`, so it is written back as `0`. It makes no difference to what is stored: `jsonb` holds `0` for
     * `-0` whichever runtime wrote it.
     */
    private fun assertSameJsonButForNegativeZero(expected: String, actual: String) {
        val differences = JsonShape.differences(expected, actual)
        assertEquals(1, differences.size, differences.toString())
        assertTrue(Regex(""".*\.[Dd]oubles\[1]: expected -0 but was 0""").matches(differences.single()), differences.toString())
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun the_kept_answers_are_for_these_settings(shape: String) {
        val kept = MemberTypeShapes.kept(shape)
        assertEquals(shape, kept["shape"].asString())
        assertTrue(kept["martenVersion"].asString().startsWith("10."), kept["martenVersion"].asString())
        val enumStorage = mapOf("AsInteger" to EnumStorage.AS_INTEGER, "AsString" to EnumStorage.AS_STRING)
        val casing = mapOf("Default" to Casing.DEFAULT, "CamelCase" to Casing.CAMEL_CASE, "SnakeCase" to Casing.SNAKE_CASE)
        assertEquals(MemberTypeShapes.enumStorage(shape), enumStorage[kept["enumStorage"].asString()])
        assertEquals(MemberTypeShapes.casing(shape), casing[kept["casing"].asString()])
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun a_kotlin_class_is_written_as_Marten_writes_its_dotnet_twin(shape: String) {
        val serializer = MemberTypeShapes.serializer(shape)
        assertSameJson(keptEvent(shape), serializer.toJson(MemberTypeData.matrix()))
        assertSameJson(keptDocument(shape), serializer.toJson(MemberTypeData.document(MemberTypeData.identifier)))
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun a_java_record_is_written_as_Marten_writes_its_dotnet_twin(shape: String) {
        val serializer = MemberTypeShapes.serializer(shape)
        assertSameJson(keptEvent(shape), serializer.toJson(JavaMemberTypes.matrix()))
        assertSameJson(keptDocument(shape), serializer.toJson(JavaMemberTypes.document(JavaMemberTypes.IDENTIFIER)))
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun what_Marten_wrote_is_read_into_a_kotlin_class_and_written_back_the_same(shape: String) {
        val serializer = MemberTypeShapes.serializer(shape)
        val event = serializer.fromJson(keptEvent(shape), MemberTypesRecorded::class.java)
        assertSameJsonButForNegativeZero(keptEvent(shape), serializer.toJson(event))
        val document = serializer.fromJson(keptDocument(shape), MemberTypesDocument::class.java)
        assertSameJsonButForNegativeZero(keptDocument(shape), serializer.toJson(document))
        assertEquals(MemberTypeData.identifier, document.id)
        assertEquals(3, document.revision)
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun what_Marten_wrote_is_read_into_a_java_record_and_written_back_the_same(shape: String) {
        val serializer = MemberTypeShapes.serializer(shape)
        val event = serializer.fromJson(keptEvent(shape), JavaMemberTypes.MemberTypesRecorded::class.java)
        assertSameJsonButForNegativeZero(keptEvent(shape), serializer.toJson(event))
        val document = serializer.fromJson(keptDocument(shape), JavaMemberTypes.MemberTypesDocument::class.java)
        assertSameJsonButForNegativeZero(keptDocument(shape), serializer.toJson(document))
        assertEquals(JavaMemberTypes.IDENTIFIER, document.id())
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun the_values_Marten_wrote_are_the_values_read(shape: String) {
        val read = MemberTypeShapes.serializer(shape).fromJson(keptEvent(shape), MemberTypesRecorded::class.java)
        val expected = MemberTypeData.matrix()

        assertEquals(MemberTypeData.UNICODE, read.unicode)
        assertNull(read.noText)
        assertEquals("renamed", read.renamed)
        assertTrue(read.isActive)
        assertEquals(200.toUByte(), read.tinyNumber)
        assertEquals(ULong.MAX_VALUE, read.unsigned)
        assertEquals(Long.MIN_VALUE, read.lowestNumber)
        assertEquals(expected.huge, read.huge)
        assertEquals(expected.price, read.price) // 12.50, with its scale
        assertEquals(expected.floats, read.floats)
        // the negative zero is read as zero (see assertSameJsonButForNegativeZero)
        assertArrayEquals(expected.doubles.also { it[1] = 0.0 }, read.doubles)
        assertEquals(expected.decimals, read.decimals)
        assertEquals(TaskPriority.HIGH, read.priority)
        assertEquals(OrderStatus.IN_PROGRESS, read.status)
        assertNull(read.noPriority)
        assertEquals(OrderStatus.ON_HOLD, read.maybeStatus)
        assertEquals(expected.statuses, read.statuses)
        assertEquals(expected.offsetMoment, read.offsetMoment)
        assertEquals(ZoneOffset.ofHours(2), read.offsetMoment.offset)
        assertEquals(expected.utcOffsetMoment, read.utcOffsetMoment)
        assertEquals(expected.negativeOffsetMoment, read.negativeOffsetMoment)
        assertEquals(expected.utcMoment, read.utcMoment)
        assertEquals(expected.localMoment, read.localMoment)
        assertEquals(expected.day, read.day)
        assertEquals(expected.timeOfDay, read.timeOfDay)
        assertEquals(expected.elapsed, read.elapsed)
        assertEquals(Duration.ofDays(1).plusMillis(1).negated(), read.negativeElapsed)
        assertArrayEquals(expected.payload, read.payload)
        assertEquals(0, read.emptyPayload.size)
        assertEquals(expected.link, read.link)
        assertEquals(expected.items, read.items)
        assertEquals(expected.tags, read.tags)
        assertEquals(expected.grid, read.grid)
        assertEquals(expected.sparse, read.sparse)
        assertEquals(expected.prices, read.prices)
        assertEquals(expected.byId, read.byId)
        assertEquals(expected.byPriority, read.byPriority)
        assertEquals(expected.byNumber, read.byNumber)
        assertEquals(9_007_199_254_740_993L, read.extra["big"])
        assertEquals(expected.total, read.total)
        assertEquals(expected.outline, read.outline)
        assertEquals(expected.figures, read.figures)
    }
}
