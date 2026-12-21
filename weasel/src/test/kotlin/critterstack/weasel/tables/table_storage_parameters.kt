package critterstack.weasel.tables

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/table_storage_parameters`: the CREATE half. Reading `reloptions` back with
 * FetchExisting and the ALTER … SET / RESET deltas are issue #6, and the per-partition WITH clauses are the
 * partitioning port's. The round trip is checked against `pg_class.reloptions` directly, in the schema `tbl_storage`.
 */
class table_storage_parameters {
    companion object {
        const val SCHEMA = "tbl_storage"

        @JvmStatic @BeforeAll fun create() = TestSchemas.reset(SCHEMA)

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private fun newTable(name: String = "people", configure: Table.() -> Unit = {}): Table = Table("$SCHEMA.$name").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        configure()
    }

    private fun ddlLinesFor(table: Table): List<String> =
        SqlText().also { table.writeCreateStatement(PostgresqlMigrator(), it) }.toString().lines()

    @Test
    fun no_storage_parameters_writes_no_with_clause() {
        assertTrue(ddlLinesFor(newTable()).none { it.contains("WITH", ignoreCase = true) })
    }

    @Test
    fun create_statement_writes_the_with_clause_after_the_column_list() {
        val table = newTable {
            fillFactor = 70
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.05"
        }
        assertTrue(") WITH (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.05);" in ddlLinesFor(table))
    }

    @Test
    fun fill_factor_is_a_view_over_the_storage_parameters() {
        val table = newTable()
        assertNull(table.fillFactor)

        table.fillFactor = 80
        assertEquals(80, table.storageParameters["fillfactor"])

        table.fillFactor = null
        assertEquals(0, table.storageParameters.count)
    }

    @Test
    fun toast_parameters_are_rejected() {
        val table = newTable { storageParameters["toast.autovacuum_enabled"] = "false" }
        val exception = assertThrows(IllegalStateException::class.java) { ddlLinesFor(table) }
        assertTrue(exception.message!!.contains("toast.autovacuum_enabled"))
    }

    @Test
    fun create_and_fetch_round_trip_reads_the_parameters_back() {
        val table = newTable("round_trip") {
            fillFactor = 70
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.05"
            storageParameters["autovacuum_enabled"] = "false"
        }
        TestSchemas.create(table)

        assertEquals("fillfactor=70,autovacuum_vacuum_scale_factor=0.05,autovacuum_enabled=false", reloptions("round_trip"))
    }

    @Test
    fun fetching_a_table_without_parameters_gives_an_empty_collection() {
        TestSchemas.create(newTable("no_parameters"))
        assertNull(reloptions("no_parameters"))
    }

    // -- issue #1, beyond Weasel's class

    /** Weasel wrote `[A-Za-z0-9_.+-]+` bare, so `1--` commented out the rest of the line. */
    @Test
    fun a_value_that_is_not_a_plain_number_or_word_is_written_as_a_literal() {
        val table = newTable { storageParameters["fillfactor"] = "70); drop table victim; --" }
        assertTrue(") WITH (fillfactor = '70); drop table victim; --');" in ddlLinesFor(table))

        val comment = newTable { storageParameters["fillfactor"] = "1--" }
        assertTrue(") WITH (fillfactor = '1--');" in ddlLinesFor(comment))
    }

    @Test
    fun a_hostile_value_reaches_postgresql_as_a_value() {
        val table = newTable("hostile") { storageParameters["vacuum_index_cleanup"] = "auto'); drop table victim; --" }
        val error = assertThrows(java.sql.SQLException::class.java) { TestSchemas.create(table) }
        // 22023 invalid_parameter_value: the whole text was one value
        assertEquals("22023", error.sqlState)
        assertFalse(TestSchemas.tableExists(SCHEMA, "hostile"))
    }

    @Test
    fun a_word_value_is_written_bare_and_folded_like_any_keyword() {
        val table = newTable("word") { storageParameters["vacuum_index_cleanup"] = "AUTO" }
        assertTrue(") WITH (vacuum_index_cleanup = AUTO);" in ddlLinesFor(table))
        TestSchemas.create(table)
        assertEquals("vacuum_index_cleanup=auto", reloptions("word"))
    }

    @Test
    fun a_parameter_name_that_is_not_a_plain_word_is_refused() {
        for (name in listOf("fillfactor = 1) ; drop table victim; --", "fill factor", "\"fillfactor\"", "1fillfactor")) {
            val table = newTable { storageParameters[name] = 70 }
            val exception = assertThrows(IllegalStateException::class.java) { ddlLinesFor(table) }
            assertTrue(exception.message!!.contains("invalid storage parameter name"), exception.message)
        }
    }

    @Test
    fun values_render_by_type() {
        val table = newTable {
            storageParameters["a"] = 70
            storageParameters["b"] = 1000L
            storageParameters["c"] = 0.05
            storageParameters["d"] = 70.0
            storageParameters["e"] = true
            storageParameters["f"] = java.math.BigDecimal("0.0100")
        }
        assertTrue(") WITH (a = 70, b = 1000, c = 0.05, d = 70, e = True, f = 0.01);" in ddlLinesFor(table))
    }

    private fun reloptions(table: String): String? = TestSchemas.scalarText(
        "select array_to_string(c.reloptions, ',') from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?",
        SCHEMA, table,
    )
}
