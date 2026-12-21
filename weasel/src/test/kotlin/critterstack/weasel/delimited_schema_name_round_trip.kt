package critterstack.weasel

import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `delimited_schema_name_round_trip` (weasel#499): a schema that arrived delimited is
 * held bare, so the table is read back and later changes reach the database. The schema is `tbl_RoundTripMixed`
 * (Weasel's `RoundTripMixed`).
 */
class delimited_schema_name_round_trip {
    companion object {
        const val SCHEMA = "tbl_RoundTripMixed"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private fun build(): Table = Table("\"tbl_RoundTripMixed\".things").apply { addColumn("id", "integer").asPrimaryKey() }

    @Test
    fun the_schema_is_held_without_its_delimiters() {
        assertEquals(SCHEMA, build().identifier.schema.value)
        assertEquals("things", build().identifier.name.value)
    }

    @Test
    fun the_table_lands_in_the_schema_the_catalog_reports() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(build())
        assertTrue(TestSchemas.tableExists(SCHEMA, "things"))
    }

    private fun build(withSecondColumn: Boolean): Table = build().apply { if (withSecondColumn) addColumn("added_later", "varchar").allowNulls() }

    @Test
    fun a_second_check_reports_nothing_to_do() {
        TestSchemas.drop(SCHEMA)
        Db.connect().use { c ->
            val first = SchemaMigration.determine(c, build(false))
            assertEquals(SchemaPatchDifference.CREATE, first.difference)
            PostgresqlMigrator().applyAll(c, first, AutoCreate.CREATE_OR_UPDATE)

            // Pre-fix this was CREATE again, forever
            assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(c, build(false)).difference)
        }
    }

    /** The one that matters: a change made after the table exists reaches the database. */
    @Test
    fun a_later_change_is_applied_rather_than_silently_discarded() {
        TestSchemas.drop(SCHEMA)
        Db.connect().use { c ->
            PostgresqlMigrator().applyAll(c, SchemaMigration.determine(c, build(false)), AutoCreate.CREATE_OR_UPDATE)

            val migration = SchemaMigration.determine(c, build(true))
            // Pre-fix: CREATE, written as CREATE TABLE IF NOT EXISTS, which did nothing at all
            assertEquals(SchemaPatchDifference.UPDATE, migration.difference)
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)
        }
        assertEquals(1L, Db.scalarLong(
            "select count(*) from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?",
            SCHEMA, "things", "added_later"), "the added column never reached the database")
    }
}
