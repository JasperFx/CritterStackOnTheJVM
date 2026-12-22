package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.tables.Deltas.assertMigrationIsComplete
import net.jasperfx.weasel.tables.Deltas.createInDatabase
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/foreign_key_cycles` (issue #6), in the schema `t6_fkcycles`. Weasel's
 * `DatabaseWithTables.ApplyAllConfiguredChangesToDatabaseAsync` is [SchemaMigration.determine] and
 * `PostgresqlMigrator.applyAll` under [AutoCreate.ALL] here; `AssertDatabaseMatchesConfigurationAsync` is a migration
 * with no difference.
 */
class foreign_key_cycles {
    companion object {
        const val SCHEMA = "t6_fkcycles"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)

        fun buildTable(name: String, linkedTable: String, foreignKeyName: String): Table {
            val table = Table(DbObjectName(SCHEMA, name))
            table.addColumn("id", "integer").asPrimaryKey()
            table.addColumn("other_id", "integer").allowNulls()
            table.foreignKeys += ForeignKey(foreignKeyName).apply {
                this.linkedTable = DbObjectName(SCHEMA, linkedTable)
                columnNames = listOf("other_id")
                linkedNames = listOf("id")
            }
            return table
        }
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun constraintExists(name: String): Boolean =
        Db.scalarLong("select count(*) from pg_constraint where conname = ? and contype = 'f'", name) == 1L

    @Test
    fun mutually_referencing_tables_are_created_from_scratch() {
        val a = buildTable("fk_cycle_a", "fk_cycle_b", "fk_cycle_a_to_b")
        val b = buildTable("fk_cycle_b", "fk_cycle_a", "fk_cycle_b_to_a")
        createInDatabase(a, b)

        assertTrue(constraintExists("fk_cycle_a_to_b"))
        assertTrue(constraintExists("fk_cycle_b_to_a"))
        assertMigrationIsComplete(a, b)
    }

    @Test
    fun a_partially_created_cycle_is_completed_by_the_next_apply() {
        val withoutForeignKey = Table(DbObjectName(SCHEMA, "fk_half_a"))
        withoutForeignKey.addColumn("id", "integer").asPrimaryKey()
        withoutForeignKey.addColumn("other_id", "integer").allowNulls()
        createInDatabase(withoutForeignKey)

        createInDatabase(buildTable("fk_half_a", "fk_half_b", "fk_half_a_to_b"), buildTable("fk_half_b", "fk_half_a", "fk_half_b_to_a"))

        assertTrue(constraintExists("fk_half_a_to_b"))
        assertTrue(constraintExists("fk_half_b_to_a"))
    }

    @Test
    fun an_acyclic_migration_generates_exactly_the_same_ddl_as_before() {
        val parent = Table(DbObjectName(SCHEMA, "fk_parent"))
        parent.addColumn("id", "integer").asPrimaryKey()
        val child = buildTable("fk_child", "fk_parent", "fk_child_to_parent")

        val migrator = PostgresqlMigrator()
        val migration = SchemaMigration(listOf(TableDelta(parent, null), TableDelta(child, null)))

        val actual = SqlText().also { migration.writeAllUpdates(it, migrator, AutoCreate.ALL) }.toString()
        val expected = SqlText().also { parent.writeCreateStatement(migrator, it); child.writeCreateStatement(migrator, it) }.toString()
        assertEquals(expected, actual)
    }
}
