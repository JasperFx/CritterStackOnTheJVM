package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The document features of #37 both ways, in one schema that .NET created, against released .NET Marten: a Guid
 * version and optimistic concurrency (`InteropContract`), numeric revisions in an `int` member (`InteropMeter`) and
 * with no member (`InteropLedger`, the write at a revision the caller names), soft delete (`InteropArchive`), the
 * metadata columns (`InteropAudit`), a hierarchy in one table (`InteropVehicle`), and the same id under two tenants
 * (`InteropTenantArchive`).
 *
 * The .NET store is on its default casing, so the JVM twins carry `@JsonProperty` with the .NET names (#31). Where
 * .NET reads a marker interface, the JVM twin carries the member annotation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DocumentFeaturesInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_document_features")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json

    @BeforeAll
    fun dotnetCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    private fun call(kind: String, op: String, id: UUID, vararg more: Pair<String, Any?>): Map<String, Any?> =
        mapOf("kind" to kind, "op" to op, "id" to id.toString()) + more

    /** .NET runs the calls in order, each in a session and a commit of its own. */
    private fun dotnet(vararg calls: Map<String, Any?>): List<JsonNode> =
        DotnetHarness.run("feature-calls", shape, schema, json.writeValueAsString(mapOf("calls" to calls.toList())))["calls"].items()

    /** One call .NET must not refuse: its result. */
    private fun dotnetDoes(call: Map<String, Any?>): JsonNode {
        val answer = dotnet(call).single()
        assertNull(answer["error"]) { answer.toString() }
        return answer["result"]
    }

    private fun dotnetRefuses(call: Map<String, Any?>): String {
        val answer = dotnet(call).single()
        assertNotNull(answer["error"]) { ".NET did not refuse the call: $answer" }
        return answer["error"].asString()
    }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    /** Columns of one row as text, by id (and tenant, on a conjoined table). */
    private fun row(table: String, id: UUID, columns: String, tenant: String? = null): List<String?>? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").append(columns).append(" from ").appendIdentifier(DbObjectName(schema, table)).append(" where id = ?") // sql-gate: the column list is written in this file
        if (tenant != null) sql.append(" and tenant_id = ?")
        conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            if (tenant != null) ps.setString(2, tenant)
            ps.executeQuery().use { rs -> if (rs.next()) (1..rs.metaData.columnCount).map { rs.getString(it) } else null }
        }
    }

    // ---------------------------------------------------------------- a Guid version, and optimistic concurrency

    @Test
    fun `a Guid version written by either side is the version the other side reads and guards on`() {
        val id = UUID.randomUUID()
        val contract = InteropContract(id, "first terms")
        store.lightweightSession().use { it.store(contract); it.saveChanges() }
        val jvmVersion = contract.version
        assertNotEquals(UUID(0L, 0L), jvmVersion, "the save wrote the new version onto the member")

        // .NET reads the JVM's version into IVersioned.Version, and updates at it
        val read = dotnetDoes(call("contract", "load", id))
        assertTrue(read["found"].asBoolean()) { read.toString() }
        assertEquals(jvmVersion.toString(), read["version"].asString())
        assertEquals(jvmVersion.toString(), read["metadata"]["version"].asString())
        val dotnetVersion = UUID.fromString(dotnetDoes(call("contract", "update-expected-version", id, "terms" to "dotnet's terms", "expected" to jvmVersion.toString()))["version"].asString())
        assertNotEquals(jvmVersion, dotnetVersion)

        // the JVM reads .NET's version into the member; the version the JVM held is stale on both sides
        val loaded = store.querySession().use { it.load(InteropContract::class.java, id)!! }
        assertEquals("dotnet's terms", loaded.terms)
        assertEquals(dotnetVersion, loaded.version)
        assertThrows(ConcurrencyException::class.java) {
            store.lightweightSession().use { it.store(InteropContract(id, "stale", jvmVersion)); it.saveChanges() }
        }
        assertThrows(ConcurrencyException::class.java) {
            store.lightweightSession().use { it.updateExpectedVersion(InteropContract(id, "stale"), jvmVersion); it.saveChanges() }
        }
        val refused = dotnetRefuses(call("contract", "update-expected-version", id, "terms" to "stale", "expected" to jvmVersion.toString()))
        assertEquals("JasperFx.ConcurrencyException", refused)
        val refusedStore = dotnetRefuses(call("contract", "store", id, "terms" to "stale", "version" to jvmVersion.toString()))
        assertEquals("JasperFx.ConcurrencyException", refusedStore)

        // and the JVM updates at .NET's version, which .NET then reads
        loaded.terms = "the JVM's terms"
        store.lightweightSession().use { it.updateExpectedVersion(loaded, dotnetVersion); it.saveChanges() }
        val last = dotnetDoes(call("contract", "load", id))
        assertEquals("the JVM's terms", last["terms"].asString())
        assertEquals(loaded.version.toString(), last["version"].asString())
        assertNotEquals(dotnetVersion, loaded.version)
        Results.line("interop-documents", "- a Guid version (#37): .NET Marten ${DotnetHarness.martenVersion} read the version the JVM wrote into `IVersioned.Version` and " +
            "updated at it with `UpdateExpectedVersion`; the JVM read .NET's into its `@Version` member and updated at it; a store or an update at the stale " +
            "version is `ConcurrencyException` on both sides.")
    }

    // ---------------------------------------------------------------- numeric revisions

    @Test
    fun `a numeric revision in an int member written by either side is the revision the other side reads and guards on`() {
        val id = UUID.randomUUID()
        store.lightweightSession().use { it.store(InteropMeter(id, 10)); it.saveChanges() }

        var read = dotnetDoes(call("meter", "load", id))
        assertEquals(1, read["version"].asInt(), ".NET read the first revision into IRevisioned.Version")
        assertEquals(1, read["metadata"]["revision"].asInt())
        dotnetDoes(call("meter", "update-revision", id, "reading" to 20, "revision" to 5))

        val loaded = store.querySession().use { it.load(InteropMeter::class.java, id)!! }
        assertEquals(InteropMeter(id, 20, 5), loaded, "the JVM read the revision .NET named into the read-only member")

        // a lower or equal revision is refused on both sides, and the 'try' form changes nothing
        assertThrows(ConcurrencyException::class.java) {
            store.lightweightSession().use { it.updateRevision(InteropMeter(id, 99), 3); it.saveChanges() }
        }
        assertEquals("JasperFx.ConcurrencyException", dotnetRefuses(call("meter", "update-revision", id, "reading" to 99, "revision" to 5)))
        store.lightweightSession().use { it.tryUpdateRevision(InteropMeter(id, 98), 4); it.saveChanges() }
        dotnetDoes(call("meter", "try-update-revision", id, "reading" to 97, "revision" to 2))
        assertEquals(InteropMeter(id, 20, 5), store.querySession().use { it.load(InteropMeter::class.java, id) })

        // the JVM names a revision, .NET reads it; a store with the member at 0 takes the next one
        store.lightweightSession().use { it.updateRevision(InteropMeter(id, 30), 8); it.saveChanges() }
        read = dotnetDoes(call("meter", "load", id))
        assertEquals(30, read["reading"].asInt())
        assertEquals(8, read["version"].asInt())
        dotnetDoes(call("meter", "store", id, "reading" to 40))
        assertEquals(InteropMeter(id, 40, 9), store.querySession().use { it.load(InteropMeter::class.java, id) })
        assertEquals(listOf("integer"), columnTypes("mt_doc_interopmeter", "mt_version"), "an int member's revision column is an integer")
        Results.line("interop-documents", "- a numeric revision in an `int` member (#37): .NET read the JVM's revision into `IRevisioned.Version` and the JVM read " +
            ".NET's into a read-only `@Version` member; `updateRevision` / `UpdateRevision` at a revision that is not higher is `ConcurrencyException` on both " +
            "sides, and the `try` form changes nothing on either.")
    }

    @Test
    fun `a write at a revision the caller names, with no member, is read by the other side`() {
        val jvmId = UUID.randomUUID()
        val dotnetId = UUID.randomUUID()

        // the row #36 left out: the JVM names the revision of a document that has no revision member
        store.lightweightSession().use { it.updateRevision(InteropLedger(jvmId, "ada", 100), 4); it.saveChanges() }
        var read = dotnetDoes(call("ledger", "load", jvmId))
        assertTrue(read["found"].asBoolean()) { read.toString() }
        assertEquals(4, read["metadata"]["revision"].asInt())
        assertEquals(100, read["balance"].asInt())
        dotnetDoes(call("ledger", "update-revision", jvmId, "owner" to "ada", "balance" to 150, "revision" to 9))
        store.querySession().use { session ->
            val ledger = session.load(InteropLedger::class.java, jvmId)!!
            assertEquals(150, ledger.balance)
            assertEquals(9L, session.metadataFor(ledger)!!.currentRevision)
        }

        // and the other way round
        dotnetDoes(call("ledger", "update-revision", dotnetId, "owner" to "grace", "balance" to 7, "revision" to 3))
        store.lightweightSession().use { session ->
            val ledger = session.load(InteropLedger::class.java, dotnetId)!!
            assertEquals(3L, session.metadataFor(ledger)!!.currentRevision)
            assertThrows(ConcurrencyException::class.java) { session.updateRevision(ledger.copy(balance = 8), 3); session.saveChanges() }
        }
        store.lightweightSession().use { it.updateRevision(InteropLedger(dotnetId, "grace", 9), 12); it.saveChanges() }
        read = dotnetDoes(call("ledger", "load", dotnetId))
        assertEquals(12, read["metadata"]["revision"].asInt())
        assertEquals(9, read["balance"].asInt())
        assertEquals("JasperFx.ConcurrencyException", dotnetRefuses(call("ledger", "update-revision", dotnetId, "owner" to "grace", "balance" to 1, "revision" to 12)))
        assertEquals(listOf("bigint"), columnTypes("mt_doc_interopledger", "mt_version"))
        Results.line("interop-documents", "- a write at a revision the caller names (#37, the row #36 left out): `updateRevision` on the JVM and `UpdateRevision` on " +
            ".NET each wrote a revision the other side read from `mt_version`, on a type with no revision member, and each refused a revision that was not higher.")
    }

    // ---------------------------------------------------------------- soft delete

    @Test
    fun `a document either side soft-deleted is still loaded, marked, by the other, and a store brings it back`() {
        val id = UUID.randomUUID()
        val archive = InteropArchive(id, "kept")
        store.lightweightSession().use { it.store(archive); it.saveChanges() }
        store.lightweightSession().use { it.delete(archive); it.saveChanges() }
        assertEquals("true", row("mt_doc_interoparchive", id, "mt_deleted::text")!![0])

        // .NET loads the row the JVM marked, with the deletion in ISoftDeleted's members
        var read = dotnetDoes(call("archive", "load", id))
        assertTrue(read["found"].asBoolean() && read["exists"].asBoolean()) { read.toString() }
        assertTrue(read["deleted"].asBoolean()) { read.toString() }
        assertNotNull(read.textOrNull("deletedAt")) { read.toString() }
        assertTrue(read["metadata"]["deleted"].asBoolean())

        // .NET's store brings it back, and the JVM reads it as not deleted
        dotnetDoes(call("archive", "store", id, "title" to "restored by dotnet"))
        store.querySession().use { session ->
            val restored = session.load(InteropArchive::class.java, id)!!
            assertEquals("restored by dotnet", restored.title)
            assertFalse(restored.deleted)
            assertNull(restored.deletedAt)
            assertFalse(session.metadataFor(restored)!!.deleted)
        }

        // .NET deletes; the JVM loads the marked row, and its store brings it back
        dotnetDoes(call("archive", "delete", id, "title" to "restored by dotnet"))
        val marked = store.querySession().use { session ->
            val loaded = session.load(InteropArchive::class.java, id)!!
            assertTrue(loaded.deleted)
            assertNotNull(loaded.deletedAt)
            val metadata = session.metadataFor(loaded)!!
            assertTrue(metadata.deleted)
            assertNotNull(metadata.deletedAt)
            assertTrue(session.checkExists(InteropArchive::class.java, id))
            loaded
        }
        marked.title = "restored by the JVM"
        store.lightweightSession().use { it.store(marked); it.saveChanges() }
        read = dotnetDoes(call("archive", "load", id))
        assertFalse(read["deleted"].asBoolean()) { read.toString() }
        assertNull(read.textOrNull("deletedAt")) { read.toString() }
        assertEquals("restored by the JVM", read["title"].asString())

        // a hard delete on either side removes the row
        store.lightweightSession().use { it.hardDelete(InteropArchive::class.java, id); it.saveChanges() }
        read = dotnetDoes(call("archive", "load", id))
        assertFalse(read["found"].asBoolean() || read["exists"].asBoolean()) { read.toString() }
        val other = UUID.randomUUID()
        store.lightweightSession().use { it.store(InteropArchive(other, "to remove")); it.saveChanges() }
        dotnetDoes(call("archive", "delete-by-id", other))
        assertTrue(store.querySession().use { it.load(InteropArchive::class.java, other)!!.deleted })
        dotnetDoes(call("archive", "hard-delete-by-id", other))
        assertNull(store.querySession().use { it.load(InteropArchive::class.java, other) })
        assertNull(row("mt_doc_interoparchive", other, "id::text"))
        Results.line("interop-documents", "- soft delete (#37): each side loaded by id the row the other marked (`mt_deleted`, `mt_deleted_at`) with the deletion in " +
            "its members, each side's store of it brought it back for the other, and a hard delete on either side removed the row.")
    }

    // ---------------------------------------------------------------- the metadata columns

    @Test
    fun `the tracking metadata and the timestamps either side wrote are what the other side reads`() {
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.correlationId = "jvm-correlation"
            session.causationId = "jvm-causation"
            session.lastModifiedBy = "jvm-user"
            session.setHeader("origin", "jvm")
            session.insert(InteropAudit(id, "written by the JVM"))
            session.saveChanges()
        }

        // .NET reads the JVM's columns into ITracked's members and its own metadata
        var read = dotnetDoes(call("audit", "load", id))
        assertEquals(listOf("jvm-correlation", "jvm-causation", "jvm-user"), listOf(read["correlationId"].asString(), read["causationId"].asString(), read["lastModifiedBy"].asString()))
        val metadata = read["metadata"]
        assertEquals("jvm-correlation", metadata["correlationId"].asString())
        assertEquals("jvm-causation", metadata["causationId"].asString())
        assertEquals("jvm-user", metadata["lastModifiedBy"].asString())
        assertEquals("jvm", metadata["headers"]["origin"].asString())
        val created = OffsetDateTime.parse(read["createdAt"].asString())
        val modified = OffsetDateTime.parse(read["lastModified"].asString())
        assertTrue(created.year > 2000 && modified.year > 2000) { read.toString() }

        // .NET updates with its own session values: the JVM reads them, and the row's creation time did not move
        val written = dotnetDoes(call("audit", "update", id, "text" to "written by dotnet", "correlationId" to "net-correlation",
            "causationId" to "net-causation", "user" to "net-user", "headerKey" to "origin", "headerValue" to "dotnet"))
        assertEquals("net-correlation", written["correlationId"].asString(), ".NET put the session's value over the document's own")
        store.querySession().use { session ->
            val audit = session.load(InteropAudit::class.java, id)!!
            assertEquals("written by dotnet", audit.text)
            assertEquals(listOf("net-correlation", "net-causation", "net-user"), listOf(audit.correlationId, audit.causationId, audit.lastModifiedBy))
            assertEquals(created.toInstant(), audit.createdAt.toInstant(), "mt_created_at is the insert's")
            assertFalse(audit.lastModified.toInstant().isBefore(modified.toInstant()))
            val jvmMetadata = session.metadataFor(audit)!!
            assertEquals(listOf("net-correlation", "net-causation", "net-user"), listOf(jvmMetadata.correlationId, jvmMetadata.causationId, jvmMetadata.lastModifiedBy))
            assertEquals("dotnet", jvmMetadata.headers["origin"])
            assertEquals(created.toInstant(), jvmMetadata.createdAt)
            assertEquals(audit.lastModified.toInstant(), jvmMetadata.lastModified)
        }

        // the columns hold the same thing whoever wrote them
        val dotnetRow = row("mt_doc_interopaudit", id, "correlation_id, causation_id, last_modified_by, headers::text")
        assertEquals(listOf("net-correlation", "net-causation", "net-user", """{"origin": "dotnet"}"""), dotnetRow)
        store.lightweightSession().use { session ->
            session.correlationId = "net-correlation"
            session.causationId = "net-causation"
            session.lastModifiedBy = "net-user"
            session.setHeader("origin", "dotnet")
            session.update(InteropAudit(id, "written by the JVM again"))
            session.saveChanges()
        }
        assertEquals(dotnetRow, row("mt_doc_interopaudit", id, "correlation_id, causation_id, last_modified_by, headers::text"))
        read = dotnetDoes(call("audit", "load", id))
        assertEquals(created.toInstant(), OffsetDateTime.parse(read["createdAt"].asString()).toInstant())
        Results.line("interop-documents", "- the metadata columns (#37): the correlation id, causation id, user name and headers of the session that wrote a document, " +
            "and `mt_created_at` and `mt_last_modified`, were read by the other side into its members and its `metadataFor` / `MetadataForAsync`; the four " +
            "columns hold the same text whichever side wrote them, and an update by either side leaves `mt_created_at` alone.")
    }

    // ---------------------------------------------------------------- a hierarchy in one table

    @Test
    fun `a sub-class either side stored is loaded as that class by the other, under the same alias`() {
        val mapping = store.mappingFor(InteropVehicle::class.java)
        val aliases = mapOf("truck" to mapping.aliasFor(InteropTruck::class.java), "bus" to mapping.aliasFor(InteropBus::class.java),
            "trailer" to mapping.aliasFor(InteropDepot.Trailer::class.java), "vehicle" to mapping.aliasFor(InteropVehicle::class.java))
        assertEquals("interop_truck", aliases["truck"])
        assertEquals("BASE", aliases["vehicle"])

        // the JVM stores one of each; .NET loads each through the root as its own class
        val jvm = mapOf(
            "truck" to InteropTruck().apply { id = UUID.randomUUID(); make = "Volvo"; axles = 3 },
            "bus" to InteropBus().apply { id = UUID.randomUUID(); make = "MAN"; seats = 52 },
            "trailer" to InteropDepot.Trailer().apply { id = UUID.randomUUID(); make = "Krone"; length = 13 },
            "vehicle" to InteropVehicle().apply { id = UUID.randomUUID(); make = "Unknown" },
        )
        store.lightweightSession().use { it.store(jvm.values); it.saveChanges() }
        val dotnetNames = mapOf("truck" to "InteropTruck", "bus" to "InteropBus", "trailer" to "Trailer", "vehicle" to "InteropVehicle")
        val numbers = mapOf("truck" to 3, "bus" to 52, "trailer" to 13)
        for ((type, document) in jvm) {
            val read = dotnetDoes(call("vehicle", "load", document.id))
            assertEquals(dotnetNames[type], read["loadedAs"].asString()) { "$type: $read" }
            assertEquals(document.make, read["make"].asString())
            assertEquals(numbers[type], read["number"]?.takeUnless { it.isNull }?.asInt())
            assertEquals(aliases[type], read["metadata"]["documentType"].asString(), "$type: mt_doc_type holds the alias .NET computes")
        }
        // a load as a sub-class finds only that class
        assertTrue(dotnetDoes(call("vehicle", "load", jvm["trailer"]!!.id, "type" to "trailer"))["found"].asBoolean())
        assertFalse(dotnetDoes(call("vehicle", "load", jvm["bus"]!!.id, "type" to "truck"))["found"].asBoolean())

        // .NET stores one of each; the JVM loads each through the root as its own class
        val ids = dotnetNames.keys.associateWith { UUID.randomUUID() }
        for ((type, id) in ids) dotnetDoes(call("vehicle", "store", id, "type" to type, "make" to "from dotnet", "number" to (numbers[type] ?: 0)))
        store.querySession().use { session ->
            val truck = session.load(InteropVehicle::class.java, ids["truck"]!!)
            assertEquals(3, (truck as InteropTruck).axles)
            assertEquals(52, (session.load(InteropVehicle::class.java, ids["bus"]!!) as InteropBus).seats)
            assertEquals(13, (session.load(InteropVehicle::class.java, ids["trailer"]!!) as InteropDepot.Trailer).length)
            assertEquals(InteropVehicle::class.java, session.load(InteropVehicle::class.java, ids["vehicle"]!!)!!.javaClass)
            assertEquals(13, session.load(InteropDepot.Trailer::class.java, ids["trailer"]!!)!!.length)
            assertNull(session.load(InteropTruck::class.java, ids["bus"]!!), "a load as a sub-class finds only that class")
            for ((type, id) in ids) {
                val document = session.load(InteropVehicle::class.java, id)!!
                assertEquals(aliases[type], session.metadataFor(document)!!.documentType, type)
                assertEquals(aliases[type], row("mt_doc_interopvehicle", id, "mt_doc_type")!![0])
            }
        }

        // a delete through the sub-class on one side is a delete for the other
        dotnetDoes(call("vehicle", "delete", jvm["truck"]!!.id, "type" to "truck"))
        store.lightweightSession().use { it.delete(InteropBus::class.java, ids["bus"]!!); it.saveChanges() }
        assertNull(store.querySession().use { it.load(InteropVehicle::class.java, jvm["truck"]!!.id) })
        assertFalse(dotnetDoes(call("vehicle", "load", ids["bus"]!!))["found"].asBoolean())
        Results.line("interop-documents", "- a hierarchy (#37): a truck, a bus, a nested trailer and a plain vehicle stored by either side were each loaded through " +
            "the root as their own class by the other; `mt_doc_type` holds the same alias whichever side wrote it (`${aliases["truck"]}`, `${aliases["bus"]}`, " +
            "`${aliases["trailer"]}` for the nested class, `BASE` for the root).")
    }

    // ---------------------------------------------------------------- the same id under two tenants

    @Test
    fun `the same id under two tenants is two documents on both sides, deleted one tenant at a time`() {
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { it.store(InteropTenantArchive(id, "red's, by the JVM")); it.saveChanges() }
        dotnetDoes(call("tenant-archive", "store", id, "tenant" to "blue", "title" to "blue's, by dotnet"))

        // each side reads both, each with its tenant in the member
        var red = dotnetDoes(call("tenant-archive", "load", id, "tenant" to "red"))
        var blue = dotnetDoes(call("tenant-archive", "load", id, "tenant" to "blue"))
        assertEquals(listOf("red's, by the JVM", "red"), listOf(red["title"].asString(), red["tenantId"].asString()))
        assertEquals(listOf("blue's, by dotnet", "blue"), listOf(blue["title"].asString(), blue["tenantId"].asString()))
        assertEquals("red", red["metadata"]["tenantId"].asString())
        store.querySession("blue").use { session ->
            val loaded = session.load(InteropTenantArchive::class.java, id)!!
            assertEquals(listOf("blue's, by dotnet", "blue"), listOf(loaded.title, loaded.tenantId))
            assertEquals("blue", session.metadataFor(loaded)!!.tenantId)
        }
        assertNull(store.querySession("green").use { it.load(InteropTenantArchive::class.java, id) })
        assertFalse(dotnetDoes(call("tenant-archive", "load", id, "tenant" to "green"))["found"].asBoolean())

        // the JVM soft-deletes red's: blue's is untouched on both sides
        store.lightweightSession("red").use { it.delete(InteropTenantArchive::class.java, id); it.saveChanges() }
        red = dotnetDoes(call("tenant-archive", "load", id, "tenant" to "red"))
        blue = dotnetDoes(call("tenant-archive", "load", id, "tenant" to "blue"))
        assertTrue(red["deleted"].asBoolean()) { red.toString() }
        assertFalse(blue["deleted"].asBoolean()) { blue.toString() }
        assertEquals(listOf("true"), row("mt_doc_interoptenantarchive", id, "mt_deleted::text", tenant = "red"))
        assertEquals(listOf("false"), row("mt_doc_interoptenantarchive", id, "mt_deleted::text", tenant = "blue"))

        // .NET soft-deletes blue's, then removes red's for good: the JVM sees each
        dotnetDoes(call("tenant-archive", "delete", id, "tenant" to "blue", "title" to "blue's, by dotnet"))
        dotnetDoes(call("tenant-archive", "hard-delete-by-id", id, "tenant" to "red"))
        assertNull(store.querySession("red").use { it.load(InteropTenantArchive::class.java, id) })
        store.querySession("blue").use { session ->
            val loaded = session.load(InteropTenantArchive::class.java, id)!!
            assertTrue(loaded.deleted)
            assertTrue(session.metadataFor(loaded)!!.deleted)
        }
        Results.line("interop-documents", "- the same id under two tenants (#37): one id stored for `red` by the JVM and for `blue` by .NET is two documents on both " +
            "sides, each with its tenant in the member; a soft delete and a hard delete by either side touched one tenant's row only.")
    }

    // ---------------------------------------------------------------- the tables

    @Test
    fun `the tables dotnet created for the features are the ones the JVM store maps`() {
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(listOf("uuid"), columnTypes("mt_doc_interopcontract", "mt_version"))
        assertEquals(listOf("boolean", "timestamp with time zone"), columnTypes("mt_doc_interoparchive", "mt_deleted", "mt_deleted_at"))
        assertEquals(listOf("character varying", "character varying", "character varying", "jsonb", "timestamp with time zone"),
            columnTypes("mt_doc_interopaudit", "correlation_id", "causation_id", "last_modified_by", "headers", "mt_created_at"))
        assertEquals(listOf("character varying"), columnTypes("mt_doc_interopvehicle", "mt_doc_type"))
        assertEquals(listOf("id", "data"), columnNames("mt_doc_interopbare"), "no informational column")
        assertEquals(
            listOf("tenant_id", "id", "data", "mt_last_modified", "mt_dotnet_type", "mt_created_at", "correlation_id", "causation_id", "last_modified_by",
                "headers", "mt_version", "mt_doc_type", "mt_deleted", "mt_deleted_at"),
            columnNames("mt_doc_interopeverything"), "every feature that adds a column, in Marten's order")
    }

    private fun columnTypes(table: String, vararg columns: String): List<String?> = TestDataSource().connection.use { conn ->
        columns.map { column ->
            conn.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?").use { ps ->
                ps.setString(1, schema); ps.setString(2, table); ps.setString(3, column)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
    }

    private fun columnNames(table: String): List<String> = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select column_name from information_schema.columns where table_schema = ? and table_name = ? order by ordinal_position").use { ps ->
            ps.setString(1, schema); ps.setString(2, table)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }
}
