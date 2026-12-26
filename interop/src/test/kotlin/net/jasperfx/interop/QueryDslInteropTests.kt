package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.marten.testing.queries.MartenLinqAnswer
import net.jasperfx.marten.testing.queries.MartenLinqAnswers
import net.jasperfx.marten.testing.queries.QueryAnswer
import net.jasperfx.marten.testing.queries.QueryComparison
import net.jasperfx.marten.testing.queries.QueryFixtures
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode

/**
 * The query DSL spike (#28) against released .NET Marten: the same query, written in C# for Marten's LINQ and in
 * Kotlin for the spike's API, gives **the same statement and the same rows**. The statement is the one Marten's
 * `ToCommand()` gives, printed by the console's `linq-calls`; the two are set side by side with only what the drivers
 * differ in brought together ([QueryComparison.asMartenWritesIt]: `:p0` for `?`, and Marten's closing `;`).
 *
 * Three schemas: one the JVM's document storage created and wrote, which both runtimes then query; one Marten created
 * and wrote, which both query; and one of the JVM's with enums stored as strings. The queries are the catalogue in
 * [QueryFixtures.queries], whose names are the keys of the console's `LinqQueries`.
 *
 * The statement is compared whole, select list included, in a query session, which is the kind of session Marten's
 * `select d.data` belongs to.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueryDslInteropTests {
    private val jvmSchema = "interop_query_dsl_jvm"
    private val dotnetSchema = "interop_query_dsl_dotnet"
    private val stringsSchema = "interop_query_dsl_strings"

    /** The schema the kept answers were printed in: the console's answer is kept as it wrote it. */
    private val keptSchema = "interop_query_dsl_kept"
    private val json = DotnetHarness.json
    private val stores = ArrayList<DocumentStore>()

    private lateinit var jvmStore: DocumentStore
    private lateinit var dotnetStore: DocumentStore
    private lateinit var stringsStore: DocumentStore

    private fun store(schema: String, enumsAsStrings: Boolean = false): DocumentStore {
        val options = StoreOptions.builder(TestDataSource()).databaseSchemaName(schema)
        if (enumsAsStrings) options.serialization { it.enumStorage(EnumStorage.AS_STRING) }
        return QueryFixtures.configure(options).buildStore().also { stores.add(it) }
    }

    private fun dropSchema(schema: String) = TestDataSource().connection.use { c ->
        c.createStatement().use { it.execute("drop schema if exists $schema cascade") } // sql-gate: a schema name written in this test
    }

    @BeforeAll
    fun bothSidesWriteTheirDocuments() {
        DotnetHarness.assumeAvailable()
        for (schema in listOf(jvmSchema, stringsSchema)) dropSchema(schema)
        jvmStore = store(jvmSchema).also { QueryFixtures.seed(it) }
        stringsStore = store(stringsSchema, enumsAsStrings = true).also { QueryFixtures.seed(it) }
        // Marten writes its own: `seed` drops the schema, creates the tables and stores the same documents
        marten(dotnetSchema, seed = true, queries = listOf("all"))
        dotnetStore = store(dotnetSchema)
    }

    @AfterAll
    fun closeTheStores() {
        for (store in stores) store.close()
    }

    private fun marten(
        schema: String, seed: Boolean = false, enumsAsStrings: Boolean = false, queries: List<String>? = null, rows: String? = null, session: String = "query",
    ): JsonNode =
        DotnetHarness.run("linq-calls", schema = schema, input = json.writeValueAsString(mapOf(
            "seed" to seed, "enumsAsStrings" to enumsAsStrings, "queries" to queries, "tenant" to QueryFixtures.TENANT, "session" to session, "rows" to rows,
        ).filterValues { it != null }))

    private fun jvm(store: DocumentStore, name: String): QueryAnswer {
        val query = QueryFixtures.queries().getValue(name)
        val session = if (QueryFixtures.inTenant(name)) store.querySession(QueryFixtures.TENANT) else store.querySession()
        return session.use { QueryFixtures.answer(query(it)) }
    }

    private fun rows(name: String, rows: List<String>): List<String> = if (QueryFixtures.ordered(name)) rows else rows.sorted()

    /** Every query of the catalogue in [schema]: the statement, the parameters and the rows of both runtimes. */
    private fun compare(store: DocumentStore, schema: String, enumsAsStrings: Boolean = false): List<String> {
        val names = QueryFixtures.queries().keys.toList()
        val martens = MartenLinqAnswers.read(marten(schema, enumsAsStrings = enumsAsStrings, queries = names).also(::assertNoErrors), schema)
        val differences = ArrayList<String>()
        for (name in names) {
            val theirs = martens.getValue(name)
            val ours = try {
                jvm(store, name)
            } catch (e: Exception) {
                differences += "$name: the JVM failed: $e"
                continue
            }
            differences += differencesOf(name, theirs, ours, store, schema)
        }
        return differences
    }

    private fun differencesOf(name: String, theirs: MartenLinqAnswer, ours: QueryAnswer, store: DocumentStore, schema: String): List<String> =
        QueryComparison.differences(name, theirs, schema, ours, store.serializer, idsOnly = false)

    private fun assertNoErrors(output: JsonNode) {
        val failed = output["answers"].items().filter { it.get("error") != null }
        assertTrue(failed.isEmpty(), "Marten failed ${failed.size} of the queries: $failed")
    }

    // ---------------------------------------------------------------- the three canonical queries

    /**
     * The spike's three canonical queries (a nested member comparison, a child-collection `any`, a flat `select`),
     * over documents the JVM's storage wrote: the statement of each runtime and the rows of each, written to
     * `build/spike-results/query-dsl-interop.md`, which the findings quote.
     */
    @Test
    fun `the three canonical queries are Marten's statements and Marten's rows over documents the JVM wrote`() {
        val names = listOf("nested-gt", "any-gt", "select-flat")
        val martens = MartenLinqAnswers.read(marten(jvmSchema, queries = names).also(::assertNoErrors), jvmSchema)
        Results.line("query-dsl-interop", "Marten ${DotnetHarness.martenVersion} and the JVM over the documents the JVM's storage wrote, schema `$jvmSchema`:")
        for (name in names) {
            val theirs = martens.getValue(name)
            val ours = jvm(jvmStore, name)
            Results.line("query-dsl-interop", "")
            Results.line("query-dsl-interop", "- `$name`")
            Results.line("query-dsl-interop", "  - Marten: `${theirs.sql(jvmSchema)}` with ${theirs.parameters}")
            Results.line("query-dsl-interop", "  - JVM: `${ours.command.sql}` with ${QueryComparison.parameters(ours.command)}")
            Results.line("query-dsl-interop", "  - Marten's rows (${theirs.rows.size}): ${summary(theirs.rows)}")
            Results.line("query-dsl-interop", "  - the JVM's rows (${ours.rows.size}): ${summary(QueryComparison.rows(jvmStore.serializer, ours.rows))}")
            assertEquals(emptyList<String>(), differencesOf(name, theirs, ours, jvmStore, jvmSchema))
            assertTrue(ours.rows.isNotEmpty(), "$name found nothing, which compares nothing")
        }
    }

    /** A row as the findings quote it: the whole of a projection's row, the id and number of a document. */
    private fun summary(rows: List<String>): String = rows.sorted().joinToString(", ") { row ->
        val node = json.readTree(row)
        if (node.has("id")) "${node["id"].asString().takeLast(1)}:${node["number"]}" else row
    }

    // ---------------------------------------------------------------- the whole catalogue, both ways

    @Test
    fun `every query of the catalogue is the same statement and the same rows over documents the JVM wrote`() {
        val differences = compare(jvmStore, jvmSchema)
        Results.line("query-dsl-interop", "")
        Results.line("query-dsl-interop", "${QueryFixtures.queries().size} queries over the JVM's documents: ${differences.size} differences")
        assertEquals(emptyList<String>(), differences)
    }

    @Test
    fun `every query of the catalogue is the same statement and the same rows over documents Marten wrote`() {
        val differences = compare(dotnetStore, dotnetSchema)
        Results.line("query-dsl-interop", "${QueryFixtures.queries().size} queries over Marten's documents: ${differences.size} differences")
        assertEquals(emptyList<String>(), differences)
    }

    @Test
    fun `every query of the catalogue is the same statement and the same rows with enums stored as strings`() {
        val differences = compare(stringsStore, stringsSchema, enumsAsStrings = true)
        Results.line("query-dsl-interop", "${QueryFixtures.queries().size} queries with enums stored as strings: ${differences.size} differences")
        assertEquals(emptyList<String>(), differences)
    }

    // ---------------------------------------------------------------- the select list by the kind of session

    /**
     * The one part of a statement that is the storage's and not the query's: the select list of a document query.
     * Marten has a list for each kind of session (a session that tracks documents also selects `d.id`); the JVM's
     * document storage (#34) has one, which is Marten's query-session list, and reads the id from the document. So
     * in a lightweight or an identity session the JVM's statement differs from Marten's by `d.id, ` and by nothing
     * else. Pinned here so that a change on either side is seen; the storage is not the spike's to change.
     */
    @Test
    fun `in a session that tracks documents Marten also selects the id, which the JVM's storage does not`() {
        val names = listOf("nested-gt", "dog-where", "both-where", "select-flat")
        Results.line("query-dsl-interop", "")
        for (kind in listOf("lightweight", "identity")) {
            val martens = MartenLinqAnswers.read(marten(jvmSchema, queries = names, session = kind).also(::assertNoErrors), jvmSchema)
            for (name in names) {
                val theirs = martens.getValue(name).sql(jvmSchema)
                val ours = (if (QueryFixtures.inTenant(name)) open(kind, QueryFixtures.TENANT) else open(kind, null)).use {
                    QueryFixtures.answer(QueryFixtures.queries().getValue(name)(it))
                }
                val mine = QueryComparison.asMartenWritesIt(ours.command.sql)
                if (name == "select-flat") {
                    assertEquals(theirs, mine, "a projection selects no document: the same statement in a $kind session")
                } else {
                    assertTrue(theirs.startsWith("select d.id, d.data"), theirs)
                    assertEquals(theirs, mine.replaceFirst("select d.data", "select d.id, d.data"), "$name in a $kind session")
                    assertEquals(martens.getValue(name).rows.sorted(), QueryComparison.rows(jvmStore.serializer, ours.rows).sorted(), "$name in a $kind session")
                }
            }
            val martenColumns = martens.getValue("nested-gt").sql(jvmSchema).substringBefore(" from ").removePrefix("select ")
            val jvmColumns = jvm(jvmStore, "nested-gt").command.sql.substringBefore(" from ").removePrefix("select ")
            Results.line("query-dsl-interop", "$kind session, `nested-gt`: Marten reads the columns `$martenColumns`, the JVM `$jvmColumns`")
        }
    }

    private fun open(kind: String, tenant: String?): net.jasperfx.marten.QuerySession = when (kind) {
        "lightweight" -> if (tenant == null) jvmStore.lightweightSession() else jvmStore.lightweightSession(tenant)
        else -> if (tenant == null) jvmStore.identitySession() else jvmStore.identitySession(tenant)
    }

    // ---------------------------------------------------------------- the kept answers

    /**
     * `:marten:test` compares the JVM's statements with Marten's where there is no .NET: against the answers kept
     * under `marten-10-linq/queries.json`. They are what the console answers today. When this fails, the console's
     * queries or Marten changed: copy the console's new answer over the kept one, as `interop/README.md` says.
     */
    @Test
    fun `the kept answers are what Marten answers`() {
        val names = QueryFixtures.queries().keys.toList()
        val answered = marten(keptSchema, seed = true, queries = names, rows = "ids").also(::assertNoErrors)
        val live = MartenLinqAnswers.read(answered, keptSchema)
        val kept = MartenLinqAnswers.kept()
        assertEquals(names, kept.keys.toList(), "the kept answers are for other queries than the catalogue's")
        for (name in names) {
            assertEquals(live.getValue(name).sql("{schema}"), kept.getValue(name).sql("{schema}"), name)
            assertEquals(live.getValue(name).parameters, kept.getValue(name).parameters, name)
            assertEquals(rows(name, live.getValue(name).rows), rows(name, kept.getValue(name).rows), name)
        }
        assertEquals(answered["martenVersion"].asString(), MartenLinqAnswers.keptMartenVersion())
    }

    /** The query forms the console knows and the JVM has no form for are named in the findings, not dropped silently. */
    @Test
    fun `the console's queries with no JVM form are the ones the findings name`() {
        val console = marten(dotnetSchema, queries = listOf("all"))["names"].items().map { it.asString() }.toSet()
        assertEquals(setOf("select-anonymous", "tags-any-eq"), console - QueryFixtures.queries().keys)
        assertEquals(emptySet<String>(), QueryFixtures.queries().keys - console)
    }
}
