package net.jasperfx.interop

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * Finding of issue #24: which of Marten 10's default-on event features change the schema. The JVM store always runs
 * the defaults, so a .NET store sharing its schema must not turn off any feature whose "off" schema differs.
 *
 * Measured, not read from the source: .NET Marten creates one schema per shape (the default, and the default with one
 * feature off), and weasel's diff of the default schema's model against each of the others says what differs. .NET
 * Marten's own migration (the default configuration against the other schema) is recorded beside it. The append
 * modes and the optional metadata are measured the same way. The table is written to
 * `build/spike-results/interop-default-on-features.md`; the expectations below pin it, so a new Marten pin that
 * moves a feature in or out of the schema fails here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DefaultOnFeatureSchemaTests {
    private val baseline = InteropShapes.schemaFor(InteropShapes.DEFAULT, "_features")
    private class Measured(val shape: String, val option: String, val weasel: List<String>, val onlyInDefault: List<String>, val onlyInVariant: List<String>, val dotnet: List<String>) {
        val changesSchema get() = weasel.isNotEmpty() || onlyInDefault.isNotEmpty() || onlyInVariant.isNotEmpty() || dotnet.isNotEmpty()
    }
    private val measured = LinkedHashMap<String, Measured>()

    @BeforeAll
    fun measure() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", InteropShapes.DEFAULT, baseline)
        val variants = InteropShapes.defaultOnFeaturesOff + mapOf(
            InteropShapes.RICH to "Events.AppendMode = Rich",
            InteropShapes.QUICK to "Events.AppendMode = Quick",
            InteropShapes.METADATA to "Events.MetadataConfig.EnableAll()",
            InteropShapes.STRING_STREAMS to "Events.StreamIdentity = AsString (the control)",
        )
        for ((shape, option) in variants) {
            val schema = InteropShapes.schemaFor(shape, "_features")
            DotnetHarness.run("create-schema", shape, schema)
            Db.connect().use { conn ->
                val variant = SchemaSnapshot.read(conn, schema).names
                val default = SchemaSnapshot.read(conn, baseline)
                val defaultNames = default.names
                // objects of the default schema that the variant also has, compared where they stand in the variant
                val shared = default.movedTo(schema).objects.filter { o -> variant.any { it.substringAfter(' ') == o.identifier.name.value } }
                val diff = SchemaDiff.of(conn, shared)
                // and .NET Marten's own verdict: the default configuration against the variant's schema
                val dotnet = DotnetHarness.run("assert-schema", InteropShapes.DEFAULT, schema)["deltas"].items()
                    .map { it["name"].asString().substringAfter('.') + ": " + it["difference"].asString() }
                measured[shape] = Measured(shape, option, diff.differences, (defaultNames - variant).toList(), (variant - defaultNames).toList(), dotnet)
            }
        }

        val file = "interop-default-on-features"
        val marten = DotnetHarness.martenVersion
        val postgres = postgresMajor()
        Results.line(file, "Measured against Marten $marten on PostgreSQL $postgres.")
        Results.line(file, "")
        Results.line(file, "| Shape | Setting | Changes the schema | weasel's diff (default model against this schema) | Only in the default schema | Only in this schema | .NET Marten's migration (default configuration against this schema) |")
        Results.line(file, "|---|---|---|---|---|---|---|")
        for (m in measured.values) {
            fun cell(items: List<String>) = if (items.isEmpty()) "none" else items.joinToString("<br>") { "`" + it + "`" }
            val changed = if (m.changesSchema) "**yes**" else "no"
            Results.line(file, "| `" + m.shape + "` | `" + m.option + "` | " + changed + " | " + cell(m.weasel) + " | " + cell(m.onlyInDefault) + " | " + cell(m.onlyInVariant) + " | " + cell(m.dotnet) + " |")
        }
    }

    private fun weaselDiff(shape: String): List<String> = measured.getValue(shape).weasel
    private fun changes(shape: String): Boolean = measured.getValue(shape).changesSchema

    @Test
    fun `weasel's diff and dotnet Marten's migration name the same objects for every shape`() {
        for (m in measured.values) {
            assertEquals(m.dotnet.map { it.substringBefore(':') }.toSet(), (m.weasel.map { it.substringBefore(':') } + m.onlyInDefault.map { it.substringAfter(' ') }).toSet(),
                "shape ${m.shape}: the objects in the diff by weasel plus the objects only the default has, against the deltas by Marten")
        }
    }

    @Test
    fun `of the five default-on features only bigint events changes the schema when turned off`() {
        assertEquals(
            mapOf(
                "no-bigint-events" to true,
                "no-advanced-async-tracking" to false,
                "no-extended-progression-tracking" to false,
                "no-event-skipping" to false,
                "no-inline-side-effects" to false,
            ),
            InteropShapes.defaultOnFeaturesOff.keys.associateWith { changes(it) },
            "see build/spike-results/interop-default-on-features.md",
        )
    }

    @Test
    fun `turning bigint events off changes the append function and no table`() {
        // mt_events.seq_id and version, and mt_streams.version, are bigint either way; the function's version and
        // sequence types and its return type follow the setting
        assertEquals(listOf("mt_quick_append_events: UPDATE"), weaselDiff("no-bigint-events"))
    }

    @Test
    fun `the append mode changes the append function and nothing else`() {
        assertEquals(listOf("mt_quick_append_events: UPDATE"), weaselDiff(InteropShapes.RICH))
        assertEquals(listOf("mt_quick_append_events: UPDATE"), weaselDiff(InteropShapes.QUICK))
    }

    @Test
    fun `the optional metadata changes the append function and nothing else`() {
        // the four columns are in mt_events either way; only the function's parameters follow the setting
        assertEquals(listOf("mt_quick_append_events: UPDATE"), weaselDiff(InteropShapes.METADATA))
    }

    @Test
    fun `the diff is not blind - string stream ids change the event tables too`() {
        // the control: a setting known to change tables shows up in tables, in weasel's diff and in Marten's own
        val control = weaselDiff(InteropShapes.STRING_STREAMS)
        assertTrue(control.containsAll(listOf("mt_events: UPDATE", "mt_streams: UPDATE", "mt_quick_append_events: UPDATE")), control.toString())
    }
}
