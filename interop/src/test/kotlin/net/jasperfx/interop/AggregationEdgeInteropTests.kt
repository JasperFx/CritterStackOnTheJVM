package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * What an aggregation does where no shared compliance fact says, measured on released .NET Marten and held on the
 * JVM (#46): 135 scenarios on the shape `aggregation-edges`, in a schema .NET created.
 *
 * **Which conventional method an event reaches** when several could take it (65 scenarios): an event with a
 * `Create` of its own and no `Apply` when the aggregate exists; an `Apply` for a base class beside one for the
 * derived class; and, on each of the five paths Marten's source generator has (a self-aggregating type, the same
 * with a `ShouldDelete`, a projection class, the same with a `ShouldDelete` and with `DeleteEvent<T>()`): a `Create`
 * for a derived event beside an `Apply` for its base, and the other way round, and an event that is both a class
 * with an `Apply` and an interface with one, in both orders of declaration. **Marten's self-aggregating types and
 * its projection classes answer differently** where a `Create` and an `Apply` take related event types; the
 * evolvers the KSP processor generates follow each.
 *
 * **What an ending event does** (70 scenarios): seven aggregates that end on one event type (a conventional
 * `ShouldDelete`, live, as an inline snapshot and as a soft-deleted inline snapshot; `DeleteEvent<T>()` on a
 * projection, live and inline; an explicit `Evolve` that answers null, live and inline), each over ten streams:
 * the ending event in the save that starts the stream, in a save of its own, followed by events that start the
 * aggregate again in the same save and in a later one, alone, and first.
 *
 * Each scenario is one stream, written save by save by each runtime through its own calls. Compared, runtime
 * against runtime: the live aggregate, the last known aggregate, the aggregate up to each version, and for an inline
 * aggregate the snapshot's row after each save (`mt_version`, `mt_deleted`, the stored JSON) and what a load by id
 * returns at the end. Marten's answers are written to `build/spike-results/aggregation-edge-interop.md`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AggregationEdgeInteropTests {
    private val file = "aggregation-edge-interop"
    private val shape = InteropShapes.AGGREGATION_EDGES
    private val schema = InteropShapes.schemaFor(shape, "_calls")
    private lateinit var store: DocumentStore
    private lateinit var ds: HikariDataSource

    /** One aggregate of the fixtures: its name in the console, its class, and its table when it is an inline snapshot. */
    class Kind(val name: String, val type: Class<*>, val table: String? = null, val softDeleted: Boolean = false)

    /** The four dispatch aggregates on the generator's other paths: the suffix of the name says which. */
    private val dispatchVariants: List<Kind> = listOf(
        Kind("baseApplyEnding", EdgeBaseApplyEnding::class.java),
        Kind("baseApplyProjected", EdgeBaseApplyProjected::class.java),
        Kind("baseApplyProjectedEnding", EdgeBaseApplyProjectedEnding::class.java),
        Kind("baseApplyProjectedDeleting", EdgeBaseApplyProjectedDeleting::class.java),
        Kind("baseCreateEnding", EdgeBaseCreateEnding::class.java),
        Kind("baseCreateProjected", EdgeBaseCreateProjected::class.java),
        Kind("baseCreateProjectedEnding", EdgeBaseCreateProjectedEnding::class.java),
        Kind("baseCreateProjectedDeleting", EdgeBaseCreateProjectedDeleting::class.java),
        Kind("interfaceFirstEnding", EdgeInterfaceFirstEnding::class.java),
        Kind("interfaceFirstProjected", EdgeInterfaceFirstProjected::class.java),
        Kind("interfaceFirstProjectedEnding", EdgeInterfaceFirstProjectedEnding::class.java),
        Kind("interfaceFirstProjectedDeleting", EdgeInterfaceFirstProjectedDeleting::class.java),
        Kind("classFirstEnding", EdgeClassFirstEnding::class.java),
        Kind("classFirstProjected", EdgeClassFirstProjected::class.java),
        Kind("classFirstProjectedEnding", EdgeClassFirstProjectedEnding::class.java),
        Kind("classFirstProjectedDeleting", EdgeClassFirstProjectedDeleting::class.java),
    )

    private val kinds: List<Kind> = listOf(
        Kind("createOnly", EdgeCreateOnly::class.java),
        Kind("baseApply", EdgeBaseApply::class.java),
        Kind("baseCreate", EdgeBaseCreate::class.java),
        Kind("baseAndDerived", EdgeBaseAndDerived::class.java),
        Kind("interfaceFirst", EdgeInterfaceFirst::class.java),
        Kind("classFirst", EdgeClassFirst::class.java),
        Kind("endsLive", EdgeEndsLive::class.java),
        Kind("endsInline", EdgeEndsInline::class.java, "mt_doc_edgeendsinline"),
        Kind("endsSoftly", EdgeEndsSoftly::class.java, "mt_doc_edgeendssoftly", softDeleted = true),
        Kind("deletedLive", EdgeDeletedLive::class.java),
        Kind("deletedInline", EdgeDeletedInline::class.java, "mt_doc_edgedeletedinline"),
        Kind("evolvedInline", EdgeEvolvedInline::class.java, "mt_doc_edgeevolvedinline"),
        Kind("evolvedLive", EdgeEvolvedLive::class.java),
    ) + dispatchVariants

    private fun kind(name: String): Kind = kinds.single { it.name == name }

    /** One stream: the saves that write it, each a list of event kinds. */
    class Scenario(val kind: Kind, val saves: List<List<String>>) {
        val name: String = kind.name + ": " + saves.joinToString(",") { it.joinToString(",", "[", "]") }
        lateinit var dotnet: JsonNode

        fun json(): String = """{"name":"$name","aggregate":"${kind.name}","saves":[${saves.joinToString(",") { s -> s.joinToString(",", "[", "]") { "\"$it\"" } }}]}"""

        override fun toString(): String = name
    }

    private fun scenario(kind: String, vararg saves: List<String>) = Scenario(kind(kind), saves.toList())

    /** The paths of the .NET generator a conventional aggregate can be on: the suffix of the aggregate's name. */
    private val paths = listOf("", "Ending", "Projected", "ProjectedEnding", "ProjectedDeleting")

    private val dispatch: List<Scenario> = listOf(
        scenario("createOnly", listOf("a", "b", "a")),
        scenario("createOnly", listOf("b")),
        scenario("createOnly", listOf("b", "a")),
        scenario("baseAndDerived", listOf("derived")),
        scenario("baseAndDerived", listOf("base", "derived")),
    ) + paths.flatMap { path ->
        listOf(
            scenario("baseApply$path", listOf("derived", "derived")),
            scenario("baseApply$path", listOf("derived", "base")),
            scenario("baseApply$path", listOf("base")),
            scenario("baseApply$path", listOf("base", "derived")),
            scenario("baseCreate$path", listOf("derived")),
            scenario("baseCreate$path", listOf("base", "derived")),
            scenario("baseCreate$path", listOf("derived", "derived")),
            scenario("baseCreate$path", listOf("base", "base")),
            scenario("interfaceFirst$path", listOf("derivedMarked")),
            scenario("interfaceFirst$path", listOf("marked", "base", "derived", "derivedMarked")),
            scenario("classFirst$path", listOf("derivedMarked")),
            scenario("classFirst$path", listOf("marked", "base", "derived", "derivedMarked")),
        )
    }

    private val endingKinds = listOf("endsLive", "endsInline", "endsSoftly", "deletedLive", "deletedInline", "evolvedInline", "evolvedLive")

    private val endings: List<Scenario> = endingKinds.flatMap { k ->
        listOf(
            scenario(k, listOf("a", "b", "c")),
            scenario(k, listOf("a", "b"), listOf("c")),
            scenario(k, listOf("a", "b"), listOf("c"), listOf("a", "b")),
            scenario(k, listOf("a", "b", "c", "a", "b")),
            scenario(k, listOf("a", "b"), listOf("c", "a")),
            scenario(k, listOf("a", "b"), listOf("b", "c", "b")),
            scenario(k, listOf("c")),
            scenario(k, listOf("c", "a")),
            scenario(k, listOf("a"), listOf("b"), listOf("b")),
            scenario(k, listOf("a", "b"), listOf("c"), listOf("b")),
        )
    }

    private val all: List<Scenario> = dispatch + endings

    fun scenarios(): List<Scenario> = all

    private fun find(name: String): Scenario = all.single { it.name == name }

    @BeforeAll
    fun measureOnMarten() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
        ds = dataSourceIn(schema)

        val answer = DotnetHarness.run("aggregation-calls", shape, schema, """{"scenarios":[${all.joinToString(",") { it.json() }}]}""")
        val answers = answer["scenarios"].items()
        assertEquals(all.size, answers.size)
        for ((scenario, node) in all.zip(answers)) {
            assertTrue(node["ok"].asBoolean(), "Marten could not run ${scenario.name}: $node")
            for (save in node["saves"].items()) assertTrue(save["ok"].asBoolean(), "a save of ${scenario.name} failed on Marten: $save")
            scenario.dotnet = node
        }

        Results.line(file, "# Aggregation where several methods could take an event, and what an ending event does: Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        Results.line(file, "")
        Results.line(file, "Each row is one stream. The JVM gives the same in every cell (`AggregationEdgeInteropTests`).")
        Results.line(file, "")
        Results.line(file, "| Aggregate: the saves | Live | Last known | Up to each version | The snapshot's row after each save | Loaded |")
        Results.line(file, "|---|---|---|---|---|---|")
        for (s in all) {
            val d = s.dotnet
            Results.line(file, "| `${s.name}` | ${show(read(d["live"]))} | ${show(read(d["lastKnown"]))} | ${d["atVersions"].items().joinToString("; ") { show(read(it)) }} | " +
                "${if (s.kind.table == null) "" else d["rows"].items().joinToString("; ") { showRow(dotnetRow(it)) }} | ${if (s.kind.table == null) "" else show(read(d["loaded"]))} |")
        }
    }

    @AfterAll
    fun close() {
        if (::store.isInitialized) store.close()
        if (::ds.isInitialized) ds.close()
    }

    // ------------------------------------------------------------ reading both sides the same way

    /** An aggregate as the members that say what ran: every member but the id, by its name in lower case. Null is no aggregate. */
    private fun members(node: JsonNode?): Map<String, String>? {
        if (node == null || node.isNull) return null
        val out = sortedMapOf<String, String>()
        for (name in node.propertyNames()) if (!name.equals("id", ignoreCase = true)) out[name.lowercase()] = node[name].asString()
        return out
    }

    /** One of the console's reads: the aggregate's members, or the failure. */
    private fun read(node: JsonNode): Any? = if (node["ok"].asBoolean()) members(node["value"]) else "failed: " + node["error"].asString()

    private fun show(value: Any?): String = when (value) {
        null -> "none"
        is Map<*, *> -> value.entries.joinToString(" ") { "${it.key}=${it.value}" }
        else -> value.toString()
    }

    /** A snapshot's row: its revision, whether it is marked deleted, and the stored JSON's members but the id. */
    data class Row(val revision: Long, val deleted: Boolean, val data: Map<String, String>)

    private fun showRow(row: Row?): String = if (row == null) "no row" else "revision ${row.revision}${if (row.deleted) ", deleted" else ""}: ${show(row.data)}"

    private fun dotnetRow(node: JsonNode): Row? =
        if (node.isNull) null else Row(node["mtVersion"].asLong(), node["deleted"].asBoolean(), members(node["data"])!!)

    private fun jvmRow(kind: Kind, stream: UUID): Row? = ds.connection.use { c ->
        val deleted = if (kind.softDeleted) "mt_deleted" else "false"
        c.prepareStatement("select mt_version, $deleted, data::text from ${kind.table} where id = ?").use { s -> // sql-gate: a table and a column name from this class's own list
            s.setObject(1, stream)
            s.executeQuery().use { rs ->
                if (rs.next()) Row(rs.getLong(1), rs.getBoolean(2), members(DotnetHarness.json.readTree(rs.getString(3)))!!) else null
            }
        }
    }

    private fun jvmMembers(aggregate: Any?): Map<String, String>? = if (aggregate == null) null else members(DotnetHarness.json.valueToTree(aggregate))

    private fun event(kind: String): Any = when (kind) {
        "a" -> EdgeA()
        "b" -> EdgeB()
        "c" -> EdgeC()
        "base" -> EdgeBase()
        "derived" -> EdgeDerived()
        "marked" -> EdgeMarked()
        "derivedMarked" -> EdgeDerivedMarked()
        else -> error("no event kind $kind")
    }

    /** What the JVM gives for one scenario, in the console's terms. */
    class Answer(
        val live: Map<String, String>?, val lastKnown: Map<String, String>?, val atVersions: List<Map<String, String>?>,
        val rows: List<Row?>, val loaded: Map<String, String>?,
    )

    private fun onTheJvm(scenario: Scenario): Answer {
        val kind = scenario.kind
        val stream = UUID.randomUUID()
        val rows = ArrayList<Row?>()
        var version = 0L
        for ((n, save) in scenario.saves.withIndex()) {
            store.lightweightSession().use { session ->
                val events = save.map(::event)
                if (n == 0) session.events.startStream(kind.type, stream, events) else session.events.append(stream, events)
                session.saveChanges()
            }
            version += save.size
            rows += if (kind.table == null) null else jvmRow(kind, stream)
        }
        return store.querySession().use { session ->
            Answer(
                live = jvmMembers(session.events.aggregateStream(kind.type, stream)),
                lastKnown = jvmMembers(session.events.aggregateStreamToLastKnown(kind.type, stream)),
                atVersions = (1..version).map { jvmMembers(session.events.aggregateStream(kind.type, stream, it)) },
                rows = rows,
                loaded = if (kind.table == null) null else jvmMembers(session.load(kind.type, stream)),
            )
        }
    }

    // ------------------------------------------------------------ the JVM against Marten

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    fun the_jvm_aggregates_the_stream_as_marten_does(scenario: Scenario) {
        val dotnet = scenario.dotnet
        val jvm = onTheJvm(scenario)

        assertEquals(read(dotnet["live"]), jvm.live, "the live aggregate")
        assertEquals(dotnet["atVersions"].items().map(::read), jvm.atVersions, "the aggregate up to each version")
        assertEquals(read(dotnet["lastKnown"]), jvm.lastKnown, "the last known aggregate")
        if (scenario.kind.table != null) {
            assertEquals(dotnet["rows"].items().map(::dotnetRow), jvm.rows, "the snapshot's row after each save")
            assertEquals(read(dotnet["loaded"]), jvm.loaded, "the snapshot loaded by its id")
        }
    }

    // ------------------------------------------------------------ what Marten does, pinned

    private fun live(name: String): Map<String, String>? = @Suppress("UNCHECKED_CAST") (read(find(name).dotnet["live"]) as Map<String, String>?)

    private fun rows(name: String): List<Row?> = find(name).dotnet["rows"].items().map(::dotnetRow)

    private val selfAggregating = listOf("", "Ending")
    private val projectionClasses = listOf("Projected", "ProjectedEnding", "ProjectedDeleting")

    @Test
    fun on_a_self_aggregating_type_marten_gives_an_event_with_a_create_of_its_own_to_no_apply_of_a_base_type() {
        for (path in selfAggregating) {
            // the second derived event finds the aggregate there; its own handler is the create, which does not run again
            assertEquals(mapOf("created" to "1", "baseapplied" to "0"), live("baseApply$path: [derived,derived]"), path)
            // and not the apply of its base type either, even when that apply built the aggregate
            assertEquals(mapOf("created" to "0", "baseapplied" to "1"), live("baseApply$path: [base,derived]"), path)
        }
        assertEquals(mapOf("created" to "1", "bumps" to "1"), live("createOnly: [a,b,a]"))
    }

    @Test
    fun on_a_projection_class_marten_gives_that_event_to_the_apply_of_its_base_type_once_the_aggregate_exists() {
        for (path in projectionClasses) {
            assertEquals(mapOf("created" to "1", "baseapplied" to "1"), live("baseApply$path: [derived,derived]"), path)
            assertEquals(mapOf("created" to "0", "baseapplied" to "2"), live("baseApply$path: [base,derived]"), path)
        }
    }

    @Test
    fun on_a_self_aggregating_type_marten_builds_the_aggregate_for_an_event_with_an_apply_of_its_own_and_not_through_the_create_of_a_base_type() {
        for (path in selfAggregating) {
            assertEquals(mapOf("created" to "0", "derivedapplied" to "1"), live("baseCreate$path: [derived]"), path)
            assertEquals(mapOf("created" to "0", "derivedapplied" to "2"), live("baseCreate$path: [derived,derived]"), path)
            assertEquals(mapOf("created" to "1", "derivedapplied" to "1"), live("baseCreate$path: [base,derived]"), path)
        }
    }

    @Test
    fun on_a_projection_class_marten_creates_the_aggregate_for_that_event_through_the_create_of_its_base_type() {
        for (path in projectionClasses) {
            assertEquals(mapOf("created" to "1", "derivedapplied" to "0"), live("baseCreate$path: [derived]"), path)
            assertEquals(mapOf("created" to "1", "derivedapplied" to "1"), live("baseCreate$path: [derived,derived]"), path)
            assertEquals(mapOf("created" to "1", "derivedapplied" to "1"), live("baseCreate$path: [base,derived]"), path)
        }
    }

    @Test
    fun marten_gives_an_event_to_the_most_derived_class_and_to_a_class_ahead_of_an_interface() {
        assertEquals(mapOf("baseapplied" to "0", "derivedapplied" to "1"), live("baseAndDerived: [derived]"))
        // on every path, whichever of the two is declared first
        for (path in paths) {
            assertEquals(mapOf("markerapplied" to "0", "baseapplied" to "1"), live("interfaceFirst$path: [derivedMarked]"), path)
            assertEquals(mapOf("markerapplied" to "0", "baseapplied" to "1"), live("classFirst$path: [derivedMarked]"), path)
        }
    }

    @Test
    fun marten_ends_an_aggregate_at_the_ending_event_and_goes_on_with_the_events_behind_it() {
        for (k in endingKinds) {
            assertEquals(null, live("$k: [a,b,c]"), k)
            assertEquals(mapOf("version" to "5", "starts" to "1", "bumps" to "1"), live("$k: [a,b,c,a,b]"), k)
            assertEquals(mapOf("version" to "4", "starts" to "1", "bumps" to "0"), live("$k: [a,b],[c,a]"), k)
        }
        // conventional methods build an aggregate for an event that is only applied; this explicit evolve does not
        for (k in listOf("endsLive", "endsInline", "endsSoftly", "deletedLive", "deletedInline")) {
            assertEquals(mapOf("version" to "4", "starts" to "0", "bumps" to "1"), live("$k: [a,b],[c],[b]"), k)
        }
        for (k in listOf("evolvedLive", "evolvedInline")) assertEquals(null, live("$k: [a,b],[c],[b]"), k)
    }

    @Test
    fun marten_deletes_the_snapshot_at_the_ending_event_and_stores_one_that_starts_again() {
        for (k in listOf("endsInline", "deletedInline", "evolvedInline")) {
            // never stored when the stream ends in the save that starts it
            assertEquals(listOf<Row?>(null), rows("$k: [a,b,c]"), k)
            val ended = rows("$k: [a,b],[c]")
            assertEquals(Row(2, false, mapOf("version" to "2", "starts" to "1", "bumps" to "1")), ended[0], k)
            assertEquals(null, ended[1], k)
            // started again in a later save: a new row at the stream's version, with 0 in the JSON as after any append
            assertEquals(Row(5, false, mapOf("version" to "0", "starts" to "1", "bumps" to "1")), rows("$k: [a,b],[c],[a,b]")[2], k)
            // ended and started again in one save: the row is stored once, as the events behind the ending one left it
            assertEquals(Row(4, false, mapOf("version" to "0", "starts" to "1", "bumps" to "0")), rows("$k: [a,b],[c,a]")[1], k)
        }
    }

    @Test
    fun marten_marks_a_soft_deleted_snapshot_and_a_later_event_brings_it_back_with_what_it_held() {
        val ended = rows("endsSoftly: [a,b],[c]")
        assertEquals(Row(2, true, mapOf("version" to "2", "starts" to "1", "bumps" to "1")), ended[1], "the row stays, marked, at the revision it had")
        // the save that starts the aggregate again reads the marked row as the snapshot: nothing is created, and
        // the events are applied to what the row held, where a live aggregation starts from nothing
        assertEquals(Row(5, false, mapOf("version" to "0", "starts" to "1", "bumps" to "2")), rows("endsSoftly: [a,b],[c],[a,b]")[2])
        assertEquals(mapOf("version" to "5", "starts" to "1", "bumps" to "1"), live("endsSoftly: [a,b],[c],[a,b]"))
        assertEquals(Row(4, false, mapOf("version" to "0", "starts" to "1", "bumps" to "2")), rows("endsSoftly: [a,b],[c],[b]")[2])
    }
}
