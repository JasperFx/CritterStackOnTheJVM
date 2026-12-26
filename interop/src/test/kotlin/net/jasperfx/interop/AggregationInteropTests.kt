package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Aggregation with a released .NET Marten on the same schema, both ways (#46), for Guid stream ids and string keys
 * and under both append modes: four store configurations (`aggregation-interop…`), each in a schema .NET created.
 *
 * In each, for a live aggregate, an inline snapshot and an inline snapshot whose id wraps the stream's, over four
 * streams (one that only grows, one that an event ends and later events start again, in one save and across
 * saves, and one that ends):
 *
 * - **Marten writes, both read.** The JVM folds Marten's streams and gives what Marten gives: the live aggregate,
 *   the aggregate up to each version, from each version and up to the timestamp of each event, the last known
 *   aggregate, alone, at each version and at each of those timestamps, and the snapshot loaded by its id.
 * - **The JVM writes, both read.** The same over streams the JVM wrote, and the snapshot's row after each of the
 *   JVM's saves is the row Marten left after the same save: the revision, the document's members, the form of
 *   its id.
 * - **Both write one stream in turn,** Marten first and the JVM first: after each save the snapshot's row is the
 *   one a single writer leaves, a snapshot one runtime deleted is started again by the other, and both read the
 *   stream the same.
 */
class AggregationInteropTests {
    private val file = "aggregation-interop"

    /** One aggregate type: its name for the console, its class, its table when it is an inline snapshot, and its id. */
    class Kind(val name: String, val type: Class<out Any>, val table: String? = null, val wrap: ((Any) -> Any)? = null)

    private fun kinds(shape: String): List<Kind> =
        if (AggregationInteropShapes.keyed(shape)) listOf(
            Kind("keyedLive", EdgeKeyedLive::class.java),
            Kind("keyedInline", EdgeKeyedInline::class.java, "mt_doc_edgekeyedinline"),
            Kind("keyedTypedInline", EdgeKeyedTypedInline::class.java, "mt_doc_edgekeyedtypedinline") { EdgeKeyedTypedId(it as String) },
        ) else listOf(
            Kind("endsLive", EdgeEndsLive::class.java),
            Kind("endsInline", EdgeEndsInline::class.java, "mt_doc_edgeendsinline"),
            Kind("typedInline", EdgeTypedInline::class.java, "mt_doc_edgetypedinline") { EdgeTypedId(it as UUID) },
        )

    private val streams: List<List<List<String>>> = listOf(
        listOf(listOf("a", "b"), listOf("b", "b")),
        listOf(listOf("a", "b"), listOf("c"), listOf("a", "b")),
        listOf(listOf("a", "b", "c", "a"), listOf("b")),
        listOf(listOf("a"), listOf("b", "c")),
    )

    private fun label(saves: List<List<String>>): String = saves.joinToString(",") { it.joinToString(",", "[", "]") }

    private fun savesJson(saves: List<List<String>>): String = saves.joinToString(",", "[", "]") { s -> s.joinToString(",", "[", "]") { "\"$it\"" } }

    private fun event(kind: String): Any = when (kind) {
        "a" -> EdgeA()
        "b" -> EdgeB()
        "c" -> EdgeC()
        else -> error("no event kind $kind")
    }

    // ------------------------------------------------------------ reading both sides the same way

    /** An aggregate as its members but the id, by their names in lower case. Null is no aggregate. */
    private fun members(node: JsonNode?): Map<String, String>? {
        if (node == null || node.isNull) return null
        val out = sortedMapOf<String, String>()
        for (name in node.propertyNames()) if (!name.equals("id", ignoreCase = true)) out[name.lowercase()] = node[name].asString()
        return out
    }

    private fun read(node: JsonNode): Any? = if (node["ok"].asBoolean()) members(node["value"]) else "failed: " + node["error"].asString()

    private fun reads(node: JsonNode): List<Any?> = node.items().map(::read)

    private fun jvmMembers(aggregate: Any?): Map<String, String>? = if (aggregate == null) null else members(DotnetHarness.json.valueToTree(aggregate))

    private fun show(value: Any?): String = when (value) {
        null -> "none"
        is Map<*, *> -> value.entries.joinToString(" ") { "${it.key}=${it.value}" }
        else -> value.toString()
    }

    /** A snapshot's row: its revision, the document's members but the id, and the id as the JSON holds it. */
    data class Row(val revision: Long, val data: Map<String, String>, val id: String)

    private fun showRow(row: Row?): String = if (row == null) "no row" else "revision ${row.revision}: ${show(row.data)}"

    /** The id of a row with the stream's own id taken out, so that rows of two streams compare: `<stream>` or `{"value":"<stream>"}`. */
    private fun idForm(data: JsonNode, stream: Any): String = data["id"].toString().replace(stream.toString(), "<stream>")

    private fun dotnetRow(node: JsonNode, stream: Any): Row? =
        if (node.isNull) null else Row(node["mtVersion"].asLong(), members(node["data"])!!, idForm(node["data"], stream))

    private fun jvmRow(ds: HikariDataSource, kind: Kind, stream: Any): Row? = ds.connection.use { c ->
        c.prepareStatement("select mt_version, data::text from ${kind.table} where id = ?").use { s -> // sql-gate: a table name from this class's own list
            s.setObject(1, stream)
            s.executeQuery().use { rs ->
                if (!rs.next()) null else {
                    val data = DotnetHarness.json.readTree(rs.getString(2))
                    Row(rs.getLong(1), members(data)!!, idForm(data, stream))
                }
            }
        }
    }

    /** Every read of one stream, in the console's terms. */
    class Reads(
        val live: Any?, val lastKnown: Any?, val atVersions: List<Any?>, val fromVersions: List<Any?>, val atTimestamps: List<Any?>,
        val lastKnownAtVersions: List<Any?>, val lastKnownAtTimestamps: List<Any?>, val loaded: Any?,
    ) {
        /** The reads that do not depend on when the events were written: the same for two streams of the same saves. */
        fun byVersion(): List<Any?> = listOf(live, lastKnown, atVersions, fromVersions, lastKnownAtVersions, loaded)

        fun all(): List<Any?> = byVersion() + listOf(atTimestamps, lastKnownAtTimestamps)
    }

    private fun dotnetReads(node: JsonNode, kind: Kind): Reads = Reads(
        read(node["live"]), read(node["lastKnown"]), reads(node["atVersions"]), reads(node["fromVersions"]), reads(node["atTimestamps"]),
        reads(node["lastKnownAtVersions"]), reads(node["lastKnownAtTimestamps"]), if (kind.table == null) null else read(node["loaded"]),
    )

    /** The JVM's reads of a stream, with the version and the event timestamps Marten read from it. */
    private fun jvmReads(session: QuerySession, kind: Kind, stream: Any, marten: JsonNode): Reads {
        val version = marten["version"].asLong()
        val timestamps = marten["timestamps"].items().map { OffsetDateTime.parse(it.asString()).toInstant() }
        val type = kind.type
        val events = session.events

        fun aggregate(upTo: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0): Any? = when (stream) {
            is UUID -> events.aggregateStream(type, stream, upTo, timestamp, null, fromVersion)
            else -> events.aggregateStream(type, stream as String, upTo, timestamp, null, fromVersion)
        }

        fun toLastKnown(upTo: Long = 0, timestamp: Instant? = null): Any? = when (stream) {
            is UUID -> events.aggregateStreamToLastKnown(type, stream, upTo, timestamp)
            else -> events.aggregateStreamToLastKnown(type, stream as String, upTo, timestamp)
        }

        return Reads(
            live = jvmMembers(aggregate()),
            lastKnown = jvmMembers(toLastKnown()),
            atVersions = (1..version).map { jvmMembers(aggregate(upTo = it)) },
            fromVersions = (1..version).map { jvmMembers(aggregate(fromVersion = it)) },
            atTimestamps = timestamps.map { jvmMembers(aggregate(timestamp = it)) },
            lastKnownAtVersions = (1..version).map { jvmMembers(toLastKnown(upTo = it)) },
            lastKnownAtTimestamps = timestamps.map { jvmMembers(toLastKnown(timestamp = it)) },
            loaded = if (kind.table == null) null else jvmMembers(session.load(type, kind.wrap?.invoke(stream) ?: stream)),
        )
    }

    private fun jvmSave(store: DocumentStore, kind: Kind, stream: Any, start: Boolean, save: List<String>) {
        store.lightweightSession().use { session ->
            val events = save.map(::event)
            when {
                start && stream is UUID -> session.events.startStream(kind.type, stream, events)
                start -> session.events.startStream(kind.type, stream as String, events)
                stream is UUID -> session.events.append(stream, events)
                else -> session.events.append(stream as String, events)
            }
            session.saveChanges()
        }
    }

    private fun newStream(shape: String, prefix: String): Any {
        val id = UUID.randomUUID()
        return if (AggregationInteropShapes.keyed(shape)) "$prefix-$id" else id
    }

    private fun parse(shape: String, stream: String): Any = if (AggregationInteropShapes.keyed(shape)) stream else UUID.fromString(stream)

    /** One call of the console's `aggregation-calls`: the answers, each checked to have run and saved. */
    private fun marten(shape: String, schema: String, scenarios: List<String>): List<JsonNode> {
        val answers = DotnetHarness.run("aggregation-calls", shape, schema, """{"scenarios":[${scenarios.joinToString(",")}]}""")["scenarios"].items()
        assertEquals(scenarios.size, answers.size)
        for (node in answers) {
            assertTrue(node["ok"].asBoolean(), "Marten could not run a scenario: $node")
            for (save in node["saves"].items()) assertTrue(save["ok"].asBoolean(), "a save failed on Marten: $node")
        }
        return answers
    }

    private fun scenarioJson(name: String, kind: Kind, stream: Any, started: Boolean, saves: List<List<String>>, bounds: Boolean): String =
        """{"name":"$name","aggregate":"${kind.name}","stream":"$stream","started":$started,"bounds":$bounds,"saves":${savesJson(saves)}}"""

    /** A stream both runtimes write in turn. */
    private class Turns(val kind: Kind, val saves: List<List<String>>, val martenFirst: Boolean, val stream: Any) {
        val rows = ArrayList<Row?>()
        val name: String get() = (if (martenFirst) "Marten first" else "the JVM first") + ", ${kind.name}"

        fun martenWrites(save: Int): Boolean = (save % 2 == 0) == martenFirst
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun both_runtimes_fold_and_store_one_anothers_streams(shape: String) {
        DotnetHarness.assumeAvailable()
        val schema = InteropShapes.schemaFor(shape, "_calls")
        DotnetHarness.run("create-schema", shape, schema)
        val kinds = kinds(shape)
        val differences = ArrayList<String>()

        fun same(what: String, expected: Any?, actual: Any?) {
            if (expected != actual) differences += "$what\n      expected: $expected\n      but was:  $actual"
        }

        JvmStoreSchema.storeFor(shape, schema, TestDataSource()).use { store ->
            dataSourceIn(schema).use { ds ->
                // ---- Marten writes, both read
                val cases = kinds.flatMap { kind -> streams.map { kind to it } }
                val martenAlone = marten(shape, schema, cases.map { (kind, saves) ->
                    scenarioJson("${kind.name}: ${label(saves)}", kind, newStream(shape, "marten"), started = false, saves = saves, bounds = true)
                })

                Results.line(file, "# Aggregation with Marten ${DotnetHarness.martenVersion} on one schema: `$shape` (PostgreSQL ${postgresMajor()})")
                Results.line(file, "")
                Results.line(file, "Each row is one stream Marten wrote. The JVM reads the same from it, and from a stream of its own with the same saves.")
                Results.line(file, "")
                Results.line(file, "| Aggregate: the saves | Live | Last known | Up to each version | From each version | The snapshot's row after each save |")
                Results.line(file, "|---|---|---|---|---|---|")

                store.querySession().use { session ->
                    for ((case, node) in cases.zip(martenAlone)) {
                        val (kind, saves) = case
                        val name = "${kind.name}: ${label(saves)}"
                        val stream = parse(shape, node["stream"].asString())
                        val expected = dotnetReads(node, kind)
                        same("$name, a stream Marten wrote, read by the JVM", expected.all(), jvmReads(session, kind, stream, node).all())
                        Results.line(file, "| `$name` | ${show(expected.live)} | ${show(expected.lastKnown)} | ${expected.atVersions.joinToString("; ", transform = ::show)} | " +
                            "${expected.fromVersions.joinToString("; ", transform = ::show)} | " +
                            (if (kind.table == null) "" else node["rows"].items().joinToString("; ") { showRow(dotnetRow(it, stream)) }) + " |")
                    }
                }
                Results.line(file, "")

                // ---- the JVM writes: its rows after each save are Marten's
                val jvmStreams = cases.map { (kind, saves) ->
                    val stream = newStream(shape, "jvm")
                    val rows = ArrayList<Row?>()
                    for ((n, save) in saves.withIndex()) {
                        jvmSave(store, kind, stream, start = n == 0, save = save)
                        rows += if (kind.table == null) null else jvmRow(ds, kind, stream)
                    }
                    stream to rows
                }
                for ((n, case) in cases.withIndex()) {
                    val (kind, saves) = case
                    if (kind.table == null) continue
                    val martenStream = parse(shape, martenAlone[n]["stream"].asString())
                    same("${kind.name}: ${label(saves)}, the snapshot's row after each save, written by the JVM",
                        martenAlone[n]["rows"].items().map { dotnetRow(it, martenStream) }, jvmStreams[n].second)
                }

                // ---- both write one stream in turn
                val turns = cases.filter { it.second.size > 1 }.flatMap { (kind, saves) ->
                    listOf(true, false).map { martenFirst -> Turns(kind, saves, martenFirst, newStream(shape, if (martenFirst) "marten-first" else "jvm-first")) }
                }
                for (round in 0 until streams.maxOf { it.size }) {
                    val inRound = turns.filter { round < it.saves.size }
                    val martens = inRound.filter { it.martenWrites(round) }
                    if (martens.isNotEmpty()) {
                        val answers = marten(shape, schema, martens.map {
                            scenarioJson(it.name, it.kind, it.stream, started = round > 0, saves = listOf(it.saves[round]), bounds = false)
                        })
                        for ((turn, node) in martens.zip(answers)) turn.rows += if (turn.kind.table == null) null else dotnetRow(node["rows"].items().single(), turn.stream)
                    }
                    for (turn in inRound.filter { !it.martenWrites(round) }) {
                        jvmSave(store, turn.kind, turn.stream, start = round == 0, save = turn.saves[round])
                        turn.rows += if (turn.kind.table == null) null else jvmRow(ds, turn.kind, turn.stream)
                    }
                }

                // ---- Marten reads the JVM's streams and the streams both wrote; the JVM reads the same
                val readByMarten = marten(shape, schema,
                    cases.indices.map { n -> scenarioJson("the JVM's ${cases[n].first.name}", cases[n].first, jvmStreams[n].first, started = true, saves = emptyList(), bounds = true) } +
                        turns.map { scenarioJson(it.name, it.kind, it.stream, started = true, saves = emptyList(), bounds = true) })

                store.querySession().use { session ->
                    for ((n, case) in cases.withIndex()) {
                        val (kind, saves) = case
                        val name = "${kind.name}: ${label(saves)}"
                        val node = readByMarten[n]
                        val byMarten = dotnetReads(node, kind)
                        same("$name, a stream the JVM wrote, read by both", byMarten.all(), jvmReads(session, kind, jvmStreams[n].first, node).all())
                        same("$name, a stream the JVM wrote, read by Marten as its own stream of the same saves",
                            dotnetReads(martenAlone[n], kind).byVersion(), byMarten.byVersion())
                    }
                    for ((n, turn) in turns.withIndex()) {
                        val name = "${turn.kind.name}: ${label(turn.saves)}, ${if (turn.martenFirst) "Marten" else "the JVM"} first and then in turn"
                        val node = readByMarten[cases.size + n]
                        val alone = martenAlone[cases.indexOfFirst { it.first === turn.kind && it.second === turn.saves }]
                        val byMarten = dotnetReads(node, turn.kind)
                        same("$name, read by both", byMarten.all(), jvmReads(session, turn.kind, turn.stream, node).all())
                        same("$name, read by Marten as a stream it wrote alone", dotnetReads(alone, turn.kind).byVersion(), byMarten.byVersion())
                        if (turn.kind.table != null) {
                            val aloneStream = parse(shape, alone["stream"].asString())
                            same("$name, the snapshot's row after each save", alone["rows"].items().map { dotnetRow(it, aloneStream) }, turn.rows)
                        }
                    }
                }

                Results.line(file, "Streams of the same saves written by the JVM, and by both in turn (Marten first, the JVM first): " +
                    "${cases.size} and ${turns.size}, each read by both runtimes; ${differences.size} differences.")
                Results.line(file, "")
            }
        }

        assertTrue(differences.isEmpty(), "${differences.size} differences on $shape:\n  - " + differences.joinToString("\n  - "))
    }

    /**
     * The four configurations turn `Events.AutoDiscoverTagTypes` off on the .NET side. Left on, Marten's default, a
     * strong-typed aggregate id is a DCB tag type: this is what Marten then has that the JVM store has not, pinned
     * so that the requirement stays true (`interop/README.md`, finding 16).
     */
    @Test
    fun `left on its default, Marten makes a tag type of a strong-typed aggregate id, which the JVM store has not`() {
        DotnetHarness.assumeAvailable()
        val shape = AggregationInteropShapes.GUIDS_DISCOVERED_TAGS

        // the schema Marten creates: three objects the JVM store does not define, and another form of the function
        val byDotnet = InteropShapes.schemaFor(shape)
        DotnetHarness.run("create-schema", shape, byDotnet)
        val objects = JvmStoreSchema.objectsFor(shape, byDotnet)
        val (unknown, changed) = Db.connect().use { conn ->
            val known = objects.map { it.identifier.name.value }.toSet()
            SchemaSnapshot.read(conn, byDotnet).names.filter { it.substringAfter(' ') !in known }.map { it.substringAfter(' ') }.sorted() to
                SchemaDiff.of(conn, objects).toString()
        }
        assertEquals(listOf("mt_dcb_tag_version", "mt_dcb_tag_version_sequence", "mt_event_tag_edge_typed_id"), unknown)
        assertEquals("mt_quick_append_events: UPDATE", changed.trim())
        val parameters = Db.connect().use { conn ->
            conn.prepareStatement(
                "select pg_get_function_identity_arguments(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace " +
                    "where n.nspname = ? and p.proname = 'mt_quick_append_events'",
            ).use { ps ->
                ps.setString(1, byDotnet)
                ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }
        assertTrue("tag_edge_typed_id_values character varying[]" in parameters, parameters)

        // and the schema the JVM store creates, as Marten sees it
        val byJvm = InteropShapes.schemaFor(shape, "_jvm")
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, byJvm) }
        JvmStoreSchema.storeFor(shape, byJvm).use { it.storage.applyAllConfiguredChangesToDatabase() }
        val deltas = DotnetHarness.run("assert-schema", shape, byJvm)["deltas"].items()
            .filter { it["difference"].asString() != "None" }
            .map { it["name"].asString().substringAfter('.') + ": " + it["difference"].asString() }.sorted()
        assertEquals(
            listOf("mt_dcb_tag_version: Create", "mt_dcb_tag_version_sequence: Create", "mt_event_tag_edge_typed_id: Create", "mt_quick_append_events: Update"),
            deltas,
        )

        Results.line(file, "# A strong-typed aggregate id with `Events.AutoDiscoverTagTypes` left on: Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "- Marten's schema has, beyond the JVM store's objects: ${unknown.joinToString(", ") { "`$it`" }}.")
        Results.line(file, "- Its `mt_quick_append_events` is `($parameters)`.")
        Results.line(file, "- Against the schema the JVM store creates, Marten's migration is: ${deltas.joinToString("; ")}.")
        Results.line(file, "")
    }

    companion object {
        @JvmStatic
        fun shapes(): List<String> = AggregationInteropShapes.names
    }
}
