package critterstack.weasel.tables

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/table_storage_parameters`. The CREATE half (#5) is checked against
 * `pg_class.reloptions` directly, in the schema `tbl_storage`. The delta half (#6: reading reloptions back,
 * ALTER … SET / RESET, per-partition parameters) runs in the schema `t6_storage`, reset by each of its tests.
 */
class table_storage_parameters {
    companion object {
        const val SCHEMA = "tbl_storage"

        @JvmStatic @BeforeAll fun create() = TestSchemas.reset(SCHEMA)

        const val DELTA_SCHEMA = "t6_storage"

        @JvmStatic @AfterAll fun drop() {
            TestSchemas.drop(SCHEMA)
            TestSchemas.drop(DELTA_SCHEMA)
        }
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

    // -- issue #6: the delta half, in t6_storage

    private fun deltaTable(configure: Table.() -> Unit = {}): Table = Table("$DELTA_SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        configure()
    }

    private fun partitionLines(table: Table): List<String> = ddlLinesFor(table).filter { it.contains("PARTITION OF", ignoreCase = true) }

    private fun updateScript(delta: TableDelta): String = SqlText().also { delta.writeUpdate(PostgresqlMigrator(), it) }.toString()

    private fun rollbackScript(delta: TableDelta): String = SqlText().also { delta.writeRollback(PostgresqlMigrator(), it) }.toString()

    private fun createDeltaTable(table: Table) {
        TestSchemas.reset(DELTA_SCHEMA)
        Deltas.createInDatabase(table)
    }

    @Test
    fun partitioned_parent_does_not_get_the_with_clause_but_every_partition_does() {
        val table = newTable {
            fillFactor = 70
            addColumn("role", "varchar").partitionByListValues().addPartition("admin", "admin").addPartition("super", "super")
        }
        assertTrue(ddlLinesFor(table).none { it.startsWith(") WITH") })

        val partitions = partitionLines(table)
        assertEquals(3, partitions.size) // two declared + default
        assertTrue(partitions.all { it.contains("WITH (fillfactor = 70);") }, partitions.toString())
    }

    @Test
    fun range_and_hash_partitions_carry_the_parameters_too() {
        val range = newTable {
            fillFactor = 60
            partitionByRange("first_name").addRange("m", "m", "mz")
        }
        val rangeLines = partitionLines(range)
        assertEquals(2, rangeLines.size) // one declared + default
        assertTrue(rangeLines.all { it.contains("WITH (fillfactor = 60);") }, rangeLines.toString())

        val hash = newTable {
            fillFactor = 60
            partitionByHash(critterstack.weasel.tables.partitioning.HashPartitioning(listOf("first_name"), listOf("one", "two")))
        }
        val hashLines = partitionLines(hash)
        assertEquals(2, hashLines.size)
        assertTrue(hashLines.all { it.contains("WITH (fillfactor = 60);") }, hashLines.toString())
    }

    @Test
    fun matching_parameters_yield_no_delta() {
        val table = deltaTable {
            fillFactor = 70
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.05"
        }
        createDeltaTable(table)

        val delta = Deltas.findDelta(table)
        assertFalse(delta.hasChanges())
        assertEquals(critterstack.weasel.schema.SchemaPatchDifference.NONE, delta.difference)
    }

    @Test
    fun table_without_declared_parameters_has_no_delta_even_when_the_database_has_some() {
        createDeltaTable(deltaTable { fillFactor = 70 })
        assertFalse(Deltas.findDelta(deltaTable()).hasChanges())
    }

    @Test
    fun numeric_values_compare_numerically_and_case_insensitively() {
        createDeltaTable(deltaTable {
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.050"
            storageParameters["autovacuum_enabled"] = "false"
        })

        assertFalse(Deltas.findDelta(deltaTable {
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.05"
            storageParameters["autovacuum_enabled"] = "FALSE"
        }).hasChanges())
    }

    @Test
    fun undeclared_actual_parameters_are_ignored() {
        createDeltaTable(deltaTable {
            fillFactor = 70
            storageParameters["autovacuum_vacuum_threshold"] = 1000
        })
        assertFalse(Deltas.findDelta(deltaTable { fillFactor = 70 }).hasChanges())
    }

    @Test
    fun changed_parameter_is_an_update_with_an_alter_and_a_restoring_rollback() {
        createDeltaTable(deltaTable { fillFactor = 70 })

        val expected = deltaTable {
            fillFactor = 60
            storageParameters["autovacuum_vacuum_scale_factor"] = "0.01"
        }
        val delta = Deltas.findDelta(expected)
        assertEquals(critterstack.weasel.schema.SchemaPatchDifference.UPDATE, delta.difference)
        assertTrue(updateScript(delta).contains("ALTER TABLE t6_storage.people SET (fillfactor = 60, autovacuum_vacuum_scale_factor = 0.01);"))

        val rollback = rollbackScript(delta)
        assertTrue(rollback.contains("ALTER TABLE t6_storage.people SET (fillfactor = 70);"), rollback)
        assertTrue(rollback.contains("ALTER TABLE t6_storage.people RESET (autovacuum_vacuum_scale_factor);"), rollback)

        Deltas.applyChanges(expected)

        val existing = Deltas.fetchExisting(expected)!!
        assertEquals("60", existing.storageParameters["fillfactor"])
        assertEquals("0.01", existing.storageParameters["autovacuum_vacuum_scale_factor"])
        assertFalse(Deltas.findDelta(expected).hasChanges())
    }

    @Test
    fun declared_parameter_on_a_table_that_has_none_is_an_update() {
        createDeltaTable(deltaTable())

        val expected = deltaTable { fillFactor = 85 }
        assertEquals(critterstack.weasel.schema.SchemaPatchDifference.UPDATE, Deltas.findDelta(expected).difference)
        Deltas.applyChanges(expected)

        assertEquals(85, Deltas.fetchExisting(expected)!!.fillFactor)
    }

    private fun partitionedTable(fillFactor: Int): Table = deltaTable {
        this.fillFactor = fillFactor
        addColumn("role", "varchar").partitionByListValues().addPartition("admin", "admin").addPartition("super", "super")
    }

    @Disabled("needs the index/partition introspection port: PartitionIntrospection.read/compare")
    @Test
    fun partitioned_table_parameters_land_on_the_partitions_and_round_trip_without_delta() {
        val table = partitionedTable(70)
        createDeltaTable(table)

        val existing = Deltas.fetchExisting(table)!!
        // PostgreSQL rejects parameters on the parent, so none are there
        assertEquals(0, existing.storageParameters.count)
        assertEquals(3, existing.partitionStorageParameters.size)
        assertTrue(existing.partitionStorageParameters.values.all { it["fillfactor"] == "70" })

        assertFalse(Deltas.findDelta(table).hasChanges())
    }

    @Disabled("needs the index/partition introspection port: PartitionIntrospection.read/compare")
    @Test
    fun partitioned_table_change_alters_each_existing_partition() {
        createDeltaTable(partitionedTable(70))

        val expected = partitionedTable(55)
        val delta = Deltas.findDelta(expected)
        assertEquals(critterstack.weasel.schema.SchemaPatchDifference.UPDATE, delta.difference)

        val script = updateScript(delta)
        assertTrue(script.contains("ALTER TABLE t6_storage.people_admin SET (fillfactor = 55);"), script)
        assertTrue(script.contains("ALTER TABLE t6_storage.people_super SET (fillfactor = 55);"), script)
        assertTrue(script.contains("ALTER TABLE t6_storage.people_default SET (fillfactor = 55);"), script)
        assertFalse(script.contains("ALTER TABLE t6_storage.people SET"), script)

        Deltas.applyChanges(expected)

        assertFalse(Deltas.findDelta(expected).hasChanges())
        assertTrue(Deltas.fetchExisting(expected)!!.partitionStorageParameters.values.all { it["fillfactor"] == "55" })
    }

    private fun reloptions(table: String): String? = TestSchemas.scalarText(
        "select array_to_string(c.reloptions, ',') from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?",
        SCHEMA, table,
    )
}
