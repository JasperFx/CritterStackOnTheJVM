package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Search indexes both ways (#42): in a schema .NET Marten created and in one the JVM store created, documents written
 * by the JVM and by .NET are found by Marten's own search operators (`Search`, `PlainTextSearch`, `NgramSearch`), which
 * read the full-text, the weighted and the ngram indexes of the shape. The JVM has no search operators yet (the query
 * nodes'), so where it reads, it reads by SQL with the expression the index is over.
 *
 * The indexes themselves are compared by `SchemaParityTests`, on the shapes `search-indexes` and
 * `search-indexes-unaccent`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchIndexInteropTests {
    private val json = DotnetHarness.json
    private val stores = HashMap<String, DocumentStore>()

    @BeforeAll
    fun bothRuntimesCreateTheSchemas() {
        DotnetHarness.assumeAvailable()
        for (shape in InteropShapes.search) {
            DotnetHarness.run("create-schema", shape, schemaOf(shape, "dotnet"))
            Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schemaOf(shape, "jvm")) }
            JvmStoreSchema.storeFor(shape, schemaOf(shape, "jvm")).storage.applyAllConfiguredChangesToDatabase()
            for (creator in listOf("dotnet", "jvm")) stores["$shape/$creator"] = JvmStoreSchema.storeFor(shape, schemaOf(shape, creator), TestDataSource())
        }
    }

    /**
     * A weighted full-text index over a duplicated `varchar` column, which a text member's column is by default: both
     * runtimes write the same definition, PostgreSQL keeps `COALESCE(name, ''::character varying)`, and each runtime's
     * check then reads the index as changed, against a schema either created. So it is in no parity shape.
     */
    @Test
    fun `a weighted index over a varchar column is read as changed by both runtimes, at every migration`() {
        val shape = InteropShapes.SEARCH_WEIGHTED_ON_VARCHAR_COLUMN
        val index = "mt_doc_interopsearchvarcharweighted_idx_fts"
        val verdicts = ArrayList<String>()
        for (creator in listOf("dotnet", "jvm")) {
            val schema = InteropShapes.schemaFor(shape, "_$creator")
            if (creator == "dotnet") DotnetHarness.run("create-schema", shape, schema) else {
                Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schema) }
                JvmStoreSchema.storeFor(shape, schema).storage.applyAllConfiguredChangesToDatabase()
            }
            val held = Db.connect().use { conn ->
                conn.prepareStatement("select indexdef from pg_indexes where schemaname = ? and indexname = ?").use { ps ->
                    ps.setString(1, schema)
                    ps.setString(2, index)
                    ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
            }
            assertEquals(true, held.contains("COALESCE(name, ''::character varying)")) { held }

            val martens = DotnetHarness.run("assert-schema", shape, schema)
            assertEquals("Update", martens["difference"].asString()) { martens.toString() }
            assertEquals(true, martens["updateSql"].asString().contains(index)) { martens.toString() }
            val theJvms = JvmStoreSchema.storeFor(shape, schema).storage.createMigration().difference
            assertEquals(SchemaPatchDifference.UPDATE, theJvms)
            verdicts += "in the schema $creator created PostgreSQL holds `" + held.substringAfter("USING ") + "`, Marten's check says ${martens["difference"].asString()} and the JVM's $theJvms"
        }
        Results.line("interop-search-indexes", "- a weighted index over a duplicated varchar column (Marten ${DotnetHarness.martenVersion}): " + verdicts.joinToString("; ") + ".")
    }

    /**
     * A full-text index and an ngram index given one name by their callbacks, which the JVM refuses when the store is
     * built. What Marten does with the declarations (how far it gets, and the indexes PostgreSQL then holds) is
     * recorded beside it.
     */
    @Test
    fun `two search indexes given one name are refused by the JVM and what dotnet Marten does with them is recorded`() {
        val shape = InteropShapes.SEARCH_TWO_INDEXES_OF_ONE_NAME
        val schema = InteropShapes.schemaFor(shape)
        val table = "mt_doc_interopsearchvarcharweighted"
        val answer = DotnetHarness.run("probe-schema", shape, schema, DotnetHarness.json.writeValueAsString(mapOf("tables" to listOf(table), "keep" to false)))
        val stage = answer["stage"].asString()
        val held = Db.connect().use { conn ->
            conn.prepareStatement("select indexname || ': ' || indexdef from pg_indexes where schemaname = ? and tablename = ? and indexname not like 'pkey%' order by 1").use { ps ->
                ps.setString(1, schema)
                ps.setString(2, table)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1).substringBefore(" ON ") + " ... " + rs.getString(1).substringAfter("USING ")) } }
            }
        }
        val told = if (stage == "applied") {
            "the schema is applied, and Marten's own check then says " + answer["afterApply"]["difference"].asString()
        } else {
            "stopped at **$stage** with " + answer["error"].asString() + (answer["sqlState"]?.takeUnless { it.isNull }?.let { " over " + it.asString() } ?: "") +
                ": " + answer["message"].asString().lineSequence().first()
        }
        assertEquals("apply", stage) { answer.toString() }
        assertEquals("42P07", answer["sqlState"].asString()) { answer.toString() }
        assertEquals(emptyList<String>(), held)
        val refused = assertThrows(InvalidDocumentException::class.java) { JvmStoreSchema.storeFor(shape, schema + "_jvm").storage.allObjects() }
        assertEquals(true, refused.message!!.contains("interop_search_same")) { refused.message }
        Results.line("interop-search-indexes", "- `$shape` (Marten ${DotnetHarness.martenVersion}): " + told + "; PostgreSQL holds the indexes " +
            held.ifEmpty { listOf("(none)") }.joinToString(" ; ") + ". The JVM refuses the configuration when the store is built.")
    }

    fun cases(): List<Arguments> = InteropShapes.search.flatMap { shape -> listOf("dotnet", "jvm").map { Arguments.of(shape, it) } }

    private fun schemaOf(shape: String, creator: String): String = InteropShapes.schemaFor(shape, "_calls_$creator")

    private fun document(kind: String, id: UUID, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        linkedMapOf<String, Any?>("kind" to kind, "id" to id.toString()).also { it.putAll(fields) }

    private fun search(name: String, term: String, tenant: String? = null): Map<String, Any?> =
        linkedMapOf<String, Any?>("name" to name, "term" to term).also { if (tenant != null) it["tenant"] = tenant }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    @ParameterizedTest(name = "{0}, in the schema {1} created")
    @MethodSource("cases")
    fun `Marten's search operators find what either runtime wrote, through the indexes either runtime built`(shape: String, creator: String) {
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        val unaccent = shape == InteropShapes.SEARCH_INDEXES_UNACCENT

        // the JVM's documents
        val jvmWhole = InteropSearchWhole(UUID.randomUUID(), "Annual figures")
        val jvmArticle = InteropSearchArticle(UUID.randomUUID(), "Quarterly figures", "The harvest was plentiful", 7, InteropSearchOrigin("Lyon"))
        val jvmInBodyOnly = InteropSearchArticle(UUID.randomUUID(), "Other matters", "No figures here", 8, InteropSearchOrigin("Turin"))
        val jvmAccented = InteropSearchArticle(UUID.randomUUID(), "Crème brûlée", "A dessert", 9, InteropSearchOrigin("Paris"))
        val jvmWeighted = InteropSearchWeighted(UUID.randomUUID(), "Dragonslayer", null, null, InteropSearchOrigin("Oslo"))
        val jvmDuplicated = InteropSearchDuplicated(UUID.randomUUID(), "Marguerite", "Gardening", "tardi")
        val jvmPost = InteropSearchPost(UUID.randomUUID(), "A note", "More", "Una nota", "Une note", "Editorial")
        val jvmGreen = InteropSearchTenant(UUID.randomUUID(), "Green figures")
        val jvmBlue = InteropSearchTenant(UUID.randomUUID(), "Blue figures")
        store.lightweightSession().use {
            it.store(jvmWhole, jvmArticle, jvmInBodyOnly, jvmAccented, jvmWeighted, jvmDuplicated, jvmPost)
            it.saveChanges()
        }
        store.lightweightSession("green").use { it.store(jvmGreen); it.saveChanges() }
        store.lightweightSession("blue").use { it.store(jvmBlue); it.saveChanges() }

        // .NET's documents, and its searches over both
        val netWhole = UUID.randomUUID()
        val netArticle = UUID.randomUUID()
        val netAccented = UUID.randomUUID()
        val netWeighted = UUID.randomUUID()
        val netDuplicated = UUID.randomUUID()
        val netPost = UUID.randomUUID()
        val netGreen = UUID.randomUUID()
        val request = mapOf(
            "documents" to listOf(
                document("whole", netWhole, "title" to "Monthly figures"),
                document("article", netArticle, "title" to "Weekly figures", "body" to "Nothing else", "number" to 1, "city" to "Lyon"),
                document("article", netAccented, "title" to "Crème caramel", "body" to "Another dessert", "number" to 2, "city" to "Nice"),
                document("weighted", netWeighted, "title" to "Dragonslayer of the north", "tagline" to "A saga", "city" to "Bergen"),
                document("duplicated", netDuplicated, "name" to "Marguerita", "title" to "Gardening at night", "later" to "tardi"),
                document("post", netPost, "englishText" to "An editorial note", "moreEnglish" to "More", "italianText" to "x", "frenchText" to "y", "subject" to "None"),
                document("tenant", netGreen, "title" to "More green figures", "tenant" to "green"),
            ),
            "searches" to listOf(
                search("whole-search", "figures"),
                search("article-search", "figures"),
                search("article-plain-italian", "lyon"),
                search("article-ngram-title", "figu"),
                search("article-ngram-city", "yon"),
                search("article-ngram-title", "creme"),
                search("weighted-plain", "dragonslayer"),
                search("duplicated-ngram-name", "margu"),
                search("duplicated-search", "gardening"),
                search("post-search", "editorial"),
                search("tenant-search", "figures", "green"),
            ),
        )
        val answers = DotnetHarness.run("search-calls", shape, schema, json.writeValueAsString(request))["searches"].items()

        fun found(at: Int): Set<String> {
            val answer = answers[at]
            assertNull(answer.textOrNull("error")) { answer.toString() }
            return answer["ids"].items().map { it.asString() }.toSet()
        }
        fun ids(vararg ids: UUID): Set<String> = ids.map { it.toString() }.toSet()

        // earlier runs of this test left their documents in the schema: each answer is read for this run's ids
        val mine = ids(jvmWhole.id, jvmArticle.id, jvmInBodyOnly.id, jvmAccented.id, jvmWeighted.id, jvmDuplicated.id, jvmPost.id, jvmGreen.id, jvmBlue.id,
            netWhole, netArticle, netAccented, netWeighted, netDuplicated, netPost, netGreen)
        fun ofThisRun(at: Int): Set<String> = found(at).intersect(mine)

        assertEquals(ids(jvmWhole.id, netWhole), ofThisRun(0), "the whole document")
        assertEquals(ids(jvmArticle.id, netArticle), ofThisRun(1), "the index is over the title: a word in the body alone is not found")
        assertEquals(ids(jvmArticle.id, netArticle), ofThisRun(2), "the italian index, over the title and the nested city")
        assertEquals(ids(jvmArticle.id, netArticle), ofThisRun(3), "trigrams of the title")
        assertEquals(ids(jvmArticle.id, netArticle), ofThisRun(4), "trigrams of the nested city")
        assertEquals(if (unaccent) ids(jvmAccented.id, netAccented) else emptySet(), ofThisRun(5), "the accents are taken off only under the setting")
        assertEquals(ids(jvmWeighted.id, netWeighted), ofThisRun(6), "the weighted index, with null members")
        assertEquals(ids(jvmDuplicated.id, netDuplicated), ofThisRun(7), "trigrams of a duplicated column")
        assertEquals(ids(jvmDuplicated.id, netDuplicated), ofThisRun(8), "a full-text index over a duplicated column and a member")
        assertEquals(ids(jvmPost.id, netPost), ofThisRun(9), "the members the annotation groups, the duplicated one among them")
        assertEquals(ids(jvmGreen.id, netGreen), ofThisRun(10), "one tenant's documents")

        // the JVM reads the same rows by SQL, with the expressions the indexes are over
        store.querySession().use { session ->
            val byTitle = session.query(InteropSearchArticle::class.java,
                "where to_tsvector('english', ((d.data ->> 'Title'))) @@ to_tsquery('english', ?)", "figures").map { it!!.id.toString() }.toSet()
            assertEquals(ids(jvmArticle.id, netArticle), byTitle.intersect(mine))
            val weighted = session.query(InteropSearchWeighted::class.java,
                "where (setweight(to_tsvector('english', coalesce(d.data ->> 'Title', '')), 'A') || " +
                    "setweight(to_tsvector('english', coalesce(d.data ->> 'Tagline', '')), 'B') || " +
                    "setweight(to_tsvector('english', coalesce(d.data -> 'Origin' ->> 'City', '')), 'C') || " +
                    "setweight(to_tsvector('english', coalesce(d.data ->> 'Description', '')), 'D')) @@ plainto_tsquery('english', ?)",
                "dragonslayer").map { it!!.id.toString() }.toSet()
            assertEquals(ids(jvmWeighted.id, netWeighted), weighted.intersect(mine))
        }

        Results.line("interop-search-indexes", "- `$shape`, in the schema $creator created (Marten ${DotnetHarness.martenVersion}): Marten's `Search`, `PlainTextSearch` " +
            "and `NgramSearch` found the JVM's documents and .NET's own through the full-text, weighted and ngram indexes; " +
            (if (unaccent) "under the unaccent setting `creme` found `Crème` from both runtimes." else "without the unaccent setting `creme` found no `Crème`."))
    }
}
