package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Inline flat tables with a released .NET Marten on the same schema, both ways (#50), for Guid stream ids, string keys
 * and enums held as names: a row per stream with a column for each kind of value, and a row per member of the event.
 *
 * The same saves are made four times: by Marten alone, by the JVM alone, and by both in turn, Marten first and the JVM
 * first. After every save the rows of both tables are the same in all four. That the table and the functions are
 * the same is `SchemaParityTests`, for the same shapes.
 */
class FlatTableInteropTests {
    private val file = "flat-tables-interop"

    private class Run(val name: String, keyed: Boolean, val martenWrites: (Int) -> Boolean) {
        val prefix = "f" + UUID.randomUUID().toString().replace("-", "") + "-"
        val streams: List<String> = (0..1).map { UUID.randomUUID().toString().let { id -> if (keyed) "o'k-$id" else id } }
        val rows = ArrayList<List<String>>()
        val requests = ArrayList<Int>()

        fun plain(row: String): String = streams.foldIndexed(row.replace(prefix, "")) { n, text, stream -> text.replace(stream, "stream $n") }

        val a = prefix + "a"
        val b = prefix + "b"
        private fun money(text: String) = BigDecimal(text)
        private val opened = FlatOpened(a, 5, 1L shl 40, money("12.50"), 0.25, true, FlatState.OnHold, FlatState.Open,
            LocalDateTime.of(2026, 12, 26, 9, 8, 7, 654_321_000), OffsetDateTime.of(2026, 12, 26, 9, 8, 7, 0, ZoneOffset.UTC),
            LocalDate.of(2026, 12, 26), FlatCode(42), FlatPlace("Oslo's", 3), "it's a note")

        /** Each save as its events, by the index of their stream. */
        val saves: List<List<Pair<Int, Any>>> = listOf(
            listOf(0 to opened, 1 to opened.copy(account = b, count = 1, before = null, place = FlatPlace(null, 0), note = null, state = FlatState.Closed)),
            listOf(0 to FlatAdded(a, 3, money("1.25")), 0 to FlatAdded(a, 2, money("0.05")), 1 to FlatTaken(a, 4, money("2"))),
            listOf(0 to FlatNoted(a, "a ? b"), 1 to FlatNoted(b, null)),
            listOf(1 to FlatClosed(b), 1 to FlatAdded(b, 7, money("7.7"))),
            listOf(1 to FlatTaken(prefix + "c", 6, money("6")), 1 to FlatNoted(prefix + "c", "only noted")),
            listOf(0 to opened.copy(count = 100, state = FlatState.Open), 1 to opened.copy(account = b)),
            listOf(0 to FlatClosed(a), 0 to FlatClosed(prefix + "nobody")),
        )
    }

    private fun json(run: Run, saves: List<List<Pair<Int, Any>>>): String {
        val root = DotnetHarness.json.createObjectNode().put("listObjects", true)
        val list = root.putArray("saves")
        for (save in saves) {
            val written = list.addArray()
            for ((stream, event) in save) {
                written.addObject().put("stream", run.streams[stream]).put("event", event.javaClass.simpleName)
                    .set("data", DotnetHarness.json.readTree(serializer.toJson(event)))
            }
        }
        return DotnetHarness.json.writeValueAsString(root)
    }

    private fun marten(shape: String, schema: String, ds: HikariDataSource, run: Run, save: List<Pair<Int, Any>>) {
        val answer = DotnetHarness.run("flat-table-calls", shape, schema, json(run, listOf(save)))
        val saved = answer["saves"][0]
        assertTrue(saved["ok"].asBoolean(), "a save failed on Marten: $saved")
        run.requests += saved["requests"].asInt()
        run.rows += rows(ds, run)
    }

    private fun jvm(shape: String, store: DocumentStore, ds: HikariDataSource, run: Run, save: List<Pair<Int, Any>>) {
        store.lightweightSession().use { session ->
            for ((stream, event) in save) {
                if (FlatTableShapes.keyed(shape)) session.events.append(run.streams[stream], event)
                else session.events.append(UUID.fromString(run.streams[stream]), event)
            }
            val before = session.requestCount
            session.saveChanges()
            // the JVM counts the save's own round trip, which Marten's RequestCount leaves out
            run.requests += session.requestCount - before - 1
        }
        run.rows += rows(ds, run)
    }

    /** The run's rows of both tables, each as the JSON the server makes of it. */
    private fun rows(ds: HikariDataSource, run: Run): List<String> = ds.connection.use { c ->
        listOf("flat_ledger", "flat_accounts").flatMap { table ->
            c.prepareStatement("select to_jsonb(t)::text from $table t where starts_with(t.account, ?) order by t.account").use { s -> // sql-gate: a table name from the list above
                s.setString(1, run.prefix)
                s.executeQuery().use { rs -> buildList { while (rs.next()) add(table + ": " + run.plain(rs.getString(1))) } }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun both_runtimes_write_the_same_rows(shape: String) {
        DotnetHarness.assumeAvailable()
        val schema = InteropShapes.schemaFor(shape, "_calls")
        DotnetHarness.run("create-schema", shape, schema)
        val keyed = FlatTableShapes.keyed(shape)
        val runs = listOf(Run("Marten alone", keyed) { true }, Run("the JVM alone", keyed) { false },
            Run("in turn, Marten first", keyed) { it % 2 == 0 }, Run("in turn, the JVM first", keyed) { it % 2 == 1 })
        JvmStoreSchema.storeFor(shape, schema, TestDataSource()).use { store ->
            dataSourceIn(schema).use { ds ->
                for (run in runs) for ((n, save) in run.saves.withIndex()) {
                    if (run.martenWrites(n)) marten(shape, schema, ds, run, save) else jvm(shape, store, ds, run, save)
                }
            }
        }
        val alone = runs[0]
        Results.line(file, "# Inline flat tables: `$shape`, Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "| Save | The rows Marten leaves | Requests beside the save's own: Marten | the JVM |")
        Results.line(file, "|---|---|---|---|")
        for (n in alone.saves.indices) Results.line(file, "| ${n + 1} | ${alone.rows[n].joinToString("<br>") { "`$it`" }} | ${alone.requests[n]} | ${runs[1].requests[n]} |")
        Results.line(file, "")
        for (run in runs) for (n in run.saves.indices) assertEquals(alone.rows[n], run.rows[n], "${run.name}, after save ${n + 1}")
        for (run in runs) assertEquals(List(run.saves.size) { 0 }, run.requests, run.name)
        assertTrue(alone.rows.all { it.isNotEmpty() })
    }

    // The three tests below pin what Marten does. One that fails on a new Marten says that marten#6468 is fixed there.

    /** One save per event on Marten: the answer, and the rows of [table] as JSON. */
    private fun probe(shape: String, suffix: String, table: String, listObjects: Boolean, vararg events: Pair<String, String>): Pair<JsonNode, List<String>> {
        val schema = InteropShapes.schemaFor(shape, suffix)
        DotnetHarness.run("create-schema", shape, schema)
        val root = DotnetHarness.json.createObjectNode().put("listObjects", listObjects)
        val saves = root.putArray("saves")
        for ((event, data) in events) {
            saves.addArray().addObject().put("stream", UUID.randomUUID().toString()).put("event", event).set("data", DotnetHarness.json.readTree(data))
        }
        val answer = DotnetHarness.run("flat-table-calls", shape, schema, DotnetHarness.json.writeValueAsString(root))
        val rows = dataSourceIn(schema).use { ds ->
            ds.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("select (to_jsonb(t) - 'id')::text from $table t").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } // sql-gate: a table name of the caller's own
                }
            }
        }
        Results.line(file, "# `$shape`${if (listObjects) "" else ", nothing having listed the schema objects"}: Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "The saves: `${answer["saves"]}`. The rows: `$rows`.")
        Results.line(file, "")
        return answer to rows
    }

    /**
     * JasperFx/marten#6468, measured: two event types of one simple name in one flat table, each with a mapping of its
     * own. Marten 10.7.0 has one function name for both, so one function replaces the other, and both event types are
     * written with the one mapping that is left, with no error. Which one is left differs from process to process, since
     * Marten creates the functions in the order of a map keyed by the event's `Type`: of 100 processes, 95 kept the
     * second and 5 the first. So the test asserts that it is one of them, and the same for both events.
     */
    @Test
    fun `two event types of one simple name on Marten`() {
        DotnetHarness.assumeAvailable()
        val (answer, rows) = probe(FlatTableShapes.SAME_NAMES, "_probe", "flat_same", true, "First.FlatSame" to """{"number": 1}""", "Second.FlatSame" to """{"number": 2}""")
        assertTrue(answer["saves"].items().all { it["ok"].asBoolean() }, "$answer")
        val left = listOf("first", "second").map { came -> setOf("""{"came": "$came", "number": 1}""", """{"came": "$came", "number": 2}""") }
        assertTrue(rows.toSet() in left, "$rows")
    }

    /**
     * JasperFx/marten#6468, measured: a table whose name has upper-case letters. Marten 10.7.0's functions name the key's constraint
     * and, for a count, the table without quotes, so PostgreSQL looks for other names and every save fails. The JVM
     * quotes them (`FlatTableProjectionRegressionTests.should_not_fail_on_second_migration_with_unique_index`).
     */
    @Test
    fun `a table with upper-case letters in its name on Marten`() {
        DotnetHarness.assumeAvailable()
        val (answer, rows) = probe(FlatTableShapes.MIXED_CASE, "_probe", "\"FlatNotes\"", true,
            "FlatNoted" to """{"account": "a", "note": null}""", "FlatAdded" to """{"account": "a", "count": 1, "amount": 1}""")
        assertEquals(listOf("42704", "42P01"), answer["saves"].items().map { it["sqlState"].asString() }, "$answer")
        assertEquals(emptyList<String>(), rows)
    }

    /**
     * JasperFx/marten#6468, measured: Marten 10.7.0 builds the statements of a flat table while it lists its schema objects, and only then. In a
     * process with `AutoCreate.None` where nothing has listed them, every save with an event of the projection fails,
     * on a schema that is complete. The JVM builds them with the store.
     */
    @Test
    fun `a flat table under AutoCreate None on Marten`() {
        DotnetHarness.assumeAvailable()
        val (answer, _) = probe(FlatTableShapes.GUIDS, "_none", "flat_accounts", false, "FlatClosed" to """{"account": "a"}""", "FlatAdded" to """{"account": "a", "count": 1, "amount": 1}""")
        // a delete has no text and no parameter to write to, an upsert no text
        assertEquals(listOf("System.IndexOutOfRangeException", "System.InvalidOperationException"), answer["saves"].items().map { it["error"].asString() }, "$answer")
    }

    companion object {
        /** The JVM store's serializer on its defaults, whose names are the ones the console reads. */
        private val serializer = JvmStoreSchema.storeFor(FlatTableShapes.GUIDS, "interop_flat_tables").serializer // shared-state: built once, from the shape alone

        @JvmStatic
        fun shapes(): List<String> = FlatTableShapes.names
    }
}
