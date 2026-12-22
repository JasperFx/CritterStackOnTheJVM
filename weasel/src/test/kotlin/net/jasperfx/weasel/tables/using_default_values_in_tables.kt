package net.jasperfx.weasel.tables

import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Tables/using_default_values_in_tables`, in the schema `tbl_defaults`. */
class using_default_values_in_tables {
    companion object {
        const val SCHEMA = "tbl_defaults"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun states(configure: Table.() -> Unit): Table = Table("$SCHEMA.states").apply {
        addColumn("id", "integer").asPrimaryKey().serial()
        addColumn("name", "varchar").notNull()
        configure()
    }

    private fun insertTexas() = Db.exec("insert into tbl_defaults.states (name) values (?)", "Texas")

    private fun first(column: String): String? = when (column) {
        "abbr" -> TestSchemas.scalarText("select abbr from tbl_defaults.states limit 1")
        else -> TestSchemas.scalarText("select number::text from tbl_defaults.states limit 1")
    }

    @Test
    fun default_string_value() {
        TestSchemas.create(states { addColumn("abbr", "varchar").notNull().defaultValueByString("XX") })
        insertTexas()
        assertEquals("XX", first("abbr"))
    }

    @Test
    fun default_int_value() {
        TestSchemas.create(states { addColumn("number", "integer").notNull().defaultValue(5) })
        insertTexas()
        assertEquals("5", first("number"))
    }

    @Test
    fun default_long_value() {
        TestSchemas.create(states { addColumn("number", "bigint").notNull().defaultValue(5L) })
        insertTexas()
        assertEquals("5", first("number"))
    }

    @Test
    fun default_double_value() {
        TestSchemas.create(states { addColumn("number", "double precision").notNull().defaultValue(5.5) })
        insertTexas()
        assertEquals("5.5", first("number"))
    }

    @Test
    fun default_sequence_value() {
        val sequence = Sequence("$SCHEMA.seq1")
        TestSchemas.create(sequence)

        TestSchemas.create(states { addColumn("number", "integer").notNull().defaultValueFromSequence(sequence) })
        insertTexas()
        assertEquals("1", first("number"))
    }

    /**
     * Not in Weasel's class: Weasel spliced the string between quotes by hand (the Marten CVE class, issue #1). The
     * hostile default stays a value.
     */
    @Test
    fun a_hostile_string_default_stays_a_value() {
        val hostile = "x'); drop table tbl_defaults.states; --\\"
        TestSchemas.create(states { addColumn("abbr", "varchar").notNull().defaultValueByString(hostile) })
        insertTexas()
        assertEquals(hostile, first("abbr"))
    }
}
