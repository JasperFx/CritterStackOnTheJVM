package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.sql.SQLException
import java.util.UUID

/**
 * Raw SQL that reads, both ways against released .NET Marten (#41), in one schema that .NET created. Each side wrote
 * half of the documents: a plain table (`InteropPatched`), a conjoined-tenancy table with a string id
 * (`InteropNote`), a hierarchy (`InteropVehicle`), a soft-deleted type (`InteropArchive`) and a Guid version
 * (`InteropContract`). The same query, with the same text and the same values, is then run by Marten's
 * `QueryAsync<T>(sql, …)` and `AdvancedSql` and by the JVM's `query(type, sql, …)` and `advancedSql`, on each kind of
 * session, and the rows are compared: the class each side built, the id, a member, and the members each fills from a
 * column.
 *
 * The tests also pin what Marten 10.7.0 does where the source left a question (`docs/marten/RAW_SQL.md`, "Measured
 * against Marten 10.7.0"): no tenant, soft-delete or class filter on a query by SQL, a sub-class asked for over a
 * row of another class, and the columns advanced SQL reads a document from on each kind of session.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RawSqlInteropTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_raw_sql")
    private lateinit var store: DocumentStore
    private val json = DotnetHarness.json

    private val patchedA = UUID.randomUUID()
    private val patchedB = UUID.randomUUID()
    private val patchedC = UUID.randomUUID()
    private val patchedD = UUID.randomUUID()
    private val volvo = UUID.randomUUID()
    private val scania = UUID.randomUUID()
    private val setra = UUID.randomUUID()
    private val man = UUID.randomUUID()
    private val keptDotnet = UUID.randomUUID()
    private val goneDotnet = UUID.randomUUID()
    private val keptJvm = UUID.randomUUID()
    private val goneJvm = UUID.randomUUID()
    private val contractDotnet = UUID.randomUUID()
    private val contractJvm = UUID.randomUUID()

    private fun doc(id: Any, text: String, number: Int = 0, kind: String? = null): Map<String, Any?> =
        mapOf("id" to id.toString(), "text" to text, "number" to number, "kind" to kind).filterValues { it != null }

    private fun bulk(kind: String, documents: List<Map<String, Any?>>, tenant: String? = null): Map<String, Any?> =
        mapOf("kind" to kind, "mode" to "InsertsOnly", "tenant" to tenant, "documents" to documents)

    @BeforeAll
    fun bothSidesWriteTheirHalf() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())

        val written = DotnetHarness.run("bulk-calls", shape, schema, json.writeValueAsString(mapOf("read" to emptyList<Any>(), "calls" to listOf(
            bulk("patched", listOf(doc(patchedA, "sql-a", 1), doc(patchedC, "sql-c", 3))),
            bulk("note", listOf(doc("note-1-red-dotnet", "red, from dotnet")), tenant = "red"),
            bulk("note", listOf(doc("note-3-blue-dotnet", "blue, from dotnet")), tenant = "blue"),
            bulk("vehicle", listOf(doc(volvo, "Volvo", kind = "vehicle"), doc(scania, "Scania", 3, kind = "truck"))),
            bulk("archive", listOf(doc(keptDotnet, "kept by dotnet"), doc(goneDotnet, "gone, from dotnet"))),
            bulk("contract", listOf(doc(contractDotnet, "terms from dotnet"))),
        ))))
        for (call in written["calls"].items()) assertNull(call.get("error"), "the .NET write failed: $call")

        store.lightweightSession().use { session ->
            session.store(InteropPatched(id = patchedB, name = "sql-b", count = 2), InteropPatched(id = patchedD, name = "sql-d", count = 4))
            session.store(InteropBus().also { it.id = setra; it.make = "Setra"; it.seats = 50 }, InteropTruck().also { it.id = man; it.make = "MAN"; it.axles = 2 })
            session.store(InteropArchive(id = keptJvm, title = "kept by the jvm"), InteropArchive(id = goneJvm, title = "gone, from the jvm"))
            session.store(InteropContract(id = contractJvm, terms = "terms from the jvm"))
            session.saveChanges()
            session.delete(InteropArchive::class.java, goneDotnet)
            session.delete(InteropArchive::class.java, goneJvm)
            session.saveChanges()
        }
        store.lightweightSession("red").use { it.store(InteropNote("note-2-red-jvm", "red, from the jvm")); it.saveChanges() }
        store.lightweightSession("blue").use { it.store(InteropNote("note-4-blue-jvm", "blue, from the jvm")); it.saveChanges() }
    }

    // ---------------------------------------------------------------- one query, as both sides take it

    private class Q(
        val name: String,
        val kind: String,
        val sql: String,
        val parameters: List<Any?> = emptyList(),
        val api: String = "query",
        val session: String = "lightweight",
        val tenant: String? = null,
        val placeholder: Char? = null,
        val named: String? = null,
    )

    /** A row as both sides report it. */
    private data class Row(val type: String, val id: String? = null, val text: String? = null, val deleted: Boolean? = null,
        val version: String? = null, val value: String? = null, val count: Long? = null)

    private data class Answer(val rows: List<Row>?, val error: String? = null, val sqlState: String? = null, val message: String? = null) {
        fun summary(): String = if (rows != null) rows.joinToString(", ", "rows: ") { it.text ?: it.value ?: it.type } else "error: $error" + (sqlState?.let { " $it" } ?: "")
    }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    private fun dotnet(queries: List<Q>): Map<String, Answer> {
        val request = queries.map { q ->
            mapOf("name" to q.name, "kind" to q.kind, "sql" to q.sql, "api" to q.api, "session" to q.session, "tenant" to q.tenant,
                "placeholder" to q.placeholder?.toString(), "named" to q.named?.let { mapOf("text" to it) },
                "parameters" to q.parameters.map { if (it is UUID) mapOf("guid" to it.toString()) else it }).filterValues { it != null }
        }
        val answer = DotnetHarness.run("sql-calls", shape, schema, json.writeValueAsString(mapOf("queries" to request)))
        return answer["queries"].items().associate { node ->
            val rows = node.get("rows")?.takeUnless { it.isNull }?.items()?.map { r ->
                Row(r["type"].asString(), r.textOrNull("id"), r.textOrNull("text"), r.get("deleted")?.takeUnless { it.isNull }?.asBoolean(),
                    r.textOrNull("version"), r.textOrNull("value"), r.get("count")?.takeUnless { it.isNull }?.asLong())
            }
            node["name"].asString() to Answer(rows, node.textOrNull("error"), node.textOrNull("sqlState"), node.textOrNull("message"))
        }
    }

    private fun typeOf(kind: String): Class<*> = when (kind) {
        "patched" -> InteropPatched::class.java
        "note" -> InteropNote::class.java
        "vehicle" -> InteropVehicle::class.java
        "truck" -> InteropTruck::class.java
        "bus" -> InteropBus::class.java
        "archive" -> InteropArchive::class.java
        "contract" -> InteropContract::class.java
        "string" -> String::class.java
        "int" -> Int::class.javaObjectType
        "long" -> Long::class.javaObjectType
        "guid" -> UUID::class.java
        else -> throw IllegalArgumentException(kind)
    }

    /** A JVM row under the names .NET reports: the class's simple name, and .NET's names for the scalars. */
    private fun row(value: Any?, count: Long?): Row = when (value) {
        null -> Row("null", count = count)
        is InteropPatched -> Row(value.javaClass.simpleName, value.id.toString(), value.name, count = count)
        is InteropNote -> Row(value.javaClass.simpleName, value.id, value.text, count = count)
        is InteropVehicle -> Row(value.javaClass.simpleName, value.id.toString(), value.make, count = count)
        is InteropArchive -> Row(value.javaClass.simpleName, value.id.toString(), value.title, deleted = value.deleted, count = count)
        is InteropContract -> Row(value.javaClass.simpleName, value.id.toString(), value.terms, version = value.version.toString(), count = count)
        is String -> Row("String", value = value, count = count)
        is Int -> Row("Int32", value = value.toString(), count = count)
        is Long -> Row("Int64", value = value.toString(), count = count)
        is UUID -> Row("Guid", value = value.toString(), count = count)
        else -> throw IllegalArgumentException(value.javaClass.name)
    }

    private fun open(q: Q): QuerySession = when (q.session) {
        "lightweight" -> if (q.tenant == null) store.lightweightSession() else store.lightweightSession(q.tenant)
        "identity" -> if (q.tenant == null) store.identitySession() else store.identitySession(q.tenant)
        "query" -> if (q.tenant == null) store.querySession() else store.querySession(q.tenant)
        else -> throw IllegalArgumentException(q.session)
    }

    private fun jvm(q: Q): Answer = try {
        open(q).use { session ->
            val type = typeOf(q.kind)
            val parameters = q.parameters.toTypedArray()
            Answer(when (q.api) {
                "query" -> when {
                    q.named != null -> session.query(type, q.sql, mapOf("text" to q.named))
                    q.placeholder != null -> session.query(type, q.placeholder, q.sql, *parameters)
                    else -> session.query(type, q.sql, *parameters)
                }.map { row(it, null) }
                "advanced" -> session.advancedSql.query(type, q.sql, *parameters).map { row(it, null) }
                "advanced-with-count" -> session.advancedSql.query(type, Long::class.javaObjectType, q.sql, *parameters).map { row(it.first, it.second) }
                "stream" -> session.advancedSql.stream(type, q.sql, *parameters).use { it.toList() }.map { row(it, null) }
                else -> throw IllegalArgumentException(q.api)
            })
        }
    } catch (e: Exception) {
        var at: Throwable? = e
        var state: String? = null
        while (at != null && state == null) { state = (at as? SQLException)?.sqlState; at = at.cause }
        Answer(null, e.javaClass.simpleName, state, e.message)
    }

    private fun jvm(queries: List<Q>): Map<String, Answer> = queries.associate { it.name to jvm(it) }

    /** Both sides answered every query with rows, and with the same rows. */
    private fun sameRows(queries: List<Q>): Map<String, List<Row>> {
        val theirs = dotnet(queries)
        val ours = jvm(queries)
        for (q in queries) {
            assertNotNull(theirs.getValue(q.name).rows, "${q.name}: .NET failed with ${theirs.getValue(q.name)}")
            assertNotNull(ours.getValue(q.name).rows, "${q.name}: the JVM failed with ${ours.getValue(q.name)}")
            assertEquals(theirs.getValue(q.name).rows, ours.getValue(q.name).rows, q.name)
        }
        return queries.associate { it.name to ours.getValue(it.name).rows!! }
    }

    private val patched get() = "$schema.mt_doc_interoppatched"
    private val vehicles get() = "$schema.mt_doc_interopvehicle"
    private val contracts get() = "$schema.mt_doc_interopcontract"

    // ---------------------------------------------------------------- the same documents, whichever side asks

    @ParameterizedTest
    @ValueSource(strings = ["lightweight", "identity", "query"])
    fun a_query_by_sql_returns_the_same_rows_on_both_sides(session: String) {
        val rows = sameRows(listOf(
            Q("a fragment that starts with where", "patched", "where data ->> 'Name' like ? order by data ->> 'Name'", listOf("sql-%"), session = session),
            Q("a fragment in capitals", "patched", "WHERE data ->> 'Name' = ?", listOf("sql-b"), session = session),
            Q("a bare condition", "patched", "data ->> 'Name' = ?", listOf("sql-c"), session = session),
            Q("an order by alone", "patched", "order by data ->> 'Name' desc", session = session),
            Q("the alias of the table", "patched", "where d.id = ?", listOf(patchedD), session = session),
            Q("another placeholder", "patched", "where data ->> 'Name' = ^", listOf("sql-a"), session = session, placeholder = '^'),
            Q("a named parameter", "patched", "where data ->> 'Name' = :text", session = session, named = "sql-c"),
            Q("a named parameter twice", "patched", "where data ->> 'Name' = :text or data ->> 'Alias' = :text", session = session, named = "sql-d"),
            Q("a whole select", "patched", "select data from $patched where data ->> 'Name' = ?", listOf("sql-b"), session = session), // sql-gate: this test's own schema name
            Q("a with and a select", "patched", session = session,
                sql = "with q as (select data from $patched where data ->> 'Name' like 'sql-%') select data from q order by data ->> 'Name'"), // sql-gate: this test's own schema name
            Q("a count", "long", "select count(*) from $patched", session = session), // sql-gate: this test's own schema name
            Q("strings", "string", "select data ->> 'Name' from $patched order by 1", session = session), // sql-gate: this test's own schema name
            Q("ints", "int", "select (data ->> 'Count')::int from $patched order by 1", session = session), // sql-gate: this test's own schema name
            Q("guids", "guid", "select id from $patched order by data ->> 'Name'", session = session), // sql-gate: this test's own schema name
            Q("a version member", "contract", "order by d.data ->> 'Terms'", session = session),
        ))
        assertEquals(listOf("sql-a", "sql-b", "sql-c", "sql-d"), rows.getValue("a fragment that starts with where").map { it.text })
        assertEquals(listOf("sql-d", "sql-c", "sql-b", "sql-a"), rows.getValue("an order by alone").map { it.text })
        assertEquals(listOf(patchedD.toString()), rows.getValue("the alias of the table").map { it.id })
        assertEquals(listOf("sql-c"), rows.getValue("a named parameter").map { it.text })
        assertEquals(listOf("4"), rows.getValue("a count").map { it.value })
        assertEquals(listOf("1", "2", "3", "4"), rows.getValue("ints").map { it.value })
        assertEquals(listOf(patchedA, patchedB, patchedC, patchedD).map { it.toString() }, rows.getValue("guids").map { it.value })
        assertEquals(listOf("terms from dotnet", "terms from the jvm"), rows.getValue("a version member").map { it.text })
    }

    @ParameterizedTest
    @ValueSource(strings = ["lightweight", "identity", "query"])
    fun neither_side_adds_a_tenant_filter_to_a_query_by_sql(session: String) {
        val rows = sameRows(listOf(
            Q("every tenant", "note", "order by d.id", session = session, tenant = "red"),
            Q("the session's tenant, asked for", "note", "where d.tenant_id = ? order by d.id", listOf("red"), session = session, tenant = "red"),
        ))
        assertEquals(listOf("note-1-red-dotnet", "note-2-red-jvm", "note-3-blue-dotnet", "note-4-blue-jvm"), rows.getValue("every tenant").map { it.id },
            "a session for the tenant red reads the tenant blue's documents too")
        assertEquals(listOf("note-1-red-dotnet", "note-2-red-jvm"), rows.getValue("the session's tenant, asked for").map { it.id })
    }

    @ParameterizedTest
    @ValueSource(strings = ["lightweight", "identity", "query"])
    fun neither_side_adds_a_soft_delete_filter_to_a_query_by_sql(session: String) {
        val rows = sameRows(listOf(
            Q("deleted or not", "archive", "order by d.data ->> 'Title'", session = session),
            Q("the live ones, asked for", "archive", "where d.mt_deleted = false order by d.data ->> 'Title'", session = session),
        ))
        assertEquals(listOf("gone, from dotnet" to true, "gone, from the jvm" to true, "kept by dotnet" to false, "kept by the jvm" to false),
            rows.getValue("deleted or not").map { it.text to it.deleted })
        assertEquals(listOf("kept by dotnet", "kept by the jvm"), rows.getValue("the live ones, asked for").map { it.text })
    }

    @ParameterizedTest
    @ValueSource(strings = ["lightweight", "identity", "query"])
    fun neither_side_filters_a_hierarchy_by_class_in_a_query_by_sql(session: String) {
        val truck = store.mappingFor(InteropVehicle::class.java).aliasFor(InteropTruck::class.java)
        val rows = sameRows(listOf(
            Q("the root type", "vehicle", "order by d.data ->> 'Make'", session = session),
            Q("a sub-class, by its type column", "truck", "where d.mt_doc_type = ? order by d.data ->> 'Make'", listOf(truck), session = session),
        ))
        assertEquals(listOf("MAN" to "InteropTruck", "Scania" to "InteropTruck", "Setra" to "InteropBus", "Volvo" to "InteropVehicle"),
            rows.getValue("the root type").map { it.text to it.type })
        assertEquals(listOf("MAN", "Scania"), rows.getValue("a sub-class, by its type column").map { it.text })
    }

    /**
     * A sub-class asked for with a fragment that matches rows of other classes: neither side filters, so neither can
     * give a list of that sub-class. What each does is pinned here.
     */
    @Test
    fun a_sub_class_asked_for_over_another_classs_row_fails_on_both_sides() {
        val queries = listOf("lightweight", "identity", "query").flatMap { session ->
            listOf(
                Q("$session: a truck over every row", "truck", "order by d.data ->> 'Make'", session = session),
                Q("$session: a bus over a truck's row", "bus", "where d.data ->> 'Make' = ?", listOf("Scania"), session = session),
            )
        }
        val theirs = dotnet(queries).mapValues { it.value.summary() }
        val ours = jvm(queries).mapValues { it.value.summary() }
        assertEquals(queries.associate { it.name to "error: ClassCastException" }, ours)
        assertEquals(queries.associate { it.name to "error: System.InvalidCastException" }, theirs)
    }

    // ---------------------------------------------------------------- advanced SQL

    /**
     * Each kind of session runs the SQL Marten takes on that kind: `id, data, …` on a lightweight and an identity-map
     * session, and `data, …` with no id on a query session (pinned in the next test). The JVM takes the same text.
     */
    @ParameterizedTest
    @ValueSource(strings = ["lightweight", "identity", "query"])
    fun advanced_sql_returns_the_same_rows_on_both_sides(session: String) {
        val document = if (session == "query") "data" else "id, data"
        val rows = sameRows(listOf(
            Q("documents", "patched", "select $document from $patched order by data ->> 'Name'", api = "advanced", session = session), // sql-gate: this test's own column list and schema name
            Q("a document and a count", "patched", api = "advanced-with-count", session = session, parameters = listOf("sql-%"), sql = // sql-gate: next line
                "select row($document), row(count(*) over()) from $patched where data ->> 'Name' like ? order by data ->> 'Name' limit 2"), // sql-gate: this test's own column list and schema name
            Q("a stream", "patched", "select $document from $patched order by data ->> 'Name' desc", api = "stream", session = session), // sql-gate: this test's own column list and schema name
            Q("a scalar", "string", "select data ->> ? from $patched order by 1 limit 1", listOf("Name"), api = "advanced", session = session), // sql-gate: this test's own schema name
        ))
        assertEquals(listOf("sql-a", "sql-b", "sql-c", "sql-d"), rows.getValue("documents").map { it.text })
        assertEquals(listOf("sql-a" to 4L, "sql-b" to 4L), rows.getValue("a document and a count").map { it.text to it.count })
        assertEquals(listOf("sql-d", "sql-c", "sql-b", "sql-a"), rows.getValue("a stream").map { it.text })
        assertEquals(listOf("sql-a"), rows.getValue("a scalar").map { it.value })
    }

    /**
     * The columns a document is read from, by the kind of session. Marten 10.7.0 reads `id, data` and then the
     * columns its selector reads on a lightweight and an identity-map session, and `data` and those columns, with no
     * `id`, on a query session; each fails on the other's list. The JVM reads either list on every kind of session,
     * so the text Marten takes on a kind of session is one the JVM takes on that kind. Marten's half is pinned here.
     */
    @Test
    fun the_columns_advanced_sql_reads_a_document_from() {
        val sessions = listOf("lightweight", "identity", "query")
        val lists = listOf("id, data, mt_version", "id, data", "data, mt_version", "data")
        val hierarchies = listOf("id, data, mt_doc_type", "data, mt_doc_type")
        val queries = sessions.flatMap { session ->
            lists.map { columns ->
                Q("$session: $columns", "contract", "select $columns from $contracts order by data ->> 'Terms'", api = "advanced", session = session) // sql-gate: this test's own column lists and schema name
            } + hierarchies.map { columns ->
                Q("$session: $columns", "vehicle", "select $columns from $vehicles order by data ->> 'Make'", api = "advanced", session = session) // sql-gate: this test's own column lists and schema name
            }
        }
        val theirs = dotnet(queries)
        val ours = jvm(queries)
        fun Answer.outcome(): String = if (rows != null) summary() else "error"

        val both = "rows: terms from dotnet, terms from the jvm"
        val everyClass = "rows: MAN, Scania, Setra, Volvo"
        val withTheId = mapOf("id, data, mt_version" to both, "id, data" to "error", "data, mt_version" to "error", "data" to "error",
            "id, data, mt_doc_type" to everyClass, "data, mt_doc_type" to "error")
        val withoutTheId = mapOf("id, data, mt_version" to "error", "id, data" to "error", "data, mt_version" to both, "data" to "error",
            "id, data, mt_doc_type" to "error", "data, mt_doc_type" to everyClass)
        val either = mapOf("id, data, mt_version" to both, "id, data" to "error", "data, mt_version" to both, "data" to "error",
            "id, data, mt_doc_type" to everyClass, "data, mt_doc_type" to everyClass)

        assertEquals(sessions.flatMap { session -> either.map { "$session: ${it.key}" to it.value } }.toMap(), ours.mapValues { it.value.outcome() })
        for (name in ours.keys) if (ours.getValue(name).rows == null) assertEquals("IllegalArgumentException", ours.getValue(name).error, name)

        val marten = sessions.flatMap { session -> (if (session == "query") withoutTheId else withTheId).map { "$session: ${it.key}" to it.value } }.toMap()
        assertEquals(marten, theirs.mapValues { it.value.outcome() }, "Marten ${DotnetHarness.martenVersion}")

        // every text Marten reads on a kind of session, the JVM reads on that kind, to the same rows: the version
        // member from its column, the class from its column
        for ((name, outcome) in marten) if (outcome != "error") assertEquals(theirs.getValue(name).rows, ours.getValue(name).rows, name)
        assertTrue(ours.getValue("query: data, mt_version").rows!!.none { it.version == UUID(0L, 0L).toString() })
    }

    // ---------------------------------------------------------------- sequences

    @Test
    fun both_sides_draw_from_one_sequence() {
        TestDataSource().connection.use { c ->
            c.createStatement().use {
                it.execute("create sequence $schema.interop_seq start 1") // sql-gate: this test's own schema name
                it.execute("create sequence $schema.\"Interop Seq\" start 1") // sql-gate: this test's own schema name
            }
        }
        fun dotnetDraws(vararg draws: Map<String, Any?>): List<JsonNode> =
            DotnetHarness.run("sql-calls", shape, schema, json.writeValueAsString(mapOf("sequences" to draws.toList())))["sequences"].items()

        store.querySession().use { session ->
            assertEquals(1, session.nextSequenceValue("$schema.interop_seq"))
            val theirs = dotnetDraws(
                mapOf("name" to "$schema.interop_seq"), mapOf("name" to "interop_seq", "schema" to schema), mapOf("name" to "$schema.interop_seq", "long" to true))
            assertEquals(listOf(2L, 3L, 4L), theirs.map { it["value"].asLong() }, theirs.toString())
            assertEquals(5L, session.nextSequenceValueAsLong(DbObjectName(schema, "interop_seq")))

            // a name that needs quotes: the text form carries them, on both sides
            assertEquals(1, session.nextSequenceValue("$schema.\"Interop Seq\""))
            val quoted = dotnetDraws(mapOf("name" to "$schema.\"Interop Seq\""), mapOf("name" to "Interop Seq", "schema" to schema))
            // an object name quotes its parts on both sides (measured: Weasel's qualified name carries the quotes)
            assertEquals(listOf(2L, 3L), quoted.map { it["value"].asLong() }, quoted.toString())
            assertEquals(4, session.nextSequenceValue(DbObjectName(schema, "Interop Seq")))
        }
    }
}
