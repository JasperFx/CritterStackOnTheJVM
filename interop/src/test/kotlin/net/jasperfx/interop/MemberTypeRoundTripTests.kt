package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventRegistry
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.marten.testing.JsonShape
import net.jasperfx.marten.testing.membertypes.JavaMemberTypes
import net.jasperfx.marten.testing.membertypes.MemberTypeData
import net.jasperfx.marten.testing.membertypes.MemberTypeShapes
import net.jasperfx.marten.testing.membertypes.MemberTypesDocument
import net.jasperfx.marten.testing.membertypes.MemberTypesRecorded
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.sql.ResultSet
import java.time.ZoneOffset
import java.util.UUID

/**
 * Issue #31's done condition: a fixture of every supported member type goes round in both directions, and the event
 * `data` and document `data` columns the JVM writes are, byte for byte, what Marten 10 writes.
 *
 * The fixture is `MemberTypesRecorded` (an event) and `MemberTypesDocument` (a document holding the same members):
 * interop/dotnet/MartenInterop/MemberTypes.cs in .NET, and on the JVM a Kotlin class and a Java record with the same
 * values (marten's test fixtures, `net.jasperfx.marten.testing.membertypes`).
 *
 * The JVM store's names are the JVM's own (`taskId`, where a default .NET store holds `TaskId`), so the comparison
 * runs under four PAIRS of settings that give both sides the same names ([MemberTypeShapes]): a default JVM store
 * and a .NET store on camel case, with enums as integers and as strings; both on camel case; both on snake case with
 * enums as strings. The members carry no annotation for it. The enums do: .NET stores `InProgress` for a string enum
 * and for a dictionary key, so the Kotlin twin declares its constants in that spelling and the Java twin names each
 * constant with `@JsonProperty`. No pair has a .NET store on its default casing; `DotnetWritesJvmReadsTests` and
 * `JvmWritesDotnetReadsTests` cover that, with `@JsonProperty` on every member of a smaller fixture.
 *
 * For each pair, .NET Marten writes the event and the document through its session, and the JVM writes the same
 * values from both twins through two JVM stores with the pair's settings over the schema .NET created, a Kotlin
 * application's and a Java application's: each starts a stream with its event class and stores its document in one
 * session and one save. The stores change nothing in the schema (`AutoCreate.NONE`). Then:
 *
 * 1. the raw JSON the JVM serializer writes is, token for token, the raw JSON Marten's serializer writes;
 * 2. the JVM reads the rows .NET wrote into both twins, and writes them back the same;
 * 3. .NET Marten reads the rows the JVM wrote and finds the values of its own fixture;
 * 4. `data::text` of a row the JVM wrote equals `data::text` of the row .NET wrote.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MemberTypeRoundTripTests {
    /** One pair of settings: [shape] names the pair (its JVM side), [dotnetShape] the console's shape for its .NET side. */
    private class Round(val shape: String) {
        val dotnetShape: String = MemberTypeShapes.dotnetShape(shape)
        val schema: String = InteropShapes.schemaFor(shape)
        val serializer: StoreSerializer = MemberTypeShapes.serializer(shape)
        var pool: HikariDataSource? = null
        val ds: HikariDataSource get() = checkNotNull(pool) { "the schema for $shape was not created" }
        val stores = ArrayList<DocumentStore>()

        /** A JVM store with the pair's settings over the schema .NET created, which it uses as it finds it. */
        fun store(configure: (StoreOptions.Builder) -> Unit): DocumentStore =
            MemberTypeShapes.configure(shape, StoreOptions.builder(TestDataSource()).databaseSchemaName(schema).autoCreate(AutoCreate.NONE))
                .also(configure).buildStore().also { stores += it }
        val dotnetStream: UUID = UUID.randomUUID()
        val dotnetDocument: UUID = UUID.randomUUID()
        val kotlinStream: UUID = UUID.randomUUID()
        val javaStream: UUID = UUID.randomUUID()
        val kotlinDocument: UUID = UUID.randomUUID()
        val javaDocument: UUID = UUID.randomUUID()
    }

    companion object {
        /** The alias of the Kotlin document class, and of .NET's: the Java record, a nested class, is given it. */
        const val DOCUMENT_ALIAS = "membertypesdocument"

        @JvmStatic fun shapes(): List<String> = MemberTypeShapes.all
    }

    private val json = DotnetHarness.json
    private val rounds = LinkedHashMap<String, Round>()
    private val alias = EventRegistry().eventMappingFor(MemberTypesRecorded::class.java).alias()

    private fun round(shape: String): Round = rounds.getValue(shape)

    @BeforeAll
    fun bothSidesWrite() {
        DotnetHarness.assumeAvailable()
        for (shape in MemberTypeShapes.all) {
            val round = Round(shape)
            DotnetHarness.run("create-schema", round.dotnetShape, round.schema)
            round.pool = dataSourceIn(round.schema)
            rounds[shape] = round

            DotnetHarness.run("write-matrix", round.dotnetShape, round.schema,
                json.writeValueAsString(mapOf("stream" to round.dotnetStream.toString(), "document" to round.dotnetDocument.toString())))

            // the JVM, as a Kotlin application: a stream and a document in one session, one save, one composite
            val kotlin = round.store { it.registerDocumentType(MemberTypesDocument::class.java) }
            kotlin.lightweightSession().use { session ->
                session.events.startStream(round.kotlinStream, MemberTypeData.matrix())
                session.store(MemberTypeData.document(round.kotlinDocument))
                session.saveChanges()
            }
            // and as a Java application, whose record is nested in a class: it names the table's alias
            val java = round.store { it.document(JavaMemberTypes.MemberTypesDocument::class.java) { mapping -> mapping.alias(DOCUMENT_ALIAS) } }
            java.lightweightSession().use { session ->
                session.events.startStream(round.javaStream, JavaMemberTypes.matrix())
                session.store(JavaMemberTypes.document(round.javaDocument))
                session.saveChanges()
            }
        }
    }

    @AfterAll
    fun close() {
        rounds.values.forEach { round ->
            round.stores.forEach { it.close() }
            round.pool?.close()
        }
    }

    /** The `data` column of one row of the matrix document's table, as text. */
    private class StoredDocumentData(private val id: UUID) : QueryHandler<String> {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select data::text from mt_doc_membertypesdocument where id = ").appendParameter(id)
        }

        override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
    }

    private fun <T> read(round: Round, handler: QueryHandler<T>): T? {
        val batch = BatchedQuery(round.ds)
        val result = batch.add(handler)
        batch.execute()
        return result.get()
    }

    private fun eventData(round: Round, stream: UUID): String = read(round, StoredEvents(stream))!!.single().data

    private fun documentData(round: Round, id: UUID): String = read(round, StoredDocumentData(id))!!

    private fun assertSameJson(expected: String, actual: String, what: String) =
        assertEquals(emptyList<String>(), JsonShape.differences(expected, actual), what)

    /**
     * The same JSON but for the fixture's one negative zero: `jsonb` holds `0` for `-0` whichever runtime wrote it,
     * so a value read from the database is written back as `0`.
     */
    private fun assertSameJsonButForNegativeZero(expected: String, actual: String, what: String) {
        val negativeZero = Regex(""".*\.[Dd]oubles\[1]: expected -0 but was 0""")
        assertEquals(emptyList<String>(), JsonShape.differences(expected, actual).filterNot(negativeZero::matches), what)
    }

    // ---------------------------------------------------------------- the two serializers, with no database between them

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the raw JSON the JVM writes is the raw JSON Marten writes`(shape: String) {
        val round = round(shape)
        val marten = DotnetHarness.run("serialize-matrix", round.dotnetShape, round.schema)
        // the two sides of the pair: the JVM store's settings, and the settings Marten reports for the .NET store
        assertEquals(MemberTypeShapes.enumStorage(shape) to MemberTypeShapes.casing(shape), round.serializer.enumStorage to round.serializer.casing)
        assertEquals(MemberTypeShapes.dotnetSettings(shape), marten["enumStorage"].asString() to marten["casing"].asString())

        val event = marten["event"].asString()
        assertSameJson(event, round.serializer.toJson(MemberTypeData.matrix()), "the Kotlin class")
        assertSameJson(event, round.serializer.toJson(JavaMemberTypes.matrix()), "the Java record")

        val document = marten["document"].asString()
        assertSameJson(document, round.serializer.toJson(MemberTypeData.document(MemberTypeData.identifier)), "the Kotlin document")
        assertSameJson(document, round.serializer.toJson(JavaMemberTypes.document(JavaMemberTypes.IDENTIFIER)), "the Java document")
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the answers kept for the tests that run without dotnet are what Marten answers today`(shape: String) {
        // marten's MemberTypeMatrixTests holds the JVM's JSON against these kept answers, where there is no .NET SDK.
        // When this fails the console's fixture or Marten changed: copy the new answers over the kept ones
        // (marten/src/testFixtures/resources/marten-10-json), as interop/README.md says.
        val marten = DotnetHarness.run("serialize-matrix", round(shape).dotnetShape, round(shape).schema)
        val kept = MemberTypeShapes.kept(shape)
        assertEquals(kept["event"].asString(), marten["event"].asString())
        assertEquals(kept["document"].asString(), marten["document"].asString())
        assertEquals(kept["martenVersion"].asString(), marten["martenVersion"].asString())
    }

    @Test
    fun `the kept naming answers are what System Text Json's policies answer today`() {
        val kept = MemberTypeShapes.keptNaming()["names"].items()
        val asked = json.writeValueAsString(mapOf("names" to kept.map { it["name"].asString() }))
        val answered = DotnetHarness.run("naming", input = asked)["names"].items()
        assertEquals(kept.map { Triple(it["name"].asString(), it["camelCase"].asString(), it["snakeCase"].asString()) },
            answered.map { Triple(it["name"].asString(), it["camelCase"].asString(), it["snakeCase"].asString()) })
    }

    // ---------------------------------------------------------------- .NET writes, the JVM reads

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the JVM reads the event dotnet wrote into a Kotlin class and a Java record`(shape: String) {
        val round = round(shape)
        val stored = read(round, StoredEvents(round.dotnetStream))!!.single()
        assertEquals(alias, stored.type, "the alias the JVM computes is the one Marten stored")

        val kotlin = round.serializer.fromJson(stored.data, MemberTypesRecorded::class.java)
        assertSameJsonButForNegativeZero(round.serializer.toJson(MemberTypeData.matrix()), round.serializer.toJson(kotlin), "the Kotlin class")
        assertEquals(MemberTypeData.matrix().offsetMoment, kotlin.offsetMoment)
        assertEquals(ZoneOffset.ofHours(2), kotlin.offsetMoment.offset)
        assertEquals(MemberTypeData.matrix().price, kotlin.price)
        assertEquals(ULong.MAX_VALUE, kotlin.unsigned)

        val java = round.serializer.fromJson(stored.data, JavaMemberTypes.MemberTypesRecorded::class.java)
        assertSameJsonButForNegativeZero(round.serializer.toJson(JavaMemberTypes.matrix()), round.serializer.toJson(java), "the Java record")
        assertEquals(JavaMemberTypes.Status.IN_PROGRESS, java.status())
        assertEquals(JavaMemberTypes.matrix().elapsed(), java.elapsed())
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the JVM reads the document dotnet stored into a Kotlin class and a Java record`(shape: String) {
        val round = round(shape)
        val stored = documentData(round, round.dotnetDocument)

        val kotlin = round.serializer.fromJson(stored, MemberTypesDocument::class.java)
        assertEquals(round.dotnetDocument, kotlin.id)
        assertEquals("member types", kotlin.name)
        assertEquals(3, kotlin.revision)
        assertSameJsonButForNegativeZero(round.serializer.toJson(MemberTypeData.document(round.dotnetDocument)), round.serializer.toJson(kotlin), "the Kotlin document")

        val java = round.serializer.fromJson(stored, JavaMemberTypes.MemberTypesDocument::class.java)
        assertSameJsonButForNegativeZero(round.serializer.toJson(JavaMemberTypes.document(round.dotnetDocument)), round.serializer.toJson(java), "the Java document")
    }

    // ---------------------------------------------------------------- the JVM writes, .NET reads

    private fun dotnetReads(round: Round): JsonNode = DotnetHarness.run("read-matrix", round.dotnetShape, round.schema, json.writeValueAsString(mapOf(
        "streams" to listOf(round.kotlinStream, round.javaStream, round.dotnetStream).map { it.toString() },
        "documents" to listOf(round.kotlinDocument, round.javaDocument, round.dotnetDocument).map { it.toString() },
    )))

    private fun assertEqualInDotnet(read: JsonNode, what: String) {
        assertFalse(read.has("error"), "$what: ${read["message"]}")
        val comparison = read["comparison"]
        assertTrue(comparison["equal"].asBoolean()) {
            "$what: Marten read something else than its own fixture: " +
                JsonShape.differences(comparison["expected"].asString(), comparison["actual"].asString())
        }
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun `dotnet reads the events the JVM appended and finds its own fixture's values`(shape: String) {
        val read = dotnetReads(round(shape))["streams"].items()
        assertEquals(3, read.size)
        for ((index, what) in listOf("the Kotlin class's event", "the Java record's event", "the event .NET wrote itself").withIndex()) {
            val stream = read[index]
            assertEqualInDotnet(stream, what)
            assertEquals(1, stream["count"].asInt(), what)
            assertEquals("member_types_recorded", stream["eventTypeName"].asString(), what)
            assertEquals("MartenInterop.MemberTypesRecorded", stream["clrType"].asString(), what)
            // a few members as .NET holds them, in the console's report format (enums by name)
            assertEquals("InProgress", stream["status"].asString(), what)
            assertEquals("OnHold", stream["maybeStatus"].asString(), what)
            assertEquals("High", stream["priority"].asString(), what)
            assertEquals(120.0, stream["offsetMomentOffsetMinutes"].asDouble(), what)
            assertEquals("Utc", stream["utcMomentKind"].asString(), what)
            assertEquals("Unspecified", stream["localMomentKind"].asString(), what)
            assertEquals(937_840_050_000L, stream["elapsedTicks"].asLong(), what)
            assertEquals("Circle", stream["outline"].asString(), what)
            assertEquals("renamed", stream["renamed"].asString(), what)
        }
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun `dotnet loads the documents the JVM upserted and finds its own fixture's values`(shape: String) {
        val read = dotnetReads(round(shape))["documents"].items()
        assertEquals(3, read.size)
        for ((index, what) in listOf("the Kotlin document", "the Java document", "the document .NET stored itself").withIndex()) {
            val document = read[index]
            assertFalse(document.has("error"), "$what: ${document["message"]}")
            assertTrue(document["found"].asBoolean(), what)
            assertEqualInDotnet(document, what)
            assertEquals("member types", document["name"].asString(), what)
            assertEquals(3, document["revision"].asInt(), what)
        }
    }

    // ---------------------------------------------------------------- the stored bytes

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the event data column the JVM writes is byte for byte what Marten writes`(shape: String) {
        val round = round(shape)
        val marten = eventData(round, round.dotnetStream)
        assertTrue(marten.length > 2_000, "the row is there, with the whole fixture in it")
        assertEquals(marten, eventData(round, round.kotlinStream), "the Kotlin class")
        assertEquals(marten, eventData(round, round.javaStream), "the Java record")
    }

    @ParameterizedTest
    @MethodSource("shapes")
    fun `the document data column the JVM writes is byte for byte what Marten writes`(shape: String) {
        val round = round(shape)
        // each document's data holds its own id, and nothing else differs
        val marten = documentData(round, round.dotnetDocument).replace(round.dotnetDocument.toString(), "ID")
        assertTrue(marten.length > 2_000 && marten.contains("\"ID\""), "the row is there, with its id in the data")
        assertEquals(marten, documentData(round, round.kotlinDocument).replace(round.kotlinDocument.toString(), "ID"), "the Kotlin document")
        assertEquals(marten, documentData(round, round.javaDocument).replace(round.javaDocument.toString(), "ID"), "the Java document")
    }

    // ---------------------------------------------------------------- values only the JVM can hold

    private fun dotnetDeserializes(event: String): JsonNode =
        DotnetHarness.run("deserialize-matrix", round(MemberTypeShapes.DEFAULT).dotnetShape, round(MemberTypeShapes.DEFAULT).schema, json.writeValueAsString(mapOf("event" to event)))

    @Test
    fun `what Marten makes of the JVM's nanoseconds`() {
        // .NET's tick is 100 ns. The JVM store keeps a date-time's nine digits; this is what a .NET reader does with them.
        val serializer = round(MemberTypeShapes.DEFAULT).serializer
        val written = serializer.toJson(MemberTypeData.matrix())
        assertTrue(written.contains("\"2026-03-04T05:06:07.12Z\"") && written.contains("\"2026-03-04T05:06:07.123+02:00\""), written)
        val nanos = written
            .replace("\"2026-03-04T05:06:07.12Z\"", "\"2026-03-04T05:06:07.123456789Z\"")
            .replace("\"2026-03-04T05:06:07.123+02:00\"", "\"2026-03-04T05:06:07.123456789+02:00\"")

        val read = dotnetDeserializes(nanos)
        assertTrue(read["ok"].asBoolean(), "Marten refused nine fraction digits: ${read["message"]}")
        val rewritten = json.readTree(read["written"].asString())
        assertEquals("2026-03-04T05:06:07.1234567Z", rewritten["utcMoment"].asString(), "the last two digits are dropped, not rounded")
        assertEquals("2026-03-04T05:06:07.1234567+02:00", rewritten["offsetMoment"].asString())
    }

    @Test
    fun `what Marten makes of a value nested deeper than System Text Json reads`() {
        // System.Text.Json reads 64 levels by default and Marten does not raise that; the JVM store writes 1,000.
        val serializer = round(MemberTypeShapes.DEFAULT).serializer
        val written = serializer.toJson(MemberTypeData.matrix())
        assertTrue(written.contains("\"nested\":{\"k\":\"v\"}"), written)
        fun nested(levels: Int): String = written.replace("\"nested\":{\"k\":\"v\"}", "\"nested\":" + "{\"k\":".repeat(levels) + "\"v\"" + "}".repeat(levels))

        // the event is level 1 and `extra` level 2: 61 more objects end at level 63, 70 more pass 64
        assertTrue(dotnetDeserializes(nested(61))["ok"].asBoolean(), "63 levels are read")
        val deep = dotnetDeserializes(nested(70))
        assertFalse(deep["ok"].asBoolean(), "72 levels were read: ${deep["written"]}")
        assertTrue(deep["message"].asString().contains("64"), deep["message"].asString())
        // and the JVM reads its own
        assertEquals(70, generateSequence(serializer.fromJson(nested(70), MemberTypesRecorded::class.java).extra["nested"]) { (it as? Map<*, *>)?.get("k") }.count() - 1)
    }
}
