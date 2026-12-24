package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Documents both ways (#34), on the store's own document storage and released .NET Marten, in one schema that .NET
 * created: the default mapping (`InteropUser`), numeric revisions (`InteropLedger`), conjoined tenancy with a string
 * id (`InteropNote`), and both at once (`InteropTenantLedger`).
 *
 * The .NET store is on its default casing, so the JVM twins carry `@JsonProperty` with the .NET names (#31).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DocumentInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_documents")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json

    @BeforeAll
    fun dotnetCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    private fun dotnetReads(ledgers: List<UUID> = emptyList(), notes: List<Pair<String, String>> = emptyList(), tenantLedgers: List<Pair<String, UUID>> = emptyList()): JsonNode =
        DotnetHarness.run("read-documents", shape, schema, json.writeValueAsString(mapOf(
            "ledgers" to ledgers.map { it.toString() },
            "notes" to notes.map { mapOf("tenant" to it.first, "id" to it.second) },
            "tenantLedgers" to tenantLedgers.map { mapOf("tenant" to it.first, "id" to it.second.toString()) },
        )))

    private fun dotnetWrites(ledgers: List<InteropLedger> = emptyList(), notes: List<Pair<String, InteropNote>> = emptyList(), tenantLedgers: List<Pair<String, InteropTenantLedger>> = emptyList()): JsonNode =
        DotnetHarness.run("write-documents", shape, schema, json.writeValueAsString(mapOf(
            "ledgers" to ledgers.map { mapOf("id" to it.id.toString(), "owner" to it.owner, "balance" to it.balance) },
            "notes" to notes.map { mapOf("tenant" to it.first, "id" to it.second.id, "text" to it.second.text) },
            "tenantLedgers" to tenantLedgers.map { mapOf("tenant" to it.first, "id" to it.second.id.toString(), "owner" to it.second.owner, "balance" to it.second.balance) },
        )))

    private fun jvmStores(document: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use {
            it.store(document)
            it.saveChanges()
        }
    }

    // ---------------------------------------------------------------- the JVM writes, .NET reads

    @Test
    fun `dotnet loads a document the JVM stored with the default mapping`() {
        val user = FixtureData.user(UUID.randomUUID())
        jvmStores(user)

        val read = DotnetHarness.run("read", shape, schema, """{"streams":[],"users":["${user.id}"]}""")["users"][0]
        assertTrue(read["found"].asBoolean()) { read.toString() }
        assertEquals("ada", read["document"]["UserName"].asString())
        assertEquals(listOf("admin", "ops"), read["document"]["Tags"].items().map { it.asString() })
        assertEquals(InteropUser::class.java.name, read["dotNetType"].asString(), "mt_dotnet_type holds the JVM class name, and .NET did not need it")
        assertEquals(user, store.querySession().use { it.load(InteropUser::class.java, user.id) })
        Results.line("interop-documents", "- default mapping: .NET Marten ${DotnetHarness.martenVersion} loaded the `InteropUser` the JVM store upserted.")
    }

    @Test
    fun `dotnet reads the numeric revision the JVM wrote, and each side writes over the other's`() {
        val id = UUID.randomUUID()
        jvmStores(InteropLedger(id, "ada", 10))
        jvmStores(InteropLedger(id, "ada", 20))

        var read = dotnetReads(ledgers = listOf(id))["ledgers"][0]
        assertTrue(read["found"].asBoolean()) { read.toString() }
        assertEquals(20, read["document"]["Balance"].asInt())
        assertEquals(2L, read["revision"].asLong(), "two JVM writes are revisions 1 and 2")

        // .NET stores over the JVM's revision 2, and the JVM over .NET's 3
        val written = dotnetWrites(ledgers = listOf(InteropLedger(id, "ada", 30)))["ledgers"][0]
        assertNull(written["error"]) { written.toString() }
        assertEquals(3L, written["revision"].asLong())
        assertEquals(InteropLedger(id, "ada", 30), store.querySession().use { it.load(InteropLedger::class.java, id) })

        jvmStores(InteropLedger(id, "ada", 40))
        read = dotnetReads(ledgers = listOf(id))["ledgers"][0]
        assertEquals(40, read["document"]["Balance"].asInt())
        assertEquals(4L, read["revision"].asLong())

        // EXTENSION POINT (issue #24): a write at a revision the caller names (written as given, and only over a
        // lower one) is checked here again when the public calls that name a revision exist; #36's calls do not.
        Results.line("interop-documents", "- numeric revisions: the JVM wrote revisions 1 and 2, .NET stored 3 over them, and the JVM 4 over that.")
    }

    @Test
    fun `dotnet loads the conjoined document the JVM stored in each tenant`() {
        val id = "note-" + UUID.randomUUID()
        jvmStores(InteropNote(id, "for a"), tenant = "tenant-a")
        jvmStores(InteropNote(id, "for b"), tenant = "tenant-b")

        val only = "note-" + UUID.randomUUID()
        jvmStores(InteropNote(only, "only in b"), tenant = "tenant-b")

        val read = dotnetReads(notes = listOf("tenant-a" to id, "tenant-b" to id, "tenant-c" to id, "tenant-b" to only))["notes"].items()
        assertEquals(listOf("for a", "for b"), read.take(2).map { it["document"]["Text"].asString() })
        assertFalse(read[2]["found"].asBoolean(), "a third tenant has no such document")
        assertEquals(listOf("tenant-a", "tenant-b"), read.take(2).map { it["tenantId"].asString() }, "Marten's metadata is each tenant's own row (marten#6417, fixed in 10.7.0)")
        assertEquals("tenant-b", read[3]["tenantId"].asString(), "the tenant .NET reads for a row the JVM wrote")
        assertEquals(1L, rowCount("mt_doc_interopnote", "tenant-a", id))
        assertEquals(1L, rowCount("mt_doc_interopnote", "tenant-b", id))
        Results.line("interop-documents", "- conjoined tenancy, string id: .NET loaded the same id from two tenants as two documents the JVM stored.")
    }

    @Test
    fun `conjoined tenancy and numeric revisions together, both ways`() {
        val id = UUID.randomUUID()
        repeat(3) { jvmStores(InteropTenantLedger(id, "ada", it + 1), tenant = "tenant-a") }
        jvmStores(InteropTenantLedger(id, "bob", 7), tenant = "tenant-b")

        val read = dotnetReads(tenantLedgers = listOf("tenant-a" to id, "tenant-b" to id))["tenantLedgers"].items()
        assertEquals(listOf(3, 7), read.map { it["document"]["Balance"].asInt() })
        assertEquals(listOf(3L, 1L), listOf(revision("tenant-a", id), revision("tenant-b", id)), "each tenant's row has its own revision")
        assertEquals(listOf(3L, 1L), read.map { it["revision"].asLong() }, "and Marten's metadata reads the same two")

        val written = dotnetWrites(tenantLedgers = listOf("tenant-b" to InteropTenantLedger(id, "bob", 8)))["tenantLedgers"][0]
        assertNull(written["error"]) { written.toString() }
        assertEquals(listOf(3L, 2L), listOf(revision("tenant-a", id), revision("tenant-b", id)), ".NET's write moved tenant-b's row only")
        assertEquals(InteropTenantLedger(id, "bob", 8), store.querySession("tenant-b").use { it.load(InteropTenantLedger::class.java, id) })
        assertEquals(InteropTenantLedger(id, "ada", 3), store.querySession("tenant-a").use { it.load(InteropTenantLedger::class.java, id) })

        // a ledger one tenant alone holds: .NET's own metadata reads the revision the JVM wrote
        val single = UUID.randomUUID()
        repeat(2) { jvmStores(InteropTenantLedger(single, "eve", it), tenant = "tenant-b") }
        val metadata = dotnetReads(tenantLedgers = listOf("tenant-b" to single))["tenantLedgers"][0]
        assertEquals(2L, metadata["revision"].asLong()) { metadata.toString() }
        assertEquals("tenant-b", metadata["tenantId"].asString())
        Results.line("interop-documents", "- conjoined tenancy with numeric revisions: each tenant's row keeps its own revision under writes from both sides.")
    }

    /**
     * Marten 10.6.0's `MetadataForAsync` answered with the first tenant's row for an id two tenants hold
     * (JasperFx/marten#6417, fixed in 10.7.0), and this test recorded what it said. On the fixed Marten it is a check
     * like the others: the metadata is each tenant's own row.
     */
    @Test
    fun `dotnet's metadata for an id two tenants hold is each tenant's own row`() {
        val id = UUID.randomUUID()
        repeat(2) { jvmStores(InteropTenantLedger(id, "ada", it), tenant = "tenant-a") }
        jvmStores(InteropTenantLedger(id, "bob", 7), tenant = "tenant-b")
        val read = dotnetReads(tenantLedgers = listOf("tenant-a" to id, "tenant-b" to id))["tenantLedgers"].items()
        assertEquals(listOf(1, 7), read.map { it["document"]["Balance"].asInt() }, "the documents are each tenant's own")
        assertEquals(listOf("tenant-a", "tenant-b"), read.map { it["tenantId"].asString() })
        assertEquals(listOf(2L, 1L), read.map { it["revision"].asLong() })
        Results.line("interop-documents", "- an id held by tenant-a (revision 2) and tenant-b (revision 1): .NET Marten ${DotnetHarness.martenVersion}'s " +
            "`MetadataForAsync` reported tenants ${read.map { it["tenantId"].asString() }} and revisions ${read.map { it["revision"].asLong() }}, each tenant's own row.")
    }

    private fun rowCount(table: String, tenant: String, id: String): Long =
        StoreTesting.scalarLong(TestDataSource(), SqlText().append("select count(*) from ").appendIdentifier(DbObjectName(schema, table))
            .append(" where tenant_id = ? and id = ?").toString(), tenant, id)

    private fun revision(tenant: String, id: UUID): Long =
        StoreTesting.scalarLong(TestDataSource(), SqlText().append("select mt_version from ").appendIdentifier(DbObjectName(schema, "mt_doc_interoptenantledger"))
            .append(" where tenant_id = ? and id = ?").toString(), tenant, id)

    // ---------------------------------------------------------------- .NET writes, the JVM reads

    @Test
    fun `the JVM loads the documents dotnet stored, one by one and many at once`() {
        val ledgers = listOf(InteropLedger(UUID.randomUUID(), "grace", 5), InteropLedger(UUID.randomUUID(), "edsger", 6))
        val note = InteropNote("note-" + UUID.randomUUID(), "from dotnet")
        val tenantLedger = InteropTenantLedger(UUID.randomUUID(), "barbara", 9)
        val written = dotnetWrites(ledgers = ledgers, notes = listOf("tenant-a" to note), tenantLedgers = listOf("tenant-a" to tenantLedger))
        assertTrue(written["ledgers"].items().all { it["revision"].asLong() == 1L }) { written.toString() }

        store.querySession().use { session ->
            assertEquals(ledgers[0], session.load(InteropLedger::class.java, ledgers[0].id))
            assertEquals(ledgers.toSet(), session.loadMany(InteropLedger::class.java, ledgers.map { it.id } + UUID.randomUUID()).toSet())
        }
        store.querySession("tenant-a").use { session ->
            assertEquals(note, session.load(InteropNote::class.java, note.id))
            assertEquals(tenantLedger, session.load(InteropTenantLedger::class.java, tenantLedger.id))
        }
        store.querySession("tenant-b").use { session ->
            assertNull(session.load(InteropNote::class.java, note.id), "another tenant does not see it")
            assertNull(session.load(InteropTenantLedger::class.java, tenantLedger.id))
        }

        // the JVM writes over the note .NET stored: a new Guid version, which .NET reads
        val before = dotnetReads(notes = listOf("tenant-a" to note.id))["notes"][0]["version"].asString()
        jvmStores(InteropNote(note.id, "rewritten by the JVM"), tenant = "tenant-a")
        val after = dotnetReads(notes = listOf("tenant-a" to note.id))["notes"][0]
        assertEquals("rewritten by the JVM", after["document"]["Text"].asString())
        assertNotEquals(before, after["version"].asString())
        Results.line("interop-documents", "- .NET writes, the JVM reads: `load` and `loadMany` returned the ledgers, the conjoined note and the conjoined ledger .NET stored, in their tenant only.")
    }

    @Test
    fun `the tables dotnet created are the ones the JVM store maps`() {
        // nothing to migrate: the JVM store finds its document tables as .NET made them
        store.storage.assertDatabaseMatchesConfiguration()
        Db.connect().use { conn ->
            val tables = SchemaSnapshot.read(conn, schema).names.filter { it.startsWith("table mt_doc_interop") }
            // #34's four, #36's two, #37's eight and #39's one; a sub-class has no table of its own
            assertEquals(listOf("table mt_doc_interoparchive", "table mt_doc_interopaudit", "table mt_doc_interopbare", "table mt_doc_interopcontract",
                "table mt_doc_interopcoupon", "table mt_doc_interopdailytotal", "table mt_doc_interopeverything", "table mt_doc_interopledger",
                "table mt_doc_interopmeter", "table mt_doc_interopnote", "table mt_doc_interoppatched", "table mt_doc_interoptenantarchive",
                "table mt_doc_interoptenantledger", "table mt_doc_interopuser", "table mt_doc_interopvehicle"), tables.sorted())
        }
    }
}
