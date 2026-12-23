package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

/**
 * The public session calls both ways (#36), in one schema that .NET created: `insert`, `update`, `delete` and
 * `store` on the JVM against `Insert`, `Update`, `Delete` and `Store` on released .NET Marten, for a document keyed
 * by a strong-typed id around a Guid (`InteropCoupon`) and one keyed by a day (`InteropDailyTotal`).
 *
 * The .NET store is on its default casing, so the JVM twins carry `@JsonProperty` with the .NET names (#31).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DocumentCallsInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_document_calls")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json

    @BeforeAll
    fun dotnetCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    private fun call(op: String, coupon: InteropCoupon): Map<String, Any?> =
        mapOf("kind" to "coupon", "op" to op, "id" to coupon.id.value.toString(), "description" to coupon.description, "percentOff" to coupon.percentOff)

    private fun call(op: String, total: InteropDailyTotal): Map<String, Any?> =
        mapOf("kind" to "day", "op" to op, "id" to total.id.toString(), "orders" to total.orders)

    /** .NET runs the calls in order, each in a session and a commit of its own. */
    private fun dotnetCalls(vararg calls: Map<String, Any?>): List<JsonNode> =
        DotnetHarness.run("document-calls", shape, schema, json.writeValueAsString(mapOf("calls" to calls.toList())))["calls"].items()

    private fun dotnetReads(coupon: InteropCouponCode, day: LocalDate): Pair<JsonNode, JsonNode> {
        val read = DotnetHarness.run("read-calls", shape, schema, json.writeValueAsString(mapOf(
            "coupons" to listOf(coupon.value.toString()), "days" to listOf(day.toString()))))
        return read["coupons"][0] to read["days"][0]
    }

    private fun errors(calls: List<JsonNode>): List<String?> = calls.map { it["error"]?.asString() }

    /** The `data` column of one row as jsonb text, and its id column as text. */
    private fun row(table: String, id: Any): Pair<String, String>? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select data::text, id::text from ").appendIdentifier(DbObjectName(schema, table)).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getString(2) else null }
        }
    }

    private fun idColumnType(table: String): String = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = 'id'").use { ps ->
            ps.setString(1, schema); ps.setString(2, table)
            ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }

    private fun newCoupon(description: String, percentOff: Int) = InteropCoupon(InteropCouponCode(UUID.randomUUID()), description, percentOff)

    /** A day no other test of this class uses: the table is shared by the class. */
    private fun newDay(): LocalDate = LocalDate.of(2026, 1, 1).plusDays(days++.toLong())
    private var days = 0

    // ---------------------------------------------------------------- the JVM writes, .NET reads

    @Test
    fun `dotnet reads what the JVM inserted, updated and deleted, by a strong-typed id and by a day`() {
        val coupon = newCoupon("ten off", 10)
        val total = InteropDailyTotal(newDay(), 3)

        store.lightweightSession().use { it.insert(coupon, total); it.saveChanges() }
        var (readCoupon, readDay) = dotnetReads(coupon.id, total.id)
        assertNull(readCoupon["error"]) { readCoupon.toString() }
        assertNull(readDay["error"]) { readDay.toString() }
        assertTrue(readCoupon["found"].asBoolean() && readCoupon["exists"].asBoolean()) { readCoupon.toString() }
        assertEquals("ten off", readCoupon["description"].asString())
        assertEquals(coupon.id.value.toString(), readCoupon["wrappedId"].asString(), ".NET read the wrapped Guid out of the JVM's `data`")
        assertTrue(readDay["found"].asBoolean() && readDay["exists"].asBoolean()) { readDay.toString() }
        assertEquals(3, readDay["orders"].asInt())
        assertEquals(total.id.toString(), readDay["day"].asString())

        store.lightweightSession().use { it.update(coupon.copy(percentOff = 15), total.copy(orders = 4)); it.saveChanges() }
        dotnetReads(coupon.id, total.id).let { (c, d) ->
            assertEquals(15, c["percentOff"].asInt())
            assertEquals(4, d["orders"].asInt())
        }

        store.lightweightSession().use { it.delete(coupon); it.delete(InteropDailyTotal::class.java, total.id); it.saveChanges() }
        dotnetReads(coupon.id, total.id).let { (c, d) ->
            assertFalse(c["found"].asBoolean() || c["exists"].asBoolean()) { c.toString() }
            assertFalse(d["found"].asBoolean() || d["exists"].asBoolean()) { d.toString() }
        }
        Results.line("interop-documents", "- the public calls, JVM to .NET: .NET Marten ${DotnetHarness.martenVersion} loaded, by a strong-typed id and by a day, " +
            "what the JVM's `insert` and `update` wrote, and found nothing after the JVM's `delete`.")
    }

    // ---------------------------------------------------------------- .NET writes, the JVM reads

    @Test
    fun `the JVM reads what dotnet inserted, updated and deleted, by a strong-typed id and by a day`() {
        val coupon = newCoupon("from dotnet", 20)
        val total = InteropDailyTotal(newDay(), 5)

        assertEquals(listOf(null, null), errors(dotnetCalls(call("insert", coupon), call("insert", total))))
        store.querySession().use { session ->
            assertEquals(coupon, session.load(InteropCoupon::class.java, coupon.id))
            assertEquals(total, session.load(InteropDailyTotal::class.java, total.id))
            assertTrue(session.checkExists(InteropCoupon::class.java, coupon.id))
            assertEquals(listOf(total), session.loadMany(InteropDailyTotal::class.java, listOf(total.id, LocalDate.of(1999, 1, 1))))
        }

        assertEquals(listOf(null, null), errors(dotnetCalls(call("update", coupon.copy(percentOff = 25)), call("update", total.copy(orders = 6)))))
        store.querySession().use { session ->
            assertEquals(25, session.load(InteropCoupon::class.java, coupon.id)!!.percentOff)
            assertEquals(6, session.load(InteropDailyTotal::class.java, total.id)!!.orders)
        }

        assertEquals(listOf(null, null), errors(dotnetCalls(call("delete", coupon), call("delete-by-id", total))))
        store.querySession().use { session ->
            assertNull(session.load(InteropCoupon::class.java, coupon.id))
            assertFalse(session.checkExists(InteropDailyTotal::class.java, total.id))
        }
        Results.line("interop-documents", "- the public calls, .NET to JVM: the JVM loaded, by a strong-typed id and by a day, what .NET's `Insert` and `Update` " +
            "wrote, and found nothing after .NET's `Delete`.")
    }

    // ---------------------------------------------------------------- the refusals are the same

    @Test
    fun `an insert of a stored id and an update of a missing one are refused on both sides`() {
        val jvmCoupon = newCoupon("the JVM's", 1)
        val dotnetDay = InteropDailyTotal(newDay(), 1)
        store.lightweightSession().use { it.insert(jvmCoupon); it.saveChanges() }
        assertEquals(listOf<String?>(null), errors(dotnetCalls(call("insert", dotnetDay))))

        // each side inserts what the other stored
        val refusedByDotnet = dotnetCalls(call("insert", jvmCoupon.copy(description = "overwritten?")))
        assertEquals(listOf("JasperFx.DocumentAlreadyExistsException"), errors(refusedByDotnet)) { refusedByDotnet.toString() }
        assertThrows(DocumentAlreadyExistsException::class.java) {
            store.lightweightSession().use { it.insert(dotnetDay.copy(orders = 99)); it.saveChanges() }
        }
        store.querySession().use { session ->
            assertEquals(jvmCoupon, session.load(InteropCoupon::class.java, jvmCoupon.id), "the refused insert changed nothing")
            assertEquals(dotnetDay, session.load(InteropDailyTotal::class.java, dotnetDay.id))
        }

        // and each side updates what nobody stored
        val missingByDotnet = dotnetCalls(call("update", newCoupon("nobody's", 0)), call("update", InteropDailyTotal(newDay(), 0)))
        assertEquals(List(2) { "Marten.Exceptions.NonExistentDocumentException" }, errors(missingByDotnet)) { missingByDotnet.toString() }
        assertThrows(NonExistentDocumentException::class.java) {
            store.lightweightSession().use { it.update(newCoupon("nobody's", 0)); it.saveChanges() }
        }
        assertThrows(NonExistentDocumentException::class.java) {
            store.lightweightSession().use { it.update(InteropDailyTotal(newDay(), 0)); it.saveChanges() }
        }
        Results.line("interop-documents", "- the refusals: an insert of an id the other side stored is `DocumentAlreadyExistsException` on both sides, and an " +
            "update of an id nobody stored is `NonExistentDocumentException` on both.")
    }

    // ---------------------------------------------------------------- the same row whoever writes it

    @Test
    fun `the row is the same whichever side stored the document`() {
        val coupon = newCoupon("same bytes", 30)
        val total = InteropDailyTotal(newDay(), 8)

        store.lightweightSession().use { it.store(coupon, total); it.saveChanges() }
        val jvmCoupon = row("mt_doc_interopcoupon", coupon.id.value)!!.first
        val (jvmDay, dayId) = row("mt_doc_interopdailytotal", total.id)!!
        assertEquals(total.id.toString(), dayId, "the id column holds the day")

        assertEquals(listOf(null, null), errors(dotnetCalls(call("store", coupon), call("store", total))))
        assertEquals(jvmCoupon, row("mt_doc_interopcoupon", coupon.id.value)!!.first, ".NET's upsert left the `data` the JVM had written")
        assertEquals(jvmDay, row("mt_doc_interopdailytotal", total.id)!!.first)
        assertEquals("""{"Id": {"Value": "${coupon.id.value}"}, "PercentOff": 30, "Description": "same bytes"}""", jvmCoupon)
        assertEquals("""{"Id": "${total.id}", "Orders": 8}""", jvmDay)
        Results.line("interop-documents", "- the same row: the `data` column of a coupon and of a daily total is equal, as jsonb text, whether the JVM's `store` " +
            "or .NET's `Store` wrote it.")
    }

    @Test
    fun `the tables dotnet created for the two id kinds are the ones the JVM store maps`() {
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals("uuid", idColumnType("mt_doc_interopcoupon"), "a strong-typed id's column is the wrapped type's")
        assertEquals("date", idColumnType("mt_doc_interopdailytotal"))
    }
}
