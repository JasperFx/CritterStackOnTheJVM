package net.jasperfx.interop

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.postgresql.util.PSQLException
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Foreign keys both ways (#42): a write one runtime's key refuses is refused when the other runtime makes it, in a
 * schema .NET Marten created and in one the JVM store created, and a change set either runtime is handed in an order
 * the keys would refuse is saved by both. Neither runtime has a named exception for a violated key: .NET raises
 * `Marten.Exceptions.MartenCommandException` and the JVM weasel's `CommandException`, each over PostgreSQL's 23503
 * naming the constraint.
 *
 * The constraints themselves, the columns they add and the indexes on those are compared by `SchemaParityTests`, on
 * the shape `foreign-keys`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ForeignKeyInteropTests {
    private val shape = InteropShapes.FOREIGN_KEYS
    private val json = DotnetHarness.json
    private val stores = HashMap<String, DocumentStore>()

    @BeforeAll
    fun bothRuntimesCreateASchema() {
        DotnetHarness.assumeAvailable()
        Db.connect().use { conn -> ForeignKeyShapes.ensureExternalTable(conn) }
        DotnetHarness.run("create-schema", shape, schemaOf("dotnet"))
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schemaOf("jvm")) }
        JvmStoreSchema.storeFor(shape, schemaOf("jvm")).storage.applyAllConfiguredChangesToDatabase()
        for (creator in listOf("dotnet", "jvm")) stores[creator] = JvmStoreSchema.storeFor(shape, schemaOf(creator), TestDataSource())
    }

    private fun schemaOf(creator: String): String = InteropShapes.schemaFor(shape, "_calls_$creator")

    /** One step of a .NET call: [op] (`store`, `insert`, `update`, `delete`) on the document of [kind] with [id]. */
    private fun step(op: String, kind: String, id: UUID, vararg fields: Pair<String, Any?>): Map<String, Any?> {
        val step = linkedMapOf<String, Any?>("op" to op, "kind" to kind, "id" to id.toString())
        for ((name, value) in fields) step[name] = if (value is UUID) value.toString() else value
        return step
    }

    /** .NET runs [steps] in one session and one commit, for [tenant] or the default tenant. */
    private fun dotnetIn(shape: String, schema: String, steps: List<Map<String, Any?>>, tenant: String? = null): JsonNode {
        val call = linkedMapOf<String, Any?>("steps" to steps)
        if (tenant != null) call["tenant"] = tenant
        return DotnetHarness.run("foreign-key-calls", shape, schema, json.writeValueAsString(mapOf("calls" to listOf(call))))["calls"][0]
    }

    private fun dotnet(creator: String, steps: List<Map<String, Any?>>, tenant: String? = null): JsonNode = dotnetIn(shape, schemaOf(creator), steps, tenant)

    private fun dotnet(creator: String, step: Map<String, Any?>, tenant: String? = null): JsonNode = dotnet(creator, listOf(step), tenant)

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    private fun assertAccepted(answer: JsonNode) = assertNull(answer.textOrNull("error")) { answer.toString() }

    private fun assertRefusedByDotnet(answer: JsonNode, constraint: String) {
        assertEquals("Marten.Exceptions.MartenCommandException", answer.textOrNull("error")) { answer.toString() }
        assertEquals("23503", answer.textOrNull("sqlState")) { answer.toString() }
        assertEquals(constraint, answer.textOrNull("constraint")) { answer.toString() }
    }

    private fun session(creator: String, tenant: String?): DocumentSession =
        stores.getValue(creator).let { if (tenant == null) it.lightweightSession() else it.lightweightSession(tenant) }

    private fun jvm(creator: String, tenant: String? = null, work: (DocumentSession) -> Unit) = session(creator, tenant).use { s ->
        work(s)
        s.saveChanges()
    }

    /** The JVM's refusal of [work]: weasel's command exception over PostgreSQL's foreign key violation on [constraint]. */
    private fun assertRefusedByTheJvm(creator: String, constraint: String, tenant: String? = null, work: (DocumentSession) -> Unit) = session(creator, tenant).use { s ->
        work(s)
        val refused = assertThrows(CommandException::class.java) { s.saveChanges() }
        var cause: Throwable? = refused
        while (cause != null && cause !is PSQLException) cause = cause.cause
        val postgres = cause as PSQLException? ?: throw AssertionError("no PostgreSQL error under $refused")
        assertEquals("23503", postgres.sqlState)
        assertEquals(constraint, postgres.serverErrorMessage!!.constraint)
    }

    private fun <T : Any> load(creator: String, type: Class<T>, id: UUID, tenant: String? = null): T? =
        stores.getValue(creator).let { if (tenant == null) it.querySession() else it.querySession(tenant) }.use { it.load(type, id) }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a key to a document refuses the same writes from either runtime`(creator: String) {
        val key = "mt_doc_interopfkbook_author_id_fkey"

        // .NET's author, the JVM's books
        val ada = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "author", ada, "name" to "Ada")))
        val book = InteropFkBook(id = UUID.randomUUID(), authorId = ada)
        jvm(creator) { it.store(book) }
        assertRefusedByTheJvm(creator, key) { it.store(InteropFkBook(id = UUID.randomUUID(), authorId = UUID.randomUUID())) }
        assertRefusedByTheJvm(creator, key) { it.insert(InteropFkBook(id = UUID.randomUUID(), authorId = UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "book", UUID.randomUUID(), "authorId" to UUID.randomUUID())), key)
        assertRefusedByDotnet(dotnet(creator, step("insert", "book", UUID.randomUUID(), "authorId" to UUID.randomUUID())), key)

        // the JVM's author, .NET's books
        val bob = UUID.randomUUID()
        jvm(creator) { it.store(InteropFkAuthor(bob, "Bob")) }
        val second = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "book", second, "authorId" to bob)))
        assertEquals(bob, load(creator, InteropFkBook::class.java, second)!!.authorId)

        // a reference moved to a document that is not there
        book.authorId = UUID.randomUUID()
        assertRefusedByTheJvm(creator, key) { it.update(book) }
        assertRefusedByDotnet(dotnet(creator, step("update", "book", second, "authorId" to UUID.randomUUID())), key)
        // and to one that is
        assertAccepted(dotnet(creator, step("update", "book", book.id, "authorId" to bob)))
        jvm(creator) { it.update(InteropFkBook(id = second, authorId = ada)) }

        // a referenced document is not deleted: no cascade was declared
        assertRefusedByDotnet(dotnet(creator, step("delete", "author", bob)), key)
        assertRefusedByTheJvm(creator, key) { it.delete(InteropFkAuthor::class.java, ada) }
        // no reference at all is always accepted
        assertAccepted(dotnet(creator, step("store", "book", UUID.randomUUID())))
        jvm(creator) { it.store(InteropFkBook(id = UUID.randomUUID())) }

        // a string id, and a member of a nested object
        assertRefusedByTheJvm(creator, "mt_doc_interopfkbook_series_id_fkey") { it.store(InteropFkBook(id = UUID.randomUUID(), seriesId = "none-" + UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "book", UUID.randomUUID(), "seriesId" to "none-" + UUID.randomUUID())), "mt_doc_interopfkbook_series_id_fkey")
        assertRefusedByTheJvm(creator, "mt_doc_interopfkbook_origin_publisher_id_fkey") {
            it.store(InteropFkBook(id = UUID.randomUUID(), origin = InteropFkOrigin(UUID.randomUUID())))
        }
        assertRefusedByDotnet(dotnet(creator, step("store", "book", UUID.randomUUID(), "publisherId" to UUID.randomUUID())), "mt_doc_interopfkbook_origin_publisher_id_fkey")
        // the key the annotation declares
        assertRefusedByTheJvm(creator, "mt_doc_interopfkannotated_author_id_fkey") { it.store(InteropFkAnnotated(UUID.randomUUID(), UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "annotated", UUID.randomUUID(), "authorId" to UUID.randomUUID())), "mt_doc_interopfkannotated_author_id_fkey")
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a cascading key and a key on the id do the same from either runtime`(creator: String) {
        // an editor of the JVM's, a book of .NET's, and .NET deletes the editor: the book goes with it
        val editor = UUID.randomUUID()
        jvm(creator) { it.store(InteropFkAuthor(editor, "Editor")) }
        val book = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "book", book, "editorId" to editor)))
        assertAccepted(dotnet(creator, step("delete", "author", editor)))
        assertNull(load(creator, InteropFkBook::class.java, book))

        // the other way around
        val other = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "author", other, "name" to "Editor")))
        val theJvms = InteropFkBook(id = UUID.randomUUID(), editorId = other)
        jvm(creator) { it.store(theJvms) }
        jvm(creator) { it.delete(InteropFkAuthor::class.java, other) }
        assertNull(load(creator, InteropFkBook::class.java, theJvms.id))
        assertRefusedByTheJvm(creator, "interop_book_editor") { it.store(InteropFkBook(id = UUID.randomUUID(), editorId = UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "book", UUID.randomUUID(), "editorId" to UUID.randomUUID())), "interop_book_editor")

        // a profile is keyed by its author's id
        val author = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "author", author, "name" to "Ada")))
        jvm(creator) { it.store(InteropFkProfile(author, "Writes")) }
        assertRefusedByTheJvm(creator, "mt_doc_interopfkprofile_id_fkey") { it.insert(InteropFkProfile(UUID.randomUUID(), "Nobody")) }
        assertRefusedByDotnet(dotnet(creator, step("insert", "profile", UUID.randomUUID())), "mt_doc_interopfkprofile_id_fkey")
        assertAccepted(dotnet(creator, step("delete", "author", author)))
        assertNull(load(creator, InteropFkProfile::class.java, author))
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `one save handed over in the wrong order is saved by either runtime`(creator: String) {
        // the referencing document first, then the one it references
        val author = UUID.randomUUID()
        val book = UUID.randomUUID()
        assertAccepted(dotnet(creator, listOf(step("store", "book", book, "authorId" to author), step("store", "author", author, "name" to "Ada"))))
        val theJvmsAuthor = InteropFkAuthor(UUID.randomUUID(), "Bob")
        val theJvmsBook = InteropFkBook(id = UUID.randomUUID(), authorId = theJvmsAuthor.id)
        jvm(creator) {
            it.store(theJvmsBook)
            it.store(theJvmsAuthor)
        }

        // the referenced document deleted first, then the one that references it: each runtime deletes the other's pair
        jvm(creator) {
            it.delete(InteropFkAuthor::class.java, author)
            it.delete(InteropFkBook::class.java, book)
        }
        assertAccepted(dotnet(creator, listOf(step("delete", "author", theJvmsAuthor.id), step("delete", "book", theJvmsBook.id))))
        assertNull(load(creator, InteropFkAuthor::class.java, author))
        assertNull(load(creator, InteropFkAuthor::class.java, theJvmsAuthor.id))

        // a sub-class of a hierarchy whose root holds a key, before its owner; and a leash before its animal
        val owner = UUID.randomUUID()
        val dog = UUID.randomUUID()
        val leash = UUID.randomUUID()
        assertAccepted(dotnet(creator, listOf(
            step("store", "leash", leash, "animalId" to dog), step("store", "dog", dog, "ownerId" to owner), step("store", "author", owner, "name" to "Owner"))))
        val theJvmsOwner = InteropFkAuthor(UUID.randomUUID(), "Owner")
        val theJvmsDog = InteropFkDog(UUID.randomUUID(), theJvmsOwner.id, "Rex")
        jvm(creator) {
            it.store(InteropFkLeash(UUID.randomUUID(), theJvmsDog.id))
            it.store(theJvmsDog)
            it.store(theJvmsOwner)
        }
        assertTrue(load(creator, InteropFkAnimal::class.java, dog) is InteropFkDog)
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a key to the root of a hierarchy and a key to the type itself refuse the same writes`(creator: String) {
        // a dog is referenced through the root
        val dog = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "dog", dog)))
        jvm(creator) { it.store(InteropFkLeash(UUID.randomUUID(), dog)) }
        val theJvmsDog = InteropFkDog(UUID.randomUUID(), null, "Rex")
        jvm(creator) { it.store(theJvmsDog) }
        assertAccepted(dotnet(creator, step("store", "leash", UUID.randomUUID(), "animalId" to theJvmsDog.id)))
        assertRefusedByTheJvm(creator, "mt_doc_interopfkleash_animal_id_fkey") { it.store(InteropFkLeash(UUID.randomUUID(), UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "leash", UUID.randomUUID(), "animalId" to UUID.randomUUID())), "mt_doc_interopfkleash_animal_id_fkey")
        // the hierarchy's own key holds for a sub-class
        assertRefusedByTheJvm(creator, "mt_doc_interopfkanimal_owner_id_fkey") { it.store(InteropFkDog(UUID.randomUUID(), UUID.randomUUID(), "Stray")) }
        assertRefusedByDotnet(dotnet(creator, step("store", "dog", UUID.randomUUID(), "ownerId" to UUID.randomUUID())), "mt_doc_interopfkanimal_owner_id_fkey")

        // a tree in one table
        val root = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "category", root)))
        jvm(creator) { it.store(InteropFkCategory(UUID.randomUUID(), root)) }
        assertRefusedByTheJvm(creator, "mt_doc_interopfkcategory_parent_id_fkey") { it.store(InteropFkCategory(UUID.randomUUID(), UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "category", UUID.randomUUID(), "parentId" to UUID.randomUUID())), "mt_doc_interopfkcategory_parent_id_fkey")
        assertRefusedByDotnet(dotnet(creator, step("delete", "category", root)), "mt_doc_interopfkcategory_parent_id_fkey")
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a key between two conjoined types holds within the tenant from either runtime`(creator: String) {
        val parent = UUID.randomUUID()
        assertAccepted(dotnet(creator, step("store", "tenant-parent", parent), "north"))
        val theJvmsParent = UUID.randomUUID()
        jvm(creator, "north") { it.store(InteropFkTenantParent(theJvmsParent)) }

        // the same tenant
        jvm(creator, "north") { it.store(InteropFkTenantChild(UUID.randomUUID(), parent, theJvmsParent)) }
        assertAccepted(dotnet(creator, step("store", "tenant-child", UUID.randomUUID(), "parentId" to theJvmsParent, "otherParentId" to parent), "north"))
        // another tenant: the parent is not that tenant's
        val key = "mt_doc_interopfktenantchild_tenant_id_parent_id_fkey"
        assertRefusedByTheJvm(creator, key, "south") { it.store(InteropFkTenantChild(UUID.randomUUID(), parent)) }
        assertRefusedByDotnet(dotnet(creator, step("store", "tenant-child", UUID.randomUUID(), "parentId" to theJvmsParent), "south"), key)
        // the key with a name of its own
        assertRefusedByTheJvm(creator, "interop_tenant_child_other", "south") { it.store(InteropFkTenantChild(UUID.randomUUID(), null, parent)) }
        assertRefusedByDotnet(dotnet(creator, step("store", "tenant-child", UUID.randomUUID(), "otherParentId" to parent), "south"), "interop_tenant_child_other")

        // the key declared before the type was made conjoined: no tenant in its name, and the tenant in its columns
        val late = "mt_doc_interopfklatetenantchild_parent_id_fkey"
        jvm(creator, "north") { it.store(InteropFkLateTenantChild(UUID.randomUUID(), parent)) }
        assertAccepted(dotnet(creator, step("store", "late-tenant-child", UUID.randomUUID(), "parentId" to theJvmsParent), "north"))
        assertRefusedByTheJvm(creator, late, "south") { it.store(InteropFkLateTenantChild(UUID.randomUUID(), parent)) }
        assertRefusedByDotnet(dotnet(creator, step("store", "late-tenant-child", UUID.randomUUID(), "parentId" to parent), "south"), late)

        // a generated name over 63 characters: both runtimes end it in the same hash
        val long = stores.getValue(creator).storage.allObjects().filterIsInstance<Table>()
            .single { it.identifier.name.value == "mt_doc_interopfklongtenantchilddocument" }.foreignKeys.single().name.value
        assertTrue(long.length <= 63 && long != "mt_doc_interopfklongtenantchilddocument_tenant_id_long_parent_id_fkey") { long }
        assertRefusedByTheJvm(creator, long, "south") { it.store(InteropFkLongTenantChildDocument(UUID.randomUUID(), parent)) }
        assertRefusedByDotnet(dotnet(creator, step("store", "long-tenant-child", UUID.randomUUID(), "longParentId" to parent), "south"), long)

        // a conjoined type referencing a type that is not: any tenant may reference the document
        val author = UUID.randomUUID()
        jvm(creator) { it.store(InteropFkAuthor(author, "Ada")) }
        assertAccepted(dotnet(creator, step("store", "tenant-note", UUID.randomUUID(), "authorId" to author), "north"))
        jvm(creator, "south") { it.store(InteropFkTenantNote(UUID.randomUUID(), author)) }
        assertRefusedByTheJvm(creator, "mt_doc_interopfktenantnote_author_id_fkey", "south") { it.store(InteropFkTenantNote(UUID.randomUUID(), UUID.randomUUID())) }
        assertRefusedByDotnet(dotnet(creator, step("store", "tenant-note", UUID.randomUUID(), "authorId" to UUID.randomUUID()), "north"), "mt_doc_interopfktenantnote_author_id_fkey")
    }

    @ParameterizedTest(name = "in the schema {0} created")
    @ValueSource(strings = ["dotnet", "jvm"])
    fun `a key to a table no store owns refuses the same writes from either runtime`(creator: String) {
        val key = "mt_doc_interopfkbook_customer_code_fkey"
        assertAccepted(dotnet(creator, step("store", "book", UUID.randomUUID(), "customerCode" to 1)))
        jvm(creator) { it.store(InteropFkBook(id = UUID.randomUUID(), customerCode = 2)) }
        assertRefusedByDotnet(dotnet(creator, step("store", "book", UUID.randomUUID(), "customerCode" to 404)), key)
        assertRefusedByTheJvm(creator, key) { it.store(InteropFkBook(id = UUID.randomUUID(), customerCode = 404)) }
    }

    /**
     * A key to a sub-class of a hierarchy, which the JVM refuses when the store is built. What Marten 10.7.0 builds
     * for it, and what a write with the key set then does, are recorded with the results.
     */
    @Test
    fun `a key to a sub-class is refused by the JVM and what dotnet Marten builds for it is recorded`() {
        val subClassShape = InteropShapes.FOREIGN_KEY_TO_SUB_CLASS
        val schema = InteropShapes.schemaFor(subClassShape)
        DotnetHarness.run("create-schema", subClassShape, schema)

        val (definition, subClassTable) = Db.connect().use { conn ->
            val definition = conn.prepareStatement(
                "select pg_get_constraintdef(c.oid) from pg_constraint c join pg_namespace n on n.oid = c.connamespace " +
                    "where n.nspname = ? and c.conname = 'mt_doc_interopfktag_dog_id_fkey'").use { ps ->
                ps.setString(1, schema)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            val table = conn.prepareStatement("select to_regclass(?)::text").use { ps ->
                ps.setString(1, schema + ".mt_doc_interopfkdog")
                ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
            definition to table
        }

        val dog = UUID.randomUUID()
        val storedDog = dotnetIn(subClassShape, schema, listOf(step("store", "dog", dog)))
        val withTheKeySet = dotnetIn(subClassShape, schema, listOf(step("store", "tag", UUID.randomUUID(), "dogId" to dog)))
        val withNoReference = dotnetIn(subClassShape, schema, listOf(step("store", "tag", UUID.randomUUID())))
        fun outcome(answer: JsonNode): String =
            answer.textOrNull("error")?.let { "`$it`, " + answer.textOrNull("sqlState") + " on `" + answer.textOrNull("constraint") + "`" } ?: "accepted"
        Results.line("interop-foreign-keys", "- a key to a sub-class (`Schema.For<InteropFkAnimal>().AddSubClass<InteropFkDog>()` and " +
            "`Schema.For<InteropFkTag>().ForeignKey<InteropFkDog>(x => x.DogId)`), Marten ${DotnetHarness.martenVersion}: the constraint is `$definition`; " +
            "a table of the sub-class's own: ${subClassTable ?: "none"}; storing a dog: ${outcome(storedDog)}; storing a tag that references that dog: " +
            "${outcome(withTheKeySet)}; storing a tag with no reference: ${outcome(withNoReference)}.")
        assertNotNull(definition) { "Marten created no such constraint" }

        // the JVM refuses the same configuration when the store is built, whichever type is registered first
        for (keyFirst in listOf(false, true)) {
            val options = StoreOptions.builder(TestDataSource()).databaseSchemaName(schema + "_jvm")
            val hierarchy = { o: StoreOptions.Builder -> o.document(InteropFkAnimal::class.java) { it.addSubClass(InteropFkDog::class.java) } }
            val key = { o: StoreOptions.Builder -> o.document(InteropFkLeash::class.java) { it.foreignKey("animalId", InteropFkDog::class.java) } }
            if (keyFirst) { key(options); hierarchy(options) } else { hierarchy(options); key(options) }
            val refused = assertThrows(InvalidDocumentException::class.java) { DocumentStore.forOptions(options.build()).storage.allObjects() }
            assertTrue(refused.message!!.contains(InteropFkAnimal::class.java.name)) { refused.message }
        }
    }
}
