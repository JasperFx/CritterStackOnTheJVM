package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.postgresql.util.PSQLException
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

/**
 * Unique indexes both ways (#42): a write one runtime's unique index refuses is refused when the other runtime makes
 * it, in a schema .NET Marten created and in one the JVM store created, and each raises its named exception
 * (`JasperFx.DocumentAlreadyExistsException` there, `DocumentAlreadyExistsException` here) over PostgreSQL's 23505.
 *
 * The index definitions themselves are compared by `SchemaParityTests`, on the shapes `indexes` and
 * `indexes-string-enums`: one index for each kind of member, on a plain table, two conjoined tables, a hierarchy and
 * two types indexed by annotations alone.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IndexInteropTests {
    private val shape = InteropShapes.INDEXES
    private val json = DotnetHarness.json
    private val stores = HashMap<String, DocumentStore>()

    @BeforeAll
    fun bothRuntimesCreateASchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schemaOf("dotnet"))
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schemaOf("jvm")) }
        JvmStoreSchema.storeFor(shape, schemaOf("jvm")).storage.applyAllConfiguredChangesToDatabase()
        for (creator in listOf("dotnet", "jvm")) stores[creator] = JvmStoreSchema.storeFor(shape, schemaOf(creator), TestDataSource())
    }

    private fun schemaOf(creator: String): String = InteropShapes.schemaFor(shape, "_calls_$creator")

    /** A document no unique index of the table refuses by itself: its own owner, name and email. */
    private fun indexed(email: String, name: String = "name " + UUID.randomUUID(), number: Int = 1) =
        InteropIndexed(id = UUID.randomUUID(), name = name, email = email, number = number, ownerId = UUID.randomUUID(), day = LocalDate.of(2026, 1, 1))

    private fun document(d: InteropIndexed): Map<String, Any?> =
        mapOf("kind" to "indexed", "id" to d.id.toString(), "name" to d.name, "email" to d.email, "number" to d.number, "ownerId" to d.ownerId.toString(), "day" to d.day.toString())

    private fun document(d: InteropTenantIndexed): Map<String, Any?> =
        mapOf("kind" to "tenant-indexed", "id" to d.id.toString(), "code" to d.code, "serial" to d.serial, "number" to d.number)

    /** .NET runs one call: [op] on [documents] in one session and one commit, for [tenant] or the default tenant. */
    private fun dotnet(creator: String, op: String, documents: List<Map<String, Any?>>, tenant: String? = null): JsonNode {
        val call = linkedMapOf<String, Any?>("op" to op, "documents" to documents)
        if (tenant != null) call["tenant"] = tenant
        return DotnetHarness.run("index-calls", shape, schemaOf(creator), json.writeValueAsString(mapOf("calls" to listOf(call))))["calls"][0]
    }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    private fun assertAccepted(answer: JsonNode) = assertNull(answer.textOrNull("error")) { answer.toString() }

    private fun assertRefusedByDotnet(answer: JsonNode, constraint: String) {
        assertEquals("JasperFx.DocumentAlreadyExistsException", answer.textOrNull("error")) { answer.toString() }
        assertEquals("23505", answer.textOrNull("sqlState")) { answer.toString() }
        assertEquals(constraint, answer.textOrNull("constraint")) { answer.toString() }
    }

    /** The JVM's refusal of [write]: the named exception over PostgreSQL's unique violation on [constraint]. */
    private fun assertRefusedByTheJvm(creator: String, constraint: String, tenant: String? = null, write: (net.jasperfx.marten.DocumentSession) -> Unit): DocumentAlreadyExistsException {
        val store = stores.getValue(creator)
        return (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use { session ->
            write(session)
            val refused = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            val cause = refused.cause as PSQLException
            assertEquals("23505", cause.sqlState)
            assertEquals(constraint, cause.serverErrorMessage!!.constraint)
            refused
        }
    }

    private fun jvmStores(creator: String, document: Any, tenant: String? = null) {
        val store = stores.getValue(creator)
        (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use { session ->
            session.store(document)
            session.saveChanges()
        }
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a unique index refuses the same write from either runtime`(creator: String) {
        // a lower-cased unique index on the email: .NET's document first
        val first = indexed("ada-${UUID.randomUUID()}@example.org")
        assertAccepted(dotnet(creator, "store", listOf(document(first))))

        val sameFromTheJvm = indexed(first.email.uppercase())
        val refused = assertRefusedByTheJvm(creator, "interop_indexed_email_lower") { it.store(sameFromTheJvm) }
        assertEquals(InteropIndexed::class.java, refused.documentType)
        assertEquals(sameFromTheJvm.id, refused.id)
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(indexed(first.email.uppercase())))), "interop_indexed_email_lower")
        assertRefusedByDotnet(dotnet(creator, "insert", listOf(document(indexed(first.email)))), "interop_indexed_email_lower")
        assertRefusedByTheJvm(creator, "interop_indexed_email_lower") { it.insert(indexed(first.email)) }

        // the JVM's document first
        val second = indexed("bob-${UUID.randomUUID()}@example.org")
        jvmStores(creator, second)
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(indexed(second.email)))), "interop_indexed_email_lower")
        assertRefusedByTheJvm(creator, "interop_indexed_email_lower") { it.store(indexed(second.email)) }

        // a unique index over two members, with its derived name: refused only when both are the same
        val name = "name " + UUID.randomUUID()
        jvmStores(creator, indexed("c-${UUID.randomUUID()}@example.org", name, 7))
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(indexed("d-${UUID.randomUUID()}@example.org", name, 7)))), "mt_doc_interopindexed_uidx_namenumber")
        assertAccepted(dotnet(creator, "store", listOf(document(indexed("e-${UUID.randomUUID()}@example.org", name, 8)))))
        assertRefusedByTheJvm(creator, "mt_doc_interopindexed_uidx_namenumber") { it.store(indexed("f-${UUID.randomUUID()}@example.org", name, 8)) }

        // an update into a value that is taken
        val third = indexed("g-${UUID.randomUUID()}@example.org")
        jvmStores(creator, third)
        third.email = second.email
        assertRefusedByDotnet(dotnet(creator, "update", listOf(document(third))), "interop_indexed_email_lower")
        assertRefusedByTheJvm(creator, "interop_indexed_email_lower") { it.update(third) }
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a unique index within a tenant and one across tenants refuse the same writes from either runtime`(creator: String) {
        val run = UUID.randomUUID().toString()
        fun doc(code: String, serial: String) = InteropTenantIndexed(UUID.randomUUID(), "$code-$run", "$serial-$run", 1)

        assertAccepted(dotnet(creator, "store", listOf(document(doc("C1", "S1"))), "north"))
        // the same code in the same tenant
        assertRefusedByTheJvm(creator, "interop_code_per_tenant", "north") { it.store(doc("C1", "S2")) }
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(doc("C1", "S3"))), "north"), "interop_code_per_tenant")
        // and in another tenant, where it is free until the JVM takes it
        jvmStores(creator, doc("C1", "S4"), "south")
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(doc("C1", "S5"))), "south"), "interop_code_per_tenant")
        // the serial is unique across tenants
        assertRefusedByTheJvm(creator, "mt_doc_interoptenantindexed_uidx_serial", "east") { it.store(doc("C2", "S1")) }
        assertRefusedByDotnet(dotnet(creator, "store", listOf(document(doc("C3", "S4"))), "west"), "mt_doc_interoptenantindexed_uidx_serial")
    }

    /**
     * Two documents of one save that a unique index sets against each other. Both runtimes raise their named
     * exception; PostgreSQL's error names the index's key and no row, so the JVM names no id. What Marten's message
     * says is recorded with the results.
     */
    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `two documents of one save that share a unique value are refused by either runtime`(creator: String) {
        val email = "pair-${UUID.randomUUID()}@example.org"
        val a = indexed(email)
        val b = indexed(email)

        val answer = dotnet(creator, "store", listOf(document(a), document(b)))
        assertRefusedByDotnet(answer, "interop_indexed_email_lower")
        val named = listOf(a, b).filter { answer.textOrNull("message")!!.contains(it.id.toString()) }.map { if (it === a) "first" else "second" }

        val refused = assertRefusedByTheJvm(creator, "interop_indexed_email_lower") { it.store(a, b) }
        assertEquals(InteropIndexed::class.java, refused.documentType)
        assertNull(refused.id)
        assertTrue(refused.message!!.contains("interop_indexed_email_lower")) { refused.message }

        Results.line("interop-indexes", "- in the schema $creator created: two documents of one save with the same unique value. Marten ${DotnetHarness.martenVersion} " +
            "raises `${answer.textOrNull("error")}` whose message names " + (if (named.isEmpty()) "neither document's id" else "the id of the ${named.joinToString(" and ")} document") +
            "; the JVM raises `DocumentAlreadyExistsException` with the type, the index and no id.")
    }
}
