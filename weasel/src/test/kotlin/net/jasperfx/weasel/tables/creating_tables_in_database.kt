package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/creating_tables_in_database`, in the schema `tbl_tables` (Weasel's
 * `tables`). There is no migrator yet (issue #6), so "create in the database" executes the table's own DDL and the
 * existence check reads `information_schema`; `MigrateAsync` is the same execution.
 */
class creating_tables_in_database {
    companion object {
        const val SCHEMA = "tbl_tables"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun people(): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
    }

    @Test
    fun migrate_async() {
        val table = people()
        TestSchemas.create(table)
        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
    }

    @Test
    fun migrate_async_with_multiples() {
        val table = people()
        val sequence = Sequence(DbObjectName(SCHEMA, "counter"))

        Db.exec(table.toCreateSql() + sequence.toCreateSql())

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
        assertTrue(TestSchemas.sequenceExists(SCHEMA, "counter"))
    }

    @Test
    fun create_table_in_the_database() {
        val table = people()
        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
        Db.exec("insert into tbl_tables.people (id, first_name, last_name) values (?, ?, ?)", 1, "Elton", "John")
    }

    @Test
    fun create_then_drop() {
        val table = people()
        TestSchemas.create(table)
        TestSchemas.dropObject(table)

        assertFalse(TestSchemas.tableExists(SCHEMA, "people"))
    }

    @Test
    fun create_with_multi_column_pk() {
        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
        assertEquals("id,tenant_id", primaryKeyOf("people"))
    }

    @Test
    fun create_tables_with_foreign_keys_too_in_the_database() {
        val states = Table("$SCHEMA.states")
        states.addColumn("id", "integer").asPrimaryKey()
        TestSchemas.create(states)

        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar").notNull()
        table.addColumn("last_name", "varchar").notNull()
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")

        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
        assertEquals(1L, Db.scalarLong(
            "select count(*) from pg_constraint where conname = ? and contype = 'f' and conrelid = 'tbl_tables.people'::regclass",
            "fkey_people_state_id"))
    }

    /** The guarded foreign key (weasel#681): the same script runs twice. */
    @Test
    fun the_creation_script_runs_twice() {
        val states = Table("$SCHEMA.states")
        states.addColumn("id", "integer").asPrimaryKey()
        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")

        val script = states.toCreateSql() + table.toCreateSql()
        Db.exec(script)
        Db.exec(script)

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
    }

    /** The index options (concurrent, unique, sort order, predicate, nulls) are the index port's. */
    @Test
    fun create_tables_with_indexes_not_concurrently_too_in_the_database() {
        val states = Table("$SCHEMA.states")
        states.addColumn("id", "integer").asPrimaryKey()
        TestSchemas.create(states)

        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar").notNull().addIndex()
        table.addColumn("last_name", "varchar").notNull().addIndex()
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")

        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
        assertEquals(2L, Db.scalarLong(
            "select count(*) from pg_indexes where schemaname = ? and tablename = ? and indexname like 'idx_people_%'", SCHEMA, "people"))
    }

    @Test
    fun create_table_with_name_and_column_using_reserved_keyword() {
        val table = Table("$SCHEMA.order")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")
        table.addColumn("order", "integer")

        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "order"))
        Db.exec("insert into tbl_tables.\"order\" (id, first_name, last_name, \"order\") values (?, ?, ?, ?)", 1, "Elton", "John", 1)
    }

    /** Not in Weasel's class: a mixed-case table, preserved-case columns and a check constraint reach the catalog. */
    @Test
    fun mixed_case_names_and_check_constraints_round_trip_to_the_catalog() {
        val table = Table(DbObjectName(SCHEMA, "MixedPeople"))
        table.preserveIdentifierCase = true
        table.addColumn("Id", "integer").asPrimaryKey()
        table.addColumn("Order Date", "date")
        table.addColumn("Quantity", "integer")
        table.addCheckConstraint("ck_quantity", "\"Quantity\" > 0")

        TestSchemas.create(table)

        assertTrue(TestSchemas.tableExists(SCHEMA, "MixedPeople"))
        assertEquals(1L, Db.scalarLong(
            "select count(*) from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?",
            SCHEMA, "MixedPeople", "Order Date"))
        assertEquals(1L, Db.scalarLong("select count(*) from pg_constraint where conname = ? and contype = 'c'", "ck_quantity"))
    }

    /** The key's columns, in key order. */
    private fun primaryKeyOf(table: String): String? = TestSchemas.scalarText(
        "select string_agg(a.attname, ',' order by k.ord) from pg_constraint c " +
            "cross join lateral unnest(c.conkey) with ordinality as k(attnum, ord) " +
            "join pg_attribute a on a.attrelid = c.conrelid and a.attnum = k.attnum " +
            "join pg_class t on t.oid = c.conrelid join pg_namespace n on n.oid = t.relnamespace " +
            "where c.contype = 'p' and n.nspname = ? and t.relname = ?",
        SCHEMA, table,
    )
}
