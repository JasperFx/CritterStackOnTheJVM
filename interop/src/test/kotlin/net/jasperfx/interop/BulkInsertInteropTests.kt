package net.jasperfx.interop

import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Bulk insert through `COPY` both ways against released .NET Marten (#40), in one schema that .NET created: each of
 * the four modes on a plain table (`InteropPatched`), a conjoined-tenancy table with a string id (`InteropNote`), a
 * hierarchy (`InteropVehicle`) and a soft-deleted type (`InteropArchive`); overwrite-if-the-version-matches on a Guid
 * version (`InteropContract`) and on an `int` revision (`InteropMeter`), each side at the version the other wrote;
 * the columns of a row whichever side copied it; and numeric ids from the one `mt_hilo` row, in a schema of their own.
 *
 * Three tests pin what Marten 10.7.0's own bulk insert does where the JVM's differs or where the source left a
 * question (`docs/marten/BULK_INSERT.md`, "Measured against Marten"): an unassigned Guid id in the modes that go
 * through the temporary table, the revision of a row it overwrites, and a mixed list with two classes of one
 * hierarchy.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BulkInsertInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_bulk_insert")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json
    private val nil = UUID(0L, 0L)

    @BeforeAll
    fun dotnetCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    // ---------------------------------------------------------------- the two sides

    private fun dotnetName(mode: BulkInsertMode): String = when (mode) {
        BulkInsertMode.INSERTS_ONLY -> "InsertsOnly"
        BulkInsertMode.IGNORE_DUPLICATES -> "IgnoreDuplicates"
        BulkInsertMode.OVERWRITE_EXISTING -> "OverwriteExisting"
        BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES -> "OverwriteIfVersionMatches"
    }

    /** One document for .NET: no id leaves the type's empty id. */
    private fun doc(id: Any?, text: String, number: Int = 0, version: Any? = null, kind: String? = null, correlationId: String? = null): Map<String, Any?> {
        val d = LinkedHashMap<String, Any?>()
        if (id != null) d["id"] = id.toString()
        d["text"] = text
        d["number"] = number
        if (version != null) d["version"] = version.toString()
        if (kind != null) d["kind"] = kind
        if (correlationId != null) d["correlationId"] = correlationId
        return d
    }

    private fun bulk(kind: String, mode: BulkInsertMode, documents: List<Map<String, Any?>>, tenant: String? = null, batchSize: Int? = null): Map<String, Any?> =
        mapOf("kind" to kind, "mode" to dotnetName(mode), "tenant" to tenant, "batchSize" to batchSize, "documents" to documents)

    private fun reads(kind: String, id: Any, tenant: String? = null): Map<String, Any?> = mapOf("kind" to kind, "id" to id.toString(), "tenant" to tenant)

    /** One .NET run, one store: the bulk inserts in order, then the reads. */
    private fun dotnet(calls: List<Map<String, Any?>>, read: List<Map<String, Any?>> = emptyList(), shape: String = this.shape, schema: String = this.schema): JsonNode =
        DotnetHarness.run("bulk-calls", shape, schema, json.writeValueAsString(mapOf("calls" to calls, "read" to read)))

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    private fun scalar(sql: SqlText, vararg parameters: Any?): Any? = TestDataSource().connection.use { conn ->
        conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText in a test from identifiers and literals; values are bound
            Db.bind(conn, ps, parameters)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
        }
    }

    private fun table(name: String) = DbObjectName(schema, name)

    /** The row with [id] as JSON without the columns that differ between any two writes, or between the two runtimes. */
    private fun row(tableName: String, id: Any): String? = scalar(
        SqlText().append("select (to_jsonb(d) - 'id' - 'data' - 'mt_version' - 'mt_last_modified' - 'mt_created_at' - 'mt_dotnet_type')::text from ")
            .appendIdentifier(table(tableName)).append(" as d where d.id = ?"), id) as String?

    /** The stored JSON without its id, as PostgreSQL writes a `jsonb`. */
    private fun data(tableName: String, id: Any): String? = scalar(
        SqlText().append("select (d.data - 'Id')::text from ").appendIdentifier(table(tableName)).append(" as d where d.id = ?"), id) as String?

    private fun column(tableName: String, column: String, id: Any): Any? = scalar(
        SqlText().append("select ").appendIdentifier(net.jasperfx.weasel.Identifier.of(column)).append(" from ").appendIdentifier(table(tableName))
            .append(" where id = ?"), id)

    /** A kind of table, with its document on both sides. Ids travel as text: a Guid's, or the string id itself. */
    private class Kind(
        val title: String,
        /** The kind .NET's call is made for, and reads by. */
        val name: String,
        /** The kind of each document when it is a sub-class of the call's. */
        val documentKind: String?,
        val table: String,
        val tenant: String?,
        val make: (String, String) -> Any,
        val textOf: (QuerySession, String) -> String?,
    ) {
        fun id(text: String): Any = if (name == "note") text else UUID.fromString(text)
    }

    private val kinds = listOf(
        Kind("a plain table", "patched", null, "mt_doc_interoppatched", null,
            { id, text -> InteropPatched(id = UUID.fromString(id), name = text) },
            { s, id -> s.load(InteropPatched::class.java, UUID.fromString(id))?.name }),
        Kind("a conjoined table with a string id", "note", null, "mt_doc_interopnote", "red",
            { id, text -> InteropNote(id, text) },
            { s, id -> s.load(InteropNote::class.java, id)?.text }),
        Kind("a hierarchy", "vehicle", "truck", "mt_doc_interopvehicle", null,
            { id, text -> InteropTruck().also { it.id = UUID.fromString(id); it.make = text; it.axles = 3 } },
            { s, id -> (s.load(InteropVehicle::class.java, UUID.fromString(id)) as InteropTruck?)?.make }),
        Kind("a soft-deleted type", "archive", null, "mt_doc_interoparchive", null,
            { id, text -> InteropArchive(UUID.fromString(id), text) },
            { s, id -> s.load(InteropArchive::class.java, UUID.fromString(id))?.title }),
    )

    private fun jvmBulk(kind: Kind, ids: List<String>, text: String, mode: BulkInsertMode, batchSize: Int = 3) {
        val documents = ids.map { kind.make(it, text) }
        if (kind.tenant == null) store.bulkInsert(documents, mode, batchSize) else store.bulkInsert(kind.tenant, documents, mode, batchSize)
    }

    private fun dotnetBulk(kind: Kind, ids: List<String>, text: String, mode: BulkInsertMode, read: List<String>): JsonNode =
        dotnet(listOf(bulk(kind.name, mode, ids.map { doc(it, text, 3, kind = kind.documentKind) }, kind.tenant, 3)), read.map { reads(kind.name, it, kind.tenant) })

    private fun jvmText(kind: Kind, id: String): String? =
        (if (kind.tenant == null) store.querySession() else store.querySession(kind.tenant)).use { kind.textOf(it, id) }

    // ---------------------------------------------------------------- the four modes, both ways

    @ParameterizedTest
    @EnumSource(BulkInsertMode::class)
    fun `documents bulk-inserted by either side load on the other, and a stored id is treated by the mode's rule on both`(mode: BulkInsertMode) {
        val refusals = LinkedHashSet<String>()
        for (kind in kinds) {
            val what = "${kind.title}, $mode"
            val ids = List(8) { UUID.randomUUID().toString() }

            // the JVM copies four in the mode and .NET four, two COPYs each; then each side loads all eight
            jvmBulk(kind, ids.take(4), "jvm", mode)
            val first = dotnetBulk(kind, ids.drop(4), "net", mode, ids)
            assertNull(first["calls"][0]["error"]) { "$what: ${first["calls"][0]}" }
            for ((i, id) in ids.withIndex()) {
                val expected = if (i < 4) "jvm" else "net"
                assertEquals(expected, jvmText(kind, id), "$what: the JVM loads document $i")
                val read = first["documents"][i]
                assertTrue(read["found"].asBoolean()) { "$what: .NET loads document $i: $read" }
                assertEquals(expected, read.textOrNull("text"), "$what: .NET loads document $i")
                assertFalse(read["metadata"]["deleted"].asBoolean(), what)
                // Marten's metadata gives no tenant for a row of a table that has no tenant_id column
                assertEquals(kind.tenant, read["metadata"].textOrNull("tenantId"), what)
            }
            // the class .NET loads and the alias in mt_doc_type are the same whichever side copied the row
            assertEquals(first["documents"][4].textOrNull("type"), first["documents"][0].textOrNull("type"), what)
            assertEquals(first["documents"][4]["metadata"].textOrNull("documentType"), first["documents"][0]["metadata"].textOrNull("documentType"), what)

            // each side then copies over two of the other's documents, with one new one
            val newByJvm = UUID.randomUUID().toString()
            val newByNet = UUID.randomUUID().toString()
            val jvmFailure = runCatching { jvmBulk(kind, listOf(ids[4], ids[5], newByJvm), "jvm again", mode) }.exceptionOrNull()
            val second = dotnetBulk(kind, listOf(ids[0], ids[1], newByNet), "net again", mode, listOf(ids[0], ids[4], newByJvm, newByNet))
            val netCall = second["calls"][0]
            val netReads = second["documents"].items().map { if (it["found"].asBoolean()) it.textOrNull("text") else null }
            val jvmReads = listOf(ids[0], ids[4], newByJvm, newByNet).map { jvmText(kind, it) }
            assertEquals(jvmReads, netReads, "$what: both sides load the same")

            when (mode) {
                BulkInsertMode.INSERTS_ONLY -> {
                    assertTrue(jvmFailure is DocumentAlreadyExistsException) { "$what: $jvmFailure" }
                    assertEquals("23505", netCall.textOrNull("sqlState")) { "$what: $netCall" }
                    refusals += netCall["error"].asString()
                    // neither call wrote anything: its new document is not there either
                    assertEquals(listOf("jvm", "net", null, null), jvmReads, what)
                }
                BulkInsertMode.IGNORE_DUPLICATES, BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES -> {
                    // none of these four types has a version member, so there is no version to match
                    assertNull(jvmFailure) { "$what: $jvmFailure" }
                    assertNull(netCall["error"]) { "$what: $netCall" }
                    assertEquals(listOf("jvm", "net", "jvm again", "net again"), jvmReads, what)
                }
                BulkInsertMode.OVERWRITE_EXISTING -> {
                    assertNull(jvmFailure) { "$what: $jvmFailure" }
                    assertNull(netCall["error"]) { "$what: $netCall" }
                    assertEquals(listOf("net again", "jvm again", "jvm again", "net again"), jvmReads, what)
                }
            }
        }
        Results.line("interop-documents", "- bulk insert, `$mode` (#40): on a plain table, a conjoined one with a string id, a hierarchy and a soft-deleted type, " +
            "documents copied by the JVM loaded in .NET Marten ${DotnetHarness.martenVersion} and the other way, and a copy over the other side's documents left the " +
            "same documents whichever side made it" + (if (refusals.isEmpty()) "." else "; .NET refuses a stored id with ${refusals.joinToString(" / ")} over SQLSTATE 23505."))
    }

    // ---------------------------------------------------------------- the row

    @Test
    fun `a row copied by the JVM has the columns of one copied by dotnet`() {
        for (kind in kinds) {
            val byJvm = UUID.randomUUID().toString()
            val byNet = UUID.randomUUID().toString()
            jvmBulk(kind, listOf(byJvm), "same", BulkInsertMode.INSERTS_ONLY)
            // the JVM's truck has three axles, and so has .NET's (number = 3)
            assertNull(dotnetBulk(kind, listOf(byNet), "same", BulkInsertMode.INSERTS_ONLY, emptyList())["calls"][0]["error"])

            assertEquals(row(kind.table, kind.id(byNet)), row(kind.table, kind.id(byJvm)), kind.title)
            if (kind.name != "patched") assertEquals(data(kind.table, kind.id(byNet)), data(kind.table, kind.id(byJvm)), kind.title)
            assertNotNull(column(kind.table, "mt_last_modified", kind.id(byJvm)))
        }

        // the columns a session fills, and the two times: the JVM's audit against .NET's
        val jvmAudit = InteropAudit(UUID.randomUUID(), "same", "carried by the document")
        store.bulkInsert(listOf(jvmAudit), BulkInsertMode.OVERWRITE_EXISTING)
        val netAudit = UUID.randomUUID()
        val answer = dotnet(listOf(bulk("audit", BulkInsertMode.OVERWRITE_EXISTING, listOf(doc(netAudit, "same", correlationId = "carried by the document")))),
            listOf(reads("audit", jvmAudit.id), reads("audit", netAudit)))
        assertNull(answer["calls"][0]["error"]) { answer["calls"][0].toString() }
        assertEquals(row("mt_doc_interopaudit", netAudit), row("mt_doc_interopaudit", jvmAudit.id))
        assertNull(column("mt_doc_interopaudit", "correlation_id", jvmAudit.id))
        assertNull(column("mt_doc_interopaudit", "headers", jvmAudit.id))
        assertNotNull(column("mt_doc_interopaudit", "mt_created_at", jvmAudit.id))
        // .NET reads the JVM's row as it reads its own
        assertEquals(answer["documents"][1]["metadata"].textOrNull("correlationId"), answer["documents"][0]["metadata"].textOrNull("correlationId"))
        assertEquals(answer["documents"][1]["metadata"].textOrNull("lastModifiedBy"), answer["documents"][0]["metadata"].textOrNull("lastModifiedBy"))

        // Measured: what each side leaves in the JSON for a member a session would have filled
        val jvmJson = scalar(SqlText().append("select data ->> 'CorrelationId' from ").appendIdentifier(table("mt_doc_interopaudit")).append(" where id = ?"), jvmAudit.id)
        val netJson = scalar(SqlText().append("select data ->> 'CorrelationId' from ").appendIdentifier(table("mt_doc_interopaudit")).append(" where id = ?"), netAudit)
        assertNull(jvmJson, "the JVM empties the member before it serializes, as store does")
        Results.line("interop-documents", "- bulk insert, the row (#40): a row copied by the JVM and one copied by .NET Marten ${DotnetHarness.martenVersion} have the " +
            "same columns apart from the id, the version, the two times and `mt_dotnet_type`, on six tables; the stored JSON is the same on five. A document that " +
            "carries a correlation id in its member: both leave the `correlation_id` column null; the JSON holds " +
            (if (jvmJson == null) "null" else "`$jvmJson`") + " from the JVM (the rule of `store`) and " + (if (netJson == null) "null" else "`$netJson`") + " from .NET.")
    }

    @Test
    fun `an overwrite by either side brings back a document the other side soft-deleted`() {
        val byNet = UUID.randomUUID()
        val byJvm = UUID.randomUUID()
        store.bulkInsert(listOf(InteropArchive(byNet, "first"), InteropArchive(byJvm, "first")))
        store.lightweightSession().use { it.delete(InteropArchive::class.java, byNet); it.delete(InteropArchive::class.java, byJvm); it.saveChanges() }
        assertEquals(true, column("mt_doc_interoparchive", "mt_deleted", byNet))

        store.bulkInsert(listOf(InteropArchive(byJvm, "back by the JVM")), BulkInsertMode.OVERWRITE_EXISTING)
        val answer = dotnet(listOf(bulk("archive", BulkInsertMode.OVERWRITE_EXISTING, listOf(doc(byNet, "back by .NET")))), listOf(reads("archive", byNet), reads("archive", byJvm)))

        assertNull(answer["calls"][0]["error"]) { answer["calls"][0].toString() }
        for (id in listOf(byNet, byJvm)) {
            assertEquals(false, column("mt_doc_interoparchive", "mt_deleted", id))
            assertNull(column("mt_doc_interoparchive", "mt_deleted_at", id))
        }
        assertEquals(listOf("back by .NET", "back by the JVM"), answer["documents"].items().map { it.textOrNull("text") })
        assertEquals(listOf(false, false), answer["documents"].items().map { it["metadata"]["deleted"].asBoolean() })
    }

    // ---------------------------------------------------------------- overwrite if the version matches

    @Test
    fun `overwrite if the version matches works at the Guid version the other side wrote`() {
        val matched = InteropContract(UUID.randomUUID(), "jvm")
        val stale = InteropContract(UUID.randomUUID(), "jvm")
        store.bulkInsert(listOf(matched, stale))
        assertNotEquals(nil, matched.version, "the bulk insert wrote the version onto the member")
        val created = UUID.randomUUID()

        // .NET at the JVM's version, at another, and a new document
        val net = dotnet(listOf(bulk("contract", BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES, listOf(
            doc(matched.id, "net matched", version = matched.version), doc(stale.id, "net stale", version = UUID.randomUUID()), doc(created, "net new")))),
            listOf(reads("contract", matched.id), reads("contract", stale.id), reads("contract", created)))
        assertNull(net["calls"][0]["error"]) { net["calls"][0].toString() }
        assertEquals(listOf("net matched", "jvm", "net new"), net["documents"].items().map { it.textOrNull("text") })
        val netVersion = UUID.fromString(net["documents"][0]["metadata"].textOrNull("version"))
        assertNotEquals(matched.version, netVersion)
        assertEquals(stale.version.toString(), net["documents"][1]["metadata"].textOrNull("version"), "a stale document leaves the stored version alone")

        // the JVM reads .NET's version, and copies at it; a stale one is skipped without an error
        val loaded = store.querySession().use { it.load(InteropContract::class.java, matched.id)!! }
        assertEquals("net matched", loaded.terms)
        assertEquals(netVersion, loaded.version)
        store.bulkInsert(listOf(InteropContract(matched.id, "jvm matched", netVersion), InteropContract(stale.id, "jvm stale", UUID.randomUUID())),
            BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)
        val after = dotnet(emptyList(), listOf(reads("contract", matched.id), reads("contract", stale.id)))
        assertEquals(listOf("jvm matched", "jvm"), after["documents"].items().map { it.textOrNull("text") })
        assertNotEquals(netVersion.toString(), after["documents"][0]["metadata"].textOrNull("version"))
        Results.line("interop-documents", "- bulk insert, overwrite if the version matches (#40): .NET Marten ${DotnetHarness.martenVersion} overwrote a document the JVM " +
            "copied at the Guid version the JVM wrote and skipped one at another version, without an error; the JVM did the same at .NET's version.")
    }

    @Test
    fun `overwrite if the version matches works at the revision the other side wrote, and every copied row is revision 1`() {
        val matched = UUID.randomUUID()
        val stale = UUID.randomUUID()
        store.bulkInsert(listOf(InteropMeter(matched, 10), InteropMeter(stale, 10)))
        assertEquals(1, (column("mt_doc_interopmeter", "mt_version", matched) as Number).toInt())

        val net = dotnet(listOf(bulk("meter", BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES, listOf(doc(matched, "", 50, version = 1), doc(stale, "", 70, version = 7)))),
            listOf(reads("meter", matched), reads("meter", stale)))
        assertNull(net["calls"][0]["error"]) { net["calls"][0].toString() }
        assertEquals(listOf(50, 10), net["documents"].items().map { it["number"].asInt() })

        // Marten 10.7.0 gives a row it overwrites revision 1 again, whatever the stored revision was. The JVM does the same.
        fun toRevisionThree(id: UUID) = repeat(2) { store.lightweightSession().use { s -> s.store(InteropMeter(id, 20 + it)); s.saveChanges() } }
        toRevisionThree(matched)
        toRevisionThree(stale)
        assertEquals(3, (column("mt_doc_interopmeter", "mt_version", matched) as Number).toInt())
        val overwritten = dotnet(listOf(bulk("meter", BulkInsertMode.OVERWRITE_EXISTING, listOf(doc(matched, "", 99)))), listOf(reads("meter", matched)))
        assertNull(overwritten["calls"][0]["error"]) { overwritten["calls"][0].toString() }
        val netRevision = (column("mt_doc_interopmeter", "mt_version", matched) as Number).toInt()
        store.bulkInsert(listOf(InteropMeter(stale, 99)), BulkInsertMode.OVERWRITE_EXISTING)
        val jvmRevision = (column("mt_doc_interopmeter", "mt_version", stale) as Number).toInt()
        Results.line("interop-documents", "- bulk insert, revisions (#40): a document at revision 3 overwritten through a bulk insert in overwrite-existing mode is at " +
            "revision $netRevision after .NET Marten ${DotnetHarness.martenVersion} wrote it and at revision $jvmRevision after the JVM did; .NET then loads it with " +
            "`IRevisioned.Version` = ${overwritten["documents"][0].textOrNull("version")}.")
        assertEquals(1, netRevision, "Marten 10.7.0 writes revision 1 over a higher stored revision")
        assertEquals(netRevision, jvmRevision)
    }

    // ---------------------------------------------------------------- measured against Marten: ids, and a mixed list

    @Test
    fun `an unassigned Guid id - the JVM assigns one in every mode, and Marten only in inserts-only mode`() {
        val nilRow = SqlText().append("select count(*) from ").appendIdentifier(table("mt_doc_interopbare")).append(" where id = ?")
        val deleteNil = SqlText().append("delete from ").appendIdentifier(table("mt_doc_interopbare")).append(" where id = ? returning 1")
        val measured = ArrayList<String>()
        for (mode in BulkInsertMode.entries) {
            val jvm = InteropBare(text = "jvm, no id")
            store.bulkInsert(listOf(jvm), mode)
            assertNotEquals(nil, jvm.id, "$mode: the JVM assigns the id, as store does")
            assertEquals("jvm, no id", store.querySession().use { it.load(InteropBare::class.java, jvm.id)!!.text })
            assertEquals(0L, scalar(nilRow, nil), "$mode: the JVM stored no row under the empty id")

            val net = dotnet(listOf(bulk("bare", mode, listOf(doc(null, "net, no id")))))["calls"][0]
            val idAfter = net["documents"][0].textOrNull("id")
            val storedUnderNil = scalar(nilRow, nil) as Long
            measured += "`$mode`: " + (if (net["error"] != null && !net["error"].isNull) "refused (${net["error"].asString()})" else
                if (idAfter == nil.toString()) "id left empty, $storedUnderNil row stored under the empty id" else "id assigned")
            scalar(deleteNil, nil)
            if (mode == BulkInsertMode.INSERTS_ONLY) assertNotEquals(nil.toString(), idAfter, "Marten assigns the id in inserts-only mode: $net")
            else {
                assertEquals(nil.toString(), idAfter, "Marten 10.7.0 does not assign an id in $mode: $net")
                assertEquals(1L, storedUnderNil, "Marten 10.7.0 stores the document under the empty id in $mode: $net")
            }
        }
        Results.line("interop-documents", "- bulk insert, an unassigned Guid id (#40): the JVM assigns one in every mode. .NET Marten ${DotnetHarness.martenVersion}: " +
            measured.joinToString("; ") + ".")
    }

    @Test
    fun `a mixed list with two classes of one hierarchy - the JVM copies them as one table, Marten refuses the second in a temporary-table mode`() {
        val truck = InteropTruck().also { it.make = "jvm truck"; it.axles = 2 }
        val bus = InteropBus().also { it.make = "jvm bus"; it.seats = 40 }
        val patched = InteropPatched(name = "jvm patched")
        store.bulkInsert(listOf(truck, patched, bus), BulkInsertMode.IGNORE_DUPLICATES)
        val read = dotnet(emptyList(), listOf(reads("vehicle", truck.id), reads("vehicle", bus.id), reads("patched", patched.id)))["documents"]
        assertEquals(listOf("InteropTruck", "InteropBus", "InteropPatched"), read.items().map { it.textOrNull("type") })
        assertEquals(listOf(2, 40), read.items().take(2).map { it["number"].asInt() })

        val netTruck = UUID.randomUUID()
        val netBus = UUID.randomUUID()
        fun mixed(mode: BulkInsertMode) = dotnet(listOf(bulk("mixed", mode, listOf(doc(netTruck, "net truck", 2, kind = "truck"), doc(netBus, "net bus", 40, kind = "bus")))))["calls"][0]
        val temporary = mixed(BulkInsertMode.IGNORE_DUPLICATES)
        val storedAfterTemporary = listOf(netTruck, netBus).count { store.querySession().use { s -> s.load(InteropVehicle::class.java, it) } != null }
        val direct = mixed(BulkInsertMode.INSERTS_ONLY)
        assertNull(direct["error"]) { "inserts-only copies straight into the table, so two classes of one hierarchy go in: $direct" }
        assertTrue(store.querySession().use { it.load(InteropVehicle::class.java, netBus) } is InteropBus)
        // as one typed list of the hierarchy's own type, the temporary-table modes take both classes
        val typed = dotnet(listOf(bulk("vehicle", BulkInsertMode.IGNORE_DUPLICATES, listOf(doc(UUID.randomUUID(), "t", 2, kind = "truck"), doc(UUID.randomUUID(), "b", 40, kind = "bus")))))["calls"][0]
        assertNull(typed["error"]) { typed.toString() }

        Results.line("interop-documents", "- bulk insert, a mixed list with two classes of one hierarchy (#40): the JVM groups a mixed list by table and copied a truck, " +
            "a bus and a document of another type in ignore-duplicates mode. .NET Marten ${DotnetHarness.martenVersion}'s `BulkInsertDocumentsAsync` with a truck and a bus " +
            "in ignore-duplicates mode: " + (if (temporary["error"] == null || temporary["error"].isNull) "no error" else
                "${temporary["error"].asString()}, SQLSTATE ${temporary.textOrNull("sqlState")}") + ", $storedAfterTemporary of the 2 stored; in inserts-only mode it stores both.")
        assertEquals("42P07", temporary.textOrNull("sqlState"), "Marten 10.7.0 creates the hierarchy's temporary table once for each class: $temporary")
        assertEquals(0, storedAfterTemporary)
    }

    // ---------------------------------------------------------------- numeric ids, in a schema of their own

    @Test
    fun `documents bulk-inserted with no id by both sides draw their numbers from one sequence`() {
        val shape = InteropShapes.NUMERIC_IDS
        val schema = InteropShapes.schemaFor(shape, "_bulk_insert")
        DotnetHarness.run("create-schema", shape, schema)
        val store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())

        val first = List(4) { InteropCounter(name = "jvm $it") }
        store.bulkInsert(first, BulkInsertMode.IGNORE_DUPLICATES)
        val net = dotnet(listOf(bulk("counter", BulkInsertMode.INSERTS_ONLY, List(4) { doc(null, "net $it") })), shape = shape, schema = schema)["calls"][0]
        assertNull(net["error"]) { net.toString() }
        val netIds = net["documents"].items().map { it["id"].asString().toInt() }
        val second = List(4) { InteropCounter(name = "jvm again $it") }
        store.bulkInsert(second)

        val jvmIds = (first + second).map { it.id }
        assertTrue(jvmIds.all { it > 0 } && netIds.all { it > 0 }) { "jvm $jvmIds, .NET $netIds" }
        assertEquals(12, (jvmIds + netIds).distinct().size, "no id twice: jvm $jvmIds, .NET $netIds")
        val read = dotnet(emptyList(), jvmIds.map { reads("counter", it) }, shape, schema)["documents"]
        assertEquals((first + second).map { it.name }, read.items().map { it.textOrNull("text") })
        store.querySession().use { s -> for ((i, id) in netIds.withIndex()) assertEquals("net $i", s.load(InteropCounter::class.java, id)!!.name) }
        assertEquals("None", DotnetHarness.run("assert-schema", shape, schema)["difference"].asString())
        store.storage.assertDatabaseMatchesConfiguration()
        store.close()
        Results.line("interop-documents", "- bulk insert, numeric ids (#40): 8 documents the JVM copied with no id (in ignore-duplicates and in inserts-only mode) and 4 " +
            ".NET Marten ${DotnetHarness.martenVersion} copied got 12 different ids from the one `mt_hilo` row (the JVM $jvmIds, .NET $netIds), and each side loaded the other's.")
    }

    // ---------------------------------------------------------------- the schema

    @Test
    fun `after bulk inserts by both sides the schema is still the one both define`() {
        // a call of each mode by each side first, so the check holds whatever order the tests ran in
        for (mode in BulkInsertMode.entries) {
            store.bulkInsert(listOf(InteropPatched(name = "parity"), InteropArchive(title = "parity")), mode)
            assertNull(dotnet(listOf(bulk("patched", mode, listOf(doc(UUID.randomUUID(), "parity")))))["calls"][0]["error"])
        }
        assertEquals("None", DotnetHarness.run("assert-schema", shape, schema)["difference"].asString())
        store.storage.assertDatabaseMatchesConfiguration()
        Db.connect().use { conn ->
            val left = SchemaSnapshot.read(conn, schema).names.filter { it.contains("_temp") }
            assertEquals(emptyList<String>(), left, "no temporary table is left in the schema")
        }
    }
}
