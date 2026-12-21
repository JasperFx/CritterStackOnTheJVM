package critterstack.weasel

import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `delimited_schema_name_round_trip` (weasel#499). The migration halves (a second
 * check reports nothing, a later change is applied) are issue #6; the model half, and the table's DDL reaching the
 * schema the catalog reports, are here. The schema is `tbl_RoundTripMixed` (Weasel's `RoundTripMixed`).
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
}
