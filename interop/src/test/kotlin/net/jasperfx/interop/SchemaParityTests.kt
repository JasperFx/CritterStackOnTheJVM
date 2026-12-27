package net.jasperfx.interop

import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Check 1 of issue #24: schema parity, both ways, through weasel's diff.
 *
 *  - .NET to JVM: .NET Marten creates a schema from a shape; weasel's diff of the JVM's schema objects against it is empty.
 *  - JVM to .NET: the JVM creates a schema from its objects; .NET Marten's own migration finds nothing to change in it.
 *
 * Each direction runs twice: on a stand-in (weasel's model of the schema .NET created, read back by introspection,
 * which proves the plumbing and weasel's introspection and DDL against Marten's real schema), and on the JVM store's
 * own objects ([JvmStoreSchema], #32), which is the parity check proper: for Guid and string stream ids, with and
 * without conjoined tenancy, with the optional metadata and the optional indexes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaParityTests {
    @BeforeAll
    fun createTheDotnetSchemas() {
        DotnetHarness.assumeAvailable()
        // the table the foreign key shape points at outside every store's schema
        Db.connect().use { conn -> ForeignKeyShapes.ensureExternalTable(conn) }
        for (shape in InteropShapes.parity) DotnetHarness.run("create-schema", shape, InteropShapes.schemaFor(shape))
    }

    fun shapes(): List<String> = InteropShapes.parity

    /**
     * The shapes weasel can write again from what it read. Not the ten with indexes over expressions (#42: the
     * computed indexes, the duplicated fields' and the search indexes; #54: the refused saves'): weasel prints an index it read from the
     * catalog in its comparison form, the parentheses around an expression gone, and PostgreSQL takes
     * `data ->> 'Name'` as an index column only inside parentheses. The store's own objects for those shapes are
     * created and checked by the two tests after this one.
     */
    fun shapesWeaselWritesAgain(): List<String> =
        InteropShapes.parity - setOf(InteropShapes.INDEXES, InteropShapes.INDEXES_STRING_ENUMS) - InteropShapes.duplicated.toSet() - InteropShapes.search.toSet() - RefusedSaveShapes.names.toSet()

    // ---------------------------------------------------------------- .NET creates, weasel diffs

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `weasel reads back every object dotnet Marten created and finds no difference`(shape: String) {
        val schema = InteropShapes.schemaFor(shape)
        Db.connect().use { conn ->
            val snapshot = SchemaSnapshot.read(conn, schema)
            assertTrue(snapshot.names.containsAll(listOf("table mt_events", "table mt_streams", "function mt_quick_append_events", "sequence mt_events_sequence")),
                "the event store's objects are in $schema: ${snapshot.names}")
            assertNoDifference(SchemaDiff.of(conn, snapshot.objects), "weasel's model of $schema, read back, against $schema itself")
            Results.line("interop-schema-parity", "- `$shape` (Marten ${DotnetHarness.martenVersion}): weasel read back ${snapshot.tables.size} tables, " +
                "${snapshot.functions.size} functions and ${snapshot.sequences.size} sequence(s) of the schema .NET Marten created, and its diff against that schema is empty.")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `the JVM store's schema objects match the schema dotnet Marten created`(shape: String) {
        val schema = InteropShapes.schemaFor(shape)
        val objects = JvmStoreSchema.objectsFor(shape, schema)
        Db.connect().use { conn ->
            assertNoDifference(SchemaDiff.of(conn, objects), "the JVM store's objects for '$shape' against the schema .NET Marten created")
            // and nothing .NET created is unknown to the JVM store
            val created = SchemaSnapshot.read(conn, schema).names
            val known = objects.map { it.identifier.name.value }.toSet()
            assertEquals(emptyList<String>(), created.filter { it.substringAfter(' ') !in known }, "objects .NET Marten created that the JVM store does not define")
            Results.line("interop-schema-parity", "- `$shape`: the JVM store's ${objects.size} objects match the schema .NET Marten created, and .NET created nothing the store does not define.")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `the JVM store asserts that the schema dotnet Marten created matches its configuration`(shape: String) {
        // The store's own path: its startup checks, then weasel's migration of every feature, schema check included
        JvmStoreSchema.storeFor(shape, InteropShapes.schemaFor(shape)).storage.assertDatabaseMatchesConfiguration()
    }

    // ---------------------------------------------------------------- the JVM creates, .NET Marten diffs

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapesWeaselWritesAgain")
    fun `a schema weasel writes from that model passes dotnet Marten's own check`(shape: String) {
        val target = InteropShapes.schemaFor(shape, "_weasel")
        val standIn = Db.connect().use { conn -> SchemaSnapshot.read(conn, InteropShapes.schemaFor(shape)).movedTo(target).objects }
        createAndAskDotnet(shape, target, standIn)
        Results.line("interop-schema-parity", "- `$shape`: weasel wrote ${standIn.size} objects of that model as its own DDL into `$target`, and Marten's migration against it is empty.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `a schema the JVM store creates passes dotnet Marten's own check`(shape: String) {
        val target = InteropShapes.schemaFor(shape, "_jvm")
        createAndAskDotnet(shape, target, JvmStoreSchema.objectsFor(shape, target))
        Results.line("interop-schema-parity", "- `$shape`: the JVM store created its objects in `$target`, and Marten's migration against it is empty.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `a schema the JVM store applies through its own migration passes dotnet Marten's own check`(shape: String) {
        val target = InteropShapes.schemaFor(shape, "_jvm_apply")
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, target) }
        // The store creates the schema itself, under its advisory lock, as an application's first start does
        JvmStoreSchema.storeFor(shape, target).storage.applyAllConfiguredChangesToDatabase()
        val verdict = DotnetHarness.run("assert-schema", shape, target)
        assertEquals("None", verdict["difference"].asString()) {
            "Marten ${DotnetHarness.martenVersion} would change $target, which the JVM store applied for '$shape':\n" + verdict["updateSql"].asString()
        }
    }

    /** Create [objects] in an empty [schema] with weasel's own DDL, then ask .NET Marten for its migration against it. */
    private fun createAndAskDotnet(shape: String, schema: String, objects: List<SchemaObject>) {
        Db.connect().use { conn ->
            SchemaObjects.resetSchema(conn, schema)
            SchemaObjects.migrate(objects, conn, AutoCreate.ALL)
        }
        val verdict = DotnetHarness.run("assert-schema", shape, schema)
        assertEquals("None", verdict["difference"].asString()) {
            "Marten ${DotnetHarness.martenVersion} would change $schema, which the JVM created for '$shape':\n" +
                verdict["deltas"].items().joinToString("\n") { it["name"].asString() + ": " + it["difference"].asString() } + "\n" + verdict["updateSql"].asString()
        }
    }

    private fun assertNoDifference(diff: SchemaDiff, what: String) {
        assertTrue(diff.isEmpty) { "$what: $diff\n${diff.updateSql()}" }
    }
}
