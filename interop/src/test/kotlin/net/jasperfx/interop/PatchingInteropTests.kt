package net.jasperfx.interop

import net.jasperfx.documents.PatchExpression
import net.jasperfx.documents.RemoveAction
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.util.UUID

/**
 * Patching both ways against released .NET Marten (#39), in one schema that .NET created: each patch operation
 * applied by the JVM to a document Marten wrote and by Marten to a document the JVM wrote leaves the same JSON, and
 * both stores read the result; a patch by either side moves the same columns beside the JSON and reaches the same
 * rows (a tenant's, a live one's, a sub-class's).
 *
 * The .NET store is on its default casing, so the JVM twin carries `@JsonProperty` with the .NET names (#31): a JVM
 * path names the members as the class declares them (`part.size`) and reaches what .NET's member expression
 * (`x => x.Part.Size`) reaches. Each named patch is written twice, in the console's `PatchOf` and in [patchOf] here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PatchingInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_patching")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json

    @BeforeAll
    fun dotnetCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    /** The console's `InteropPatched.Seed`. */
    private fun seed(id: UUID, dottedKey: Boolean = false) = InteropPatched(
        id = id,
        name = "widget",
        alias = null,
        count = 6,
        total = 13L,
        ratio = 11.2,
        factor = 11.2f,
        price = BigDecimal("11.2"),
        part = InteropPatchedPart("P-1", 5),
        numbers = intArrayOf(1, 2, 3, 2),
        tags = arrayListOf("a", "b"),
        parts = arrayListOf(InteropPatchedPart("A-1", 1), InteropPatchedPart("A-2", 2)),
        scores = if (dottedKey) linkedMapOf("north.east" to 1) else linkedMapOf("north" to 6),
        partsByKey = linkedMapOf("first" to InteropPatchedPart("K-1", 1)),
    )

    private fun newPart() = InteropPatchedPart("N-1", 9, "new")

    /** The patches both sides apply, by the names of the console's `PatchOf`. */
    private val operations = listOf(
        "set", "set-deep", "set-object", "set-null", "set-list", "set-by-name", "set-by-name-and-parent", "set-below-null",
        "duplicate", "duplicate-to-many",
        "increment-int", "increment-int-by", "increment-long", "increment-double", "increment-float", "increment-decimal",
        "increment-dictionary", "increment-absent-key",
        "append", "append-object", "append-if-not-exists-present", "append-if-not-exists-absent",
        "append-key-value", "append-key-value-over-a-key", "append-key-value-if-not-exists-present", "append-key-value-if-not-exists-absent",
        "insert", "insert-at", "insert-past-the-end", "insert-object", "insert-if-not-exists-present", "insert-if-not-exists-absent",
        "remove", "remove-all", "remove-object", "remove-key",
        "rename", "rename-deep",
        "delete", "delete-deep", "delete-by-name", "delete-by-name-and-parent",
        "chain", "empty",
    )

    /** The operations that leave the seed as it is. */
    private val changesNothing = setOf(
        "append-if-not-exists-present", "append-key-value-if-not-exists-present", "insert-if-not-exists-present", "empty",
    )

    /** One named patch, as the console's `PatchOf` applies it with member expressions. */
    private fun patchOf(patch: PatchExpression<InteropPatched>, op: String) {
        when (op) {
            "set" -> patch.set("name", "renamed")
            "set-deep" -> patch.set("part.size", 10)
            "set-object" -> patch.set("part", newPart())
            "set-null" -> patch.set("part", null)
            "set-list" -> patch.set("tags", listOf("x", "y"))
            "set-by-name" -> patch.setByName("Legacy", 7)
            "set-by-name-and-parent" -> patch.setByName("Legacy", "part", "under the part")
            "duplicate" -> patch.duplicate("name", "alias")
            "duplicate-to-many" -> patch.duplicate("name", "alias", "part.note")
            "increment-int" -> patch.increment("count")
            "increment-int-by" -> patch.increment("count", 3)
            "increment-long" -> patch.increment("total", 5L)
            "increment-double" -> patch.increment("ratio", 2.4)
            "increment-float" -> patch.increment("factor", 2.4f)
            "increment-decimal" -> patch.increment("price", BigDecimal("2.4"))
            "increment-dictionary" -> patch.increment("scores.north", 2)
            "increment-absent-key" -> patch.increment("scores.south")
            "append" -> patch.append("numbers", 4)
            "append-object" -> patch.append("parts", newPart())
            "append-if-not-exists-present" -> patch.appendIfNotExists("numbers", 3)
            "append-if-not-exists-absent" -> patch.appendIfNotExists("numbers", 4)
            "append-key-value" -> patch.append("partsByKey", "second", newPart())
            "append-key-value-over-a-key" -> patch.append("partsByKey", "first", newPart())
            "append-key-value-if-not-exists-present" -> patch.appendIfNotExists("partsByKey", "first", newPart())
            "append-key-value-if-not-exists-absent" -> patch.appendIfNotExists("partsByKey", "second", newPart())
            "insert" -> patch.insert("tags", "c")
            "insert-at" -> patch.insert("tags", "c", 1)
            "insert-past-the-end" -> patch.insert("tags", "c", 99)
            "insert-object" -> patch.insert("parts", newPart(), 0)
            "insert-if-not-exists-present" -> patch.insertIfNotExists("tags", "a", 1)
            "insert-if-not-exists-absent" -> patch.insertIfNotExists("tags", "c", 1)
            "remove" -> patch.remove("numbers", 2)
            "remove-all" -> patch.remove("numbers", 2, RemoveAction.REMOVE_ALL)
            "remove-object" -> patch.remove("parts", InteropPatchedPart("A-1", 1))
            "remove-key" -> patch.remove("partsByKey", "first")
            "rename" -> patch.rename("Name", "alias")
            "rename-deep" -> patch.rename("Code", "part.note")
            "delete" -> patch.delete("alias")
            "delete-deep" -> patch.delete("part.note")
            "delete-by-name" -> patch.deleteByName("Name")
            "delete-by-name-and-parent" -> patch.deleteByName("Code", "part")
            "chain" -> patch.set("count", 10).increment("count", 10).append("tags", "z").delete("alias")
            "empty" -> {}
            "rename-absent" -> patch.rename("NeverStored", "alias")
            "duplicate-absent" -> patch.delete("alias").duplicate("alias", "name")
            "set-below-null" -> patch.set("part", null).set("part.size", 3)
            else -> throw IllegalArgumentException(op)
        }
    }

    private fun call(kind: String, op: String, id: Any, vararg more: Pair<String, Any?>): Map<String, Any?> =
        mapOf("kind" to kind, "op" to op, "id" to id.toString()) + more

    /** One .NET run: the calls in order, each in a session and a commit of its own, then the documents to read. */
    private fun dotnet(calls: List<Map<String, Any?>>, read: List<UUID> = emptyList()): JsonNode =
        DotnetHarness.run("patch-calls", shape, schema, json.writeValueAsString(mapOf("calls" to calls, "read" to read.map { it.toString() })))

    private fun dotnetDoes(vararg calls: Map<String, Any?>) {
        for (answer in dotnet(calls.toList())["calls"].items()) assertNull(answer["error"]) { answer.toString() }
    }

    private fun jvmPatches(id: UUID, op: String) {
        store.lightweightSession().use { session ->
            patchOf(session.patch(InteropPatched::class.java, id), op)
            session.saveChanges()
        }
    }

    /** Columns of one row as text, by id (and tenant, on a conjoined table). */
    private fun row(type: Class<*>, id: Any, columns: String, tenant: String? = null): List<String?>? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").append(columns).append(" from ").appendIdentifier(store.mappingFor(type).tableName).append(" where id = ?") // sql-gate: the column list is written in this file
        if (tenant != null) sql.append(" and tenant_id = ?")
        conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            if (tenant != null) ps.setString(2, tenant)
            ps.executeQuery().use { rs -> if (rs.next()) (1..rs.metaData.columnCount).map { rs.getString(it) } else null }
        }
    }

    /** The stored JSON of an `InteropPatched` without its id, as PostgreSQL writes a `jsonb`. */
    private fun stored(id: UUID): String = row(InteropPatched::class.java, id, "(data - 'Id')::text")!!.single()!!

    private fun withoutId(document: String): JsonNode = (json.readTree(document) as ObjectNode).also { it.remove("Id") }

    /** The document as the JVM store loads it and its serializer writes it again. */
    private fun jvmReads(id: UUID): JsonNode =
        withoutId(store.serializer.toJson(store.querySession().use { it.load(InteropPatched::class.java, id)!! }))

    // ---------------------------------------------------------------- every operation, both ways

    @Test
    fun `each patch applied by the JVM to a document Marten wrote and by Marten to a document the JVM wrote leaves the same JSON, and both read it`() {
        val martenWrote = operations.associateWith { UUID.randomUUID() }
        val jvmWrote = operations.associateWith { UUID.randomUUID() }

        // each side stores its documents, and the two start from the same JSON
        dotnetDoes(*martenWrote.values.map { call("patched", "seed", it) }.toTypedArray())
        store.lightweightSession().use { session ->
            for (id in jvmWrote.values) session.store(seed(id))
            session.saveChanges()
        }
        val start = stored(jvmWrote.getValue("set"))
        for (op in operations) {
            assertEquals(start, stored(martenWrote.getValue(op)), "what Marten stored")
            assertEquals(start, stored(jvmWrote.getValue(op)), "what the JVM stored")
        }

        // the JVM patches what Marten wrote; Marten patches what the JVM wrote, and loads all of them
        for (op in operations) jvmPatches(martenWrote.getValue(op), op)
        val answer = dotnet(jvmWrote.map { (op, id) -> call("patched", op, id) }, martenWrote.values + jvmWrote.values)
        for (done in answer["calls"].items()) assertNull(done["error"]) { done.toString() }
        val dotnetReads = answer["documents"]

        for (op in operations) {
            val byJvm = martenWrote.getValue(op)
            val byMarten = jvmWrote.getValue(op)

            assertEquals(stored(byMarten), stored(byJvm), "$op: the JSON the JVM's patch left, against the JSON Marten's left")
            if (op in changesNothing) assertEquals(start, stored(byJvm), "$op changes nothing")
            else assertNotEquals(start, stored(byJvm), "$op changed the document")

            // both stores read both documents, and read the same
            val dotnetReadsJvms = withoutId(dotnetReads[byJvm.toString()].asString())
            val dotnetReadsMartens = withoutId(dotnetReads[byMarten.toString()].asString())
            assertEquals(dotnetReadsMartens, dotnetReadsJvms, "$op: .NET's load of each")
            assertEquals(jvmReads(byMarten), jvmReads(byJvm), "$op: the JVM's load of each")
            assertEquals(dotnetReadsJvms, jvmReads(byJvm), "$op: the JVM's load against .NET's")
        }

        Results.line("interop-documents", "- patching (#39): ${operations.size} patches (set, duplicate, increment of each numeric kind, append, " +
            "insert, remove, rename, delete, by path and by stored name, a chain and an empty patch) applied by the JVM to a document .NET Marten " +
            "${DotnetHarness.martenVersion} wrote and by Marten to a document the JVM wrote left the same `data` each, and each store loaded " +
            "both documents as the other did (PostgreSQL ${postgresMajor()})")
    }

    // ---------------------------------------------------------------- the columns beside the JSON

    @Test
    fun `a patch by either side writes the session's tracking values, a new version and the time, and leaves the headers and the creation time`() {
        val byJvm = UUID.randomUUID()
        val byMarten = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.correlationId = "first-correlation"
            session.causationId = "first-causation"
            session.lastModifiedBy = "ada"
            session.setHeader("source", "import")
            session.store(InteropAudit(byJvm, "one"), InteropAudit(byMarten, "one"))
            session.saveChanges()
        }
        val columns = "correlation_id, causation_id, last_modified_by, headers::text, mt_created_at::text, mt_dotnet_type, mt_version::text, mt_last_modified::text, data ->> 'Text'"
        val before = listOf(byJvm, byMarten).associateWith { row(InteropAudit::class.java, it, columns)!! }

        store.lightweightSession().use { session ->
            session.correlationId = "second-correlation"
            session.causationId = "second-causation"
            session.lastModifiedBy = "grace"
            session.setHeader("source", "patch")
            session.patch(InteropAudit::class.java, byJvm).set("text", "two")
            session.saveChanges()
        }
        dotnetDoes(call("audit", "two", byMarten, "correlationId" to "second-correlation", "causationId" to "second-causation",
            "user" to "grace", "headerKey" to "source", "headerValue" to "patch"))

        for (id in listOf(byJvm, byMarten)) {
            val was = before.getValue(id)
            val now = row(InteropAudit::class.java, id, columns)!!
            assertEquals(listOf("second-correlation", "second-causation", "grace"), now.subList(0, 3), "the patching session's values")
            assertEquals(was.subList(3, 6), now.subList(3, 6), "the headers, the creation time and the stored class are the write's")
            assertNotEquals(was[6], now[6], "a new version")
            assertNotEquals(was[7], now[7], "a new modification time")
            assertEquals("two", now[8])
        }
        Results.line("interop-documents", "- patching (#39): a patch by the JVM and a patch by .NET Marten ${DotnetHarness.martenVersion} each wrote " +
            "`correlation_id`, `causation_id`, `last_modified_by`, a new `mt_version` and `mt_last_modified`, and left `headers`, `mt_created_at` " +
            "and `mt_dotnet_type` as the write had them")
    }

    @Test
    fun `a patch by either side writes the next numeric revision and a new Guid version, and checks neither`() {
        val meter = UUID.randomUUID()
        val ledger = UUID.randomUUID()
        val contract = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.store(InteropMeter(meter, 100), InteropLedger(ledger, "ada", 100), InteropContract(contract, "first terms"))
            session.saveChanges()
        }
        assertEquals(listOf("1", "100"), row(InteropMeter::class.java, meter, "mt_version::text, data ->> 'Reading'"))
        val firstVersion = row(InteropContract::class.java, contract, "mt_version::text")!!.single()

        store.lightweightSession().use { session ->
            session.patch(InteropMeter::class.java, meter).increment("reading", 5)
            session.patch(InteropLedger::class.java, ledger).increment("balance", 5)
            session.patch(InteropContract::class.java, contract).set("terms", "the JVM's terms")
            session.saveChanges()
        }
        assertEquals(listOf("2", "105"), row(InteropMeter::class.java, meter, "mt_version::text, data ->> 'Reading'"))
        assertEquals(listOf("2", "105"), row(InteropLedger::class.java, ledger, "mt_version::text, data ->> 'Balance'"))
        val jvmVersion = row(InteropContract::class.java, contract, "mt_version::text")!!.single()
        assertNotEquals(firstVersion, jvmVersion)

        dotnetDoes(call("meter", "increment", meter), call("ledger", "increment", ledger), call("contract", "Marten's terms", contract))
        assertEquals(listOf("3", "110"), row(InteropMeter::class.java, meter, "mt_version::text, data ->> 'Reading'"))
        assertEquals(listOf("3", "110"), row(InteropLedger::class.java, ledger, "mt_version::text, data ->> 'Balance'"))
        val martenVersion = row(InteropContract::class.java, contract, "mt_version::text, data ->> 'Terms'")!!
        assertEquals("Marten's terms", martenVersion[1])
        assertNotEquals(jvmVersion, martenVersion[0])

        // each store reads the other's revision into its member
        assertEquals(3, store.querySession().use { it.load(InteropMeter::class.java, meter)!!.version })
        assertEquals(martenVersion[0], store.querySession().use { it.load(InteropContract::class.java, contract)!!.version.toString() })
    }

    // ---------------------------------------------------------------- the rows a patch reaches

    @Test
    fun `a patch by either side leaves a soft-deleted document alone, stays in its tenant and reaches only a document of the class it names`() {
        // soft delete: one live, one deleted
        val live = UUID.randomUUID()
        val deleted = UUID.randomUUID()
        store.lightweightSession().use { it.store(InteropArchive(live, "live"), InteropArchive(deleted, "deleted")); it.saveChanges() }
        store.lightweightSession().use { it.delete(InteropArchive::class.java, deleted); it.saveChanges() }
        val deletedRow = row(InteropArchive::class.java, deleted, "mt_version::text, data ->> 'Title'")

        store.lightweightSession().use { session ->
            session.patch(InteropArchive::class.java, live).set("title", "by the JVM")
            session.patch(InteropArchive::class.java, deleted).set("title", "by the JVM")
            session.saveChanges()
        }
        assertEquals("by the JVM", row(InteropArchive::class.java, live, "data ->> 'Title'")!!.single())
        assertEquals(deletedRow, row(InteropArchive::class.java, deleted, "mt_version::text, data ->> 'Title'"))
        dotnetDoes(call("archive", "by Marten", live), call("archive", "by Marten", deleted))
        assertEquals("by Marten", row(InteropArchive::class.java, live, "data ->> 'Title'")!!.single())
        assertEquals(deletedRow, row(InteropArchive::class.java, deleted, "mt_version::text, data ->> 'Title'"))

        // conjoined tenancy: the same id under two tenants
        val note = "note-" + UUID.randomUUID()
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { it.store(InteropNote(note, tenant)); it.saveChanges() }
        store.lightweightSession("red").use { it.patch(InteropNote::class.java, note).set("text", "by the JVM"); it.saveChanges() }
        assertEquals("by the JVM", row(InteropNote::class.java, note, "data ->> 'Text'", "red")!!.single())
        assertEquals("blue", row(InteropNote::class.java, note, "data ->> 'Text'", "blue")!!.single())
        dotnetDoes(call("note", "by Marten", note, "tenant" to "blue"))
        assertEquals("by the JVM", row(InteropNote::class.java, note, "data ->> 'Text'", "red")!!.single())
        assertEquals("by Marten", row(InteropNote::class.java, note, "data ->> 'Text'", "blue")!!.single())

        // a hierarchy: a truck and a bus in one table
        val truck = InteropTruck().also { it.id = UUID.randomUUID(); it.make = "Volvo"; it.axles = 2 }
        val bus = InteropBus().also { it.id = UUID.randomUUID(); it.make = "MAN"; it.seats = 40 }
        store.lightweightSession().use { it.store(truck, bus); it.saveChanges() }
        val busRow = row(InteropVehicle::class.java, bus.id, "mt_version::text, data::text")

        // the bus's id through the truck's class reaches nothing, from either side
        store.lightweightSession().use { session ->
            session.patch(InteropTruck::class.java, bus.id).set("make", "wrong")
            session.patch(InteropTruck::class.java, truck.id).increment("axles")
            session.saveChanges()
        }
        dotnetDoes(call("truck", "increment", bus.id), call("truck", "increment", truck.id))
        assertEquals(busRow, row(InteropVehicle::class.java, bus.id, "mt_version::text, data::text"))
        assertEquals(listOf("4", "interop_truck"), row(InteropVehicle::class.java, truck.id, "data ->> 'Axles', mt_doc_type"))

        // through the root's class a patch reaches every class
        store.lightweightSession().use { it.patch(InteropVehicle::class.java, bus.id).set("make", "by the JVM"); it.saveChanges() }
        assertEquals("by the JVM", row(InteropVehicle::class.java, bus.id, "data ->> 'Make'")!!.single())
        dotnetDoes(call("vehicle", "by Marten", bus.id))
        assertEquals(listOf("by Marten", "40", "interop_bus"), row(InteropVehicle::class.java, bus.id, "data ->> 'Make', data ->> 'Seats', mt_doc_type"))
    }

    // ---------------------------------------------------------------- measured: where a patch goes wrong

    @Test
    fun `renaming or duplicating a member the document does not hold fails the save on both sides`() {
        for ((op, function) in listOf("rename-absent" to "mt_jsonb_move", "duplicate-absent" to "mt_jsonb_copy")) {
            val byJvm = UUID.randomUUID()
            val byMarten = UUID.randomUUID()
            store.lightweightSession().use { it.store(seed(byJvm), seed(byMarten)); it.saveChanges() }
            val start = stored(byJvm)

            val jvmFailure = assertThrows(Exception::class.java) { jvmPatches(byJvm, op) }
            val martenAnswer = dotnet(listOf(call("patched", op, byMarten)))["calls"].items().single()

            assertNotNull(martenAnswer["error"]) { "Marten did not refuse $op: $martenAnswer" }
            assertTrue(martenAnswer["message"].asString().contains("23502"), martenAnswer.toString())
            assertTrue(jvmFailure.message!!.contains("null value in column \"data\""), jvmFailure.message)
            assertEquals(start, stored(byJvm))
            assertEquals(start, stored(byMarten))
            Results.line("interop-documents", "- patching (#39): `$op`, a ${op.substringBefore('-')} whose source the stored document does not hold, " +
                "fails the save in .NET Marten ${DotnetHarness.martenVersion} (${martenAnswer["error"].asString()}, SQLSTATE 23502: `$function` " +
                "answers null and `data` is not null) and in the JVM store alike; the document is unchanged")
        }
    }

    @Test
    fun `a dictionary key that holds a dot is refused by the JVM and silently missed by Marten`() {
        val id = UUID.randomUUID()
        dotnetDoes(call("patched", "seed-dotted", id))
        val start = stored(id)
        assertEquals("""{"north.east": 1}""", row(InteropPatched::class.java, id, "(data -> 'Scores')::text")!!.single())

        // Marten: x => x.Scores["north.east"] becomes the path Scores.north.east, which names nothing in the document
        val answer = dotnet(listOf(call("patched", "increment-dotted-key", id)))["calls"].items().single()
        val martenFailed = answer["error"] != null
        val after = stored(id)

        // the JVM: the path is refused when the action is added
        val refused = assertThrows(IllegalArgumentException::class.java) {
            store.lightweightSession().use { it.patch(InteropPatched::class.java, id).increment("scores.north.east") }
        }
        assertTrue(refused.message!!.contains("a key that holds a '.' cannot be named in a path"), refused.message)

        Results.line("interop-documents", "- patching (#39): `Increment(x => x.Scores[\"north.east\"])` in .NET Marten ${DotnetHarness.martenVersion}: " +
            (if (martenFailed) "refused with ${answer["error"].asString()}" else "no error") +
            (if (after == start) ", and the document is unchanged (the entry `north.east` still holds 1)" else ", and the document became $after") +
            "; the JVM refuses the path when the action is added")
        assertEquals(false, martenFailed, answer.toString())
        assertEquals(start, after, "Marten's patch reached nothing")
    }
}
