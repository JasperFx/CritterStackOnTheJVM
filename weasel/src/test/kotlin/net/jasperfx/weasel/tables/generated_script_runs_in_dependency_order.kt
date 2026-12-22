package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.SchemaObjectOrdering
import net.jasperfx.weasel.tables.Deltas.assertMigrationIsComplete
import net.jasperfx.weasel.tables.Deltas.createInDatabase
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException

/**
 * Port of Weasel.Postgresql.Tests `Tables/generated_script_runs_in_dependency_order` (weasel#677, #681), in the schema
 * `t6_scriptorder`. Weasel's `DatabaseWithTables.ToDatabaseScript()` is [SchemaObjectOrdering.toCreationScript] here;
 * the script is executed, because only executing it proves it runs. `a_reference_across_features_still_runs` needs
 * feature schemas, which the port does not have (ledger).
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
