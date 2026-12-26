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
import java.util.UUID

/**
 * Inline projections beyond a single stream with a released .NET Marten on the same schema, both ways (#50), for Guid
 * stream ids and string keys, each in a schema .NET created: a multi-stream projection with one identity, several and
 * a delete event, a fan-out, and an event projection that stores and deletes.
 *
 * The same six saves are made four times: by Marten alone, by the JVM alone, and by both in turn, Marten first and
 * the JVM first. After every save the rows of the projections' tables are the same in all four: the ids, the
 * revision and the document's JSON as the server prints it. So each runtime loads what the other projected and
 * goes on from it. The loads each save made are compared too: one per multi-stream projection that has a document to
 * load, on both.
 */
class ProjectionInteropTests {
    private val file = "projections-interop"

    /** One event as the console takes it: its kind, the name it is about, and its argument. */
    private class Told(val kind: String, val about: String, val argument: Any? = null)

    /** A stream of a save: its index among the scenario's streams, and whether the save starts it. */
    private class Written(val stream: Int, val start: Boolean, vararg val events: Told)

    private val saves: List<List<Written>> = listOf(
        listOf(Written(0, true, Told("stocked", "a", 2), Told("stocked", "a", 3), Told("stocked", "b", 1), Told("arrived", "n1"), Told("arrived", "n2"), Told("greeted", "g1"))),
        listOf(Written(0, false, Told("stocked", "a", 1)), Written(1, true, Told("stocked", "a", 4), Told("spread", "a b c", 2))),
        listOf(Written(1, false, Told("cleared", "a"), Told("left", "n1"), Told("moved", "j", "1 1 2"))),
        listOf(Written(0, false, Told("stocked", "a", 7), Told("moved", "j", "5 6")), Written(1, false, Told("cleared", "b"), Told("stocked", "b", 9), Told("greeted", "g2"))),
        listOf(Written(0, false, Told("cleared", "never"), Told("arrived", "n2"), Told("left", "nobody"))),
        listOf(Written(0, false, Told("spread", "a c d", 1), Told("moved", "k", "9")), Written(1, false, Told("moved", "j", "3"), Told("arrived", "n1"), Told("left", "n1"))),
    )

    data class Row(val table: String, val id: String, val version: String?, val data: String)

    /** A run of the saves under names of its own. */
    private class Run(val name: String, keyed: Boolean, val martenWrites: (Int) -> Boolean) {
        val prefix = "p" + UUID.randomUUID().toString().replace("-", "") + "-"
        val streams: List<String> = (0..1).map { UUID.randomUUID().toString().let { id -> if (keyed) "o'k-$id" else id } }
        val rows = ArrayList<List<Row>>()
        val requests = ArrayList<Int>()

        /** An event's names under this run's prefix, so that no two runs write one document. */
        fun names(told: Told): String = told.about.split(' ').joinToString(" ") { prefix + it }
        /** A row without the run's prefix; the Guid version of an ordinary document is a new one at every write, so only that there is one compares. */
        fun plain(row: Row): Row = row.copy(id = row.id.removePrefix(prefix), data = row.data.replace(prefix, ""),
            version = row.version?.let { if (it.length == 36) "a Guid" else it })
    }

    private fun json(run: Run, saves: List<List<Written>>): String {
        val root = DotnetHarness.json.createObjectNode().put("prefix", run.prefix)
        val list = root.putArray("saves")
        for (save in saves) {
            val streams = list.addObject().putArray("streams")
            for (written in save) {
                val events = streams.addObject().put("stream", run.streams[written.stream]).put("start", written.start).putArray("events")
                for (told in written.events) {
                    val event = events.addArray().add(told.kind).add(run.names(told))
                    when (val a = told.argument) { is Int -> event.add(a); is String -> event.add(a) }
                }
            }
        }
        return DotnetHarness.json.writeValueAsString(root)
    }

    private fun marten(shape: String, schema: String, run: Run, saves: List<List<Written>>): JsonNode {
        val answer = DotnetHarness.run("projection-calls", shape, schema, json(run, saves))
        for (save in answer["saves"].items()) {
            assertTrue(save["ok"].asBoolean(), "a save failed on Marten: $save")
            run.rows += save["rows"].items().map { run.plain(Row(it["table"].asString(), it["id"].asString(), it["version"].asString(), it["data"].asString())) }
            run.requests += save["requests"].asInt()
        }
        return answer
    }

    private fun event(run: Run, told: Told): Any {
        val names = run.names(told)
        return when (told.kind) {
            "stocked" -> ProjStocked(names, told.argument as Int)
            "spread" -> ProjSpread(names.split(' '), told.argument as Int)
            "cleared" -> ProjCleared(names)
            "moved" -> ProjTravelled(names, (told.argument as String).split(' ').map { ProjMove(names, it.toInt()) })
            "arrived" -> ProjArrived(names)
            "greeted" -> ProjGreeted(names)
            "left" -> ProjLeft(names)
            else -> error("no event kind ${told.kind}")
        }
    }

    private fun jvm(shape: String, store: DocumentStore, ds: HikariDataSource, run: Run, save: List<Written>) {
        store.lightweightSession().use { session ->
            for (written in save) {
                val name = run.streams[written.stream]
                val events = written.events.map { event(run, it) }
                when {
                    ProjectionInteropShapes.keyed(shape) && written.start -> session.events.startStream(name, events)
                    ProjectionInteropShapes.keyed(shape) -> session.events.append(name, events)
                    written.start -> session.events.startStream(UUID.fromString(name), events)
                    else -> session.events.append(UUID.fromString(name), events)
                }
            }
            val before = session.requestCount
            session.saveChanges()
            run.requests += session.requestCount - before
        }
        run.rows += ds.connection.use { c ->
            listOf("mt_doc_projshelf", "mt_doc_projtrail", "mt_doc_projearlytrail", "mt_doc_projvisitor").flatMap { table ->
                c.prepareStatement("select id, mt_version::text, data::text from $table where starts_with(id, ?) order by id").use { s -> // sql-gate: a table name from the list above
                    s.setString(1, run.prefix)
                    s.executeQuery().use { rs ->
                        val out = ArrayList<Row>()
                        while (rs.next()) out += run.plain(Row(table, rs.getString(1), rs.getString(2), rs.getString(3)))
                        out
                    }
                }
            }
        }
    }

    /** The bodies of a run's `proj_greeted` events as they are stored. */
    private fun greetings(ds: HikariDataSource, run: Run): List<String> = ds.connection.use { c ->
        c.prepareStatement("select data::text from mt_events where type = 'proj_greeted' and starts_with(data ->> 'visitor', ?) order by seq_id").use { s ->
            s.setString(1, run.prefix)
            s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1).replace(run.prefix, "")) } }
        }
    }

    /** Marten's rows but for the documents of the early fan-out, which are a test of their own. */
    private fun shared(rows: List<Row>): List<Row> = rows.filter { it.table != EARLY }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun both_runtimes_project_one_anothers_events_to_the_same_rows(shape: String) {
        DotnetHarness.assumeAvailable()
        val schema = InteropShapes.schemaFor(shape, "_calls")
        DotnetHarness.run("create-schema", shape, schema)
        val keyed = ProjectionInteropShapes.keyed(shape)

        val alone = Run("Marten alone", keyed) { true }
        val answer = marten(shape, schema, alone, saves)
        val runs = listOf(Run("the JVM alone", keyed) { false }, Run("in turn, Marten first", keyed) { it % 2 == 0 }, Run("in turn, the JVM first", keyed) { it % 2 == 1 })
        JvmStoreSchema.storeFor(shape, schema, TestDataSource()).use { store ->
            dataSourceIn(schema).use { ds ->
                for (run in runs) for ((n, save) in saves.withIndex()) {
                    if (run.martenWrites(n)) marten(shape, schema, run, listOf(save)) else jvm(shape, store, ds, run, save)
                }
            }
        }

        Results.line(file, "# Inline projections beyond a single stream: `$shape`, Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "| Save | The rows Marten leaves | Loads: Marten | Loads: the JVM |")
        Results.line(file, "|---|---|---|---|")
        for (n in saves.indices) {
            val rows = shared(alone.rows[n]).joinToString("<br>") { "`${it.table.removePrefix("mt_doc_")}` ${it.version}: `${it.data}`" }
            Results.line(file, "| ${n + 1} | $rows | ${alone.requests[n]} | ${runs[0].requests[n] - 1} |")
        }
        Results.line(file, "")
        Results.line(file, "`EnrichEventsAsync` of the multi-stream projection was called ${answer["enrichments"].asInt()} times in these ${saves.size} saves.")
        Results.line(file, "")

        for (run in runs) for (n in saves.indices) assertEquals(shared(alone.rows[n]), shared(run.rows[n]), "${run.name}, after save ${n + 1}")
        // what the enrichment put on an event's data is in the stored event, from a start and from an append, on both
        val greeted = dataSourceIn(schema).use { ds -> runs.plus(alone).associate { run -> run.name to greetings(ds, run) } }
        Results.line(file, "The bodies of the two events the event projection's enrichment changed: ${greeted.entries.joinToString("; ") { "${it.key} `${it.value}`" }}.")
        Results.line(file, "")
        for ((name, bodies) in greeted) assertEquals(listOf("""{"visitor": "g1", "greeting": "enriched"}""", """{"visitor": "g2", "greeting": "enriched"}"""), bodies, name)
        // Marten's RequestCount leaves the save's own batch out, and the JVM's counts it: what is left is the loads
        assertEquals(alone.requests, runs[0].requests.map { it - 1 })
        // neither runtime asks an inline multi-stream projection to enrich its events
        assertEquals(0, answer["enrichments"].asInt())
        assertEarlyFanOut(alone, runs[0])
    }

    /**
     * JasperFx/jasperfx#1521, measured: of the children 1, 1, 2 of one event, fanned out before the grouping, JasperFx
     * 3.38.1 applies the first and loses the others; the JVM applies all three. When this fails on a new Marten, the
     * difference is gone there: make the rows equal again and take the difference off the list.
     */
    private fun assertEarlyFanOut(marten: Run, jvm: Run) {
        fun data(run: Run, save: Int): String = run.rows[save].single { it.table == EARLY && it.id == "j" }.data
        assertEquals("""{"id": "j", "steps": [1, 1, 2]}""", data(jvm, 2))
        assertEquals("""{"id": "j", "steps": [1, 1, 2, 5, 6]}""", data(jvm, 3))
        Results.line(file, "Three children (1, 1, 2) of one event fanned out before the grouping: Marten stores `${data(marten, 2)}`, the JVM `${data(jvm, 2)}`.")
        Results.line(file, "")
        assertEquals("""{"id": "j", "steps": [1]}""", data(marten, 2))
    }

    /**
     * What Marten 10.7.0 does with an inline projection that appends events: the save succeeds and the appended event
     * is stored nowhere, with no error. The JVM refuses the append (`InlineMultiStreamProjectionTests.a_projection_cannot_append_events`).
     */
    @Test
    fun `an inline event projection that starts a stream on Marten`() {
        DotnetHarness.assumeAvailable()
        val shape = ProjectionInteropShapes.PROBES
        val schema = InteropShapes.schemaFor(shape, "_appending")
        DotnetHarness.run("create-schema", shape, schema)
        val run = Run("appending", false) { true }
        val answer = DotnetHarness.run("projection-calls", shape, schema, json(run, listOf(listOf(Written(0, true, Told("arrived", "n1"))))))
        Results.line(file, "# An inline event projection that starts a stream of its own: Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        val save = answer["saves"][0]
        Results.line(file, "The save: `${save.toString().replace(run.prefix, "")}`. The events stored: `${answer["events"]}`.")
        Results.line(file, "")
        // the save succeeds, the projection's document is stored, and the event the projection appended is gone
        assertTrue(save["ok"].asBoolean())
        assertEquals(1, save["rows"].size())
        assertEquals(listOf("proj_arrived"), answer["events"].items().map { it.asString() })
    }

    /**
     * Marten 10.7.0 has two answers for a delete event with events of the same document behind it in one save. With an
     * explicit `Evolve` the delete decides for all of them and the document goes, which is what the JVM does (save 4
     * of the test above). With conventional methods, which a multi-stream projection on the JVM has not, the
     * events behind the delete make a new document.
     */
    @Test
    fun `a delete event with events behind it under conventional methods on Marten`() {
        DotnetHarness.assumeAvailable()
        val shape = ProjectionInteropShapes.PROBES
        val schema = InteropShapes.schemaFor(shape, "_deleting")
        DotnetHarness.run("create-schema", shape, schema)
        val run = Run("deleting", false) { true }
        marten(shape, schema, run, listOf(
            listOf(Written(0, true, Told("stocked", "b", 3))),
            listOf(Written(0, false, Told("cleared", "b"), Told("stocked", "b", 9))),
        ))
        Results.line(file, "# A delete event with events behind it in one save, under conventional methods: Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "Stocked with 3 in one save, then cleared and stocked with 9 in the next: `${run.rows[1].single().data}`, revision ${run.rows[1].single().version}.")
        Results.line(file, "")
        assertEquals("""{"id": "b", "items": 9}""", run.rows[1].single().data)
    }

    companion object {
        private const val EARLY = "mt_doc_projearlytrail"

        @JvmStatic
        fun shapes(): List<String> = ProjectionInteropShapes.names
    }
}
