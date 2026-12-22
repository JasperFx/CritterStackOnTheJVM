package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.migrations.FeatureSchema
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.migrations.M6
import net.jasperfx.weasel.migrations.PostgresqlDatabase
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaObjectOrdering
import net.jasperfx.weasel.tables.Deltas.assertMigrationIsComplete
import net.jasperfx.weasel.tables.Deltas.createInDatabase
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Port of Weasel.Postgresql.Tests `Tables/generated_script_runs_in_dependency_order` (weasel#677, #681), in the schema
 * `t6_scriptorder`. Weasel's `DatabaseWithTables.ToDatabaseScript()` is [SchemaObjectOrdering.toCreationScript] in the
 * rows over one set of tables; the rows across feature schemas (#26) go through a [PostgresqlDatabase]. The script is
 * executed, because only executing it proves it runs.
 */
class generated_script_runs_in_dependency_order {
    companion object {
        const val SCHEMA = "t6_scriptorder"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)

        fun table(name: String, vararg references: String): Table {
            val table = Table(DbObjectName(SCHEMA, name))
            table.addColumn("id", "integer").asPrimaryKey()
            for (reference in references) {
                table.addColumn("${reference}_id", "integer").allowNulls()
                table.foreignKeys += ForeignKey("fk_${name}_to_$reference").apply {
                    linkedTable = DbObjectName(SCHEMA, reference)
                    columnNames = listOf("${reference}_id")
                    linkedNames = listOf("id")
                }
            }
            return table
        }
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun constraintCount(): Long = Db.scalarLong(
        "select count(*) from pg_constraint c join pg_namespace n on n.oid = c.connamespace where n.nspname = ? and c.contype = 'f'", SCHEMA)

    private fun execute(vararg tables: Table) = Db.exec(SchemaObjectOrdering.toCreationScript(tables.toList()))

    /** The reported failure, simplest form: a child before its parent. Before the fix, 42P01 on the first REFERENCES. */
    @Test
    fun a_child_yielded_before_its_parent_still_runs() {
        val tables = arrayOf(table("so_child", "so_parent"), table("so_parent"))
        execute(*tables)

        assertEquals(1L, constraintCount())
        assertMigrationIsComplete(*tables)
    }

    @Test
    fun a_chain_yielded_backwards_still_runs() {
        val tables = arrayOf(table("so_c", "so_b"), table("so_b", "so_a"), table("so_a"))
        execute(*tables)

        assertEquals(2L, constraintCount())
        assertMigrationIsComplete(*tables)
    }

    /**
     * The case a per-feature sort cannot reach, and the reason the features themselves are ordered too: the referenced
     * table belongs to a different feature, and `writeScriptsByType` would put it in a different file.
     */
    @Test
    fun a_reference_across_features_still_runs() {
        val children = ScriptOrderFeature("children").apply { tables += table("so_x_child", "so_x_parent") }
        val parents = ScriptOrderFeature("parents").apply { tables += table("so_x_parent") }

        // Deliberately the wrong way round
        MultiFeatureDatabase(M6.dataSource(), children, parents).use { db ->
            Db.exec(db.toDatabaseScript())

            assertEquals(1L, constraintCount())
        }
    }

    /**
     * Not in Weasel's class: the same model through `writeScriptsByType`, one file per feature. `all.sql` runs the
     * files in the order they were written, so the files are executed in that order here.
     */
    @Test
    fun a_reference_across_features_still_runs_from_the_per_feature_scripts(@TempDir directory: Path) {
        val children = ScriptOrderFeature("children").apply { tables += table("so_f_child", "so_f_parent") }
        val parents = ScriptOrderFeature("parents").apply { tables += table("so_f_parent") }

        MultiFeatureDatabase(M6.dataSource(), children, parents).use { db ->
            db.writeScriptsByType(directory)

            val scripts = Files.readAllLines(directory.resolve("all.sql")).filter { it.isNotBlank() }.map { it.removePrefix("\\i ") }
            assertEquals(listOf("schemas.sql", "parents.sql", "children.sql"), scripts)
            for (script in scripts) Db.exec(Files.readString(directory.resolve(script)))

            assertEquals(1L, constraintCount())
            db.assertDatabaseMatchesConfiguration()
        }
    }

    /**
     * Not in Weasel's class: applying needs no ordering of the features. One migration over every feature's objects
     * holds back a foreign key to a table created later in it, whichever feature that table belongs to.
     */
    @Test
    fun a_reference_across_features_is_applied_whatever_the_order_of_the_features() {
        val children = ScriptOrderFeature("children").apply { tables += table("so_a_child", "so_a_parent") }
        val parents = ScriptOrderFeature("parents").apply { tables += table("so_a_parent") }

        MultiFeatureDatabase(M6.dataSource(), children, parents).use { db ->
            db.applyAllConfiguredChangesToDatabase()

            assertEquals(1L, constraintCount())
            db.assertDatabaseMatchesConfiguration()
        }
    }

    /**
     * Not in Weasel's class: a feature's storage is ensured one feature at a time, each in its own migration, so a
     * foreign key cannot be held back across them. The declared dependent types are what create the referenced
     * feature first.
     */
    @Test
    fun ensuring_a_features_storage_creates_the_features_it_depends_on_first() {
        val children = ScriptOrderFeature("children", ChildStorage::class.java, listOf(ParentStorage::class.java))
            .apply { tables += table("so_e_child", "so_e_parent") }
        val parents = ScriptOrderFeature("parents", ParentStorage::class.java).apply { tables += table("so_e_parent") }

        MultiFeatureDatabase(M6.dataSource(), children, parents).use { db ->
            db.ensureStorageExists(ChildStorage::class.java)

            assertTrue(TestSchemas.tableExists(SCHEMA, "so_e_parent"))
            assertTrue(TestSchemas.tableExists(SCHEMA, "so_e_child"))
            assertEquals(1L, constraintCount())
        }
    }

    /** weasel#681: the script re-runs; the trailing foreign keys are guarded. */
    @Test
    fun the_script_re_runs() {
        val tables = arrayOf(table("so_rerun_child", "so_rerun_parent"), table("so_rerun_parent"))
        execute(*tables)
        execute(*tables)

        assertEquals(1L, constraintCount())
        assertMigrationIsComplete(*tables)
    }

    @Test
    fun the_script_re_runs_repeatedly() {
        val tables = arrayOf(table("so_thrice_child", "so_thrice_parent"), table("so_thrice_parent"))
        repeat(3) { execute(*tables) }

        assertEquals(1L, constraintCount())
        assertMigrationIsComplete(*tables)
    }

    /** A mutual reference has no creation order; the migration path, which defers a key, still handles it. */
    @Test
    fun a_mutual_reference_is_still_beyond_a_script_but_not_beyond_a_migration() {
        val tables = arrayOf(table("so_cycle_a", "so_cycle_b"), table("so_cycle_b", "so_cycle_a"))
        assertThrows(SQLException::class.java) { execute(*tables) }

        TestSchemas.reset(SCHEMA)

        createInDatabase(*tables)
        assertEquals(2L, constraintCount())
    }
}

private class ParentStorage

private class ChildStorage

/** Weasel's `ScriptOrderFeature`, with the storage type and dependent types settable for the rows that ensure storage. */
internal class ScriptOrderFeature(
    identifier: String,
    private val type: Class<*>? = null,
    private val dependsOn: List<Class<*>> = emptyList(),
) : FeatureSchemaBase(identifier, PostgresqlMigrator()) {
    val tables = ArrayList<Table>()

    override val storageType: Class<*> get() = type ?: javaClass

    override fun dependentTypes(): List<Class<*>> = dependsOn

    override fun schemaObjects(): Iterable<SchemaObject> = tables
}

/** Weasel's `MultiFeatureDatabase`: the features in a fixed order. Owns its data source. */
internal class MultiFeatureDatabase(dataSource: DataSource, private vararg val features: FeatureSchema) :
    PostgresqlDatabase(MigrationLogger.DEFAULT, AutoCreate.ALL, PostgresqlMigrator(), "multifeature", dataSource) {
    override fun buildFeatureSchemas(): List<FeatureSchema> = features.toList()

    override fun findFeature(featureType: Class<*>): FeatureSchema? = features.firstOrNull { it.storageType == featureType }
}
