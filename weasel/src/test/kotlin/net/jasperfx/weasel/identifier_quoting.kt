package net.jasperfx.weasel

import net.jasperfx.weasel.schema.SchemaUtils
import net.jasperfx.weasel.tables.ForeignKey
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Port of Weasel.Postgresql.Tests `identifier_quoting` (weasel#447). The port quotes like PostgreSQL's `quote_ident`
 * ([Identifier]); where Weasel's expectation differs, the test says so.
 */
class identifier_quoting {
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "orders|orders",
            "_internal|_internal",
            "MiXeD|\"MiXeD\"",
            "select|\"select\"",
            "order-date|\"order-date\"",
            "unit price|\"unit price\"",
            "2ndplace|\"2ndplace\"",
            "pk_dbo.__migrationhistory|\"pk_dbo.__migrationhistory\"",
        ],
    )
    fun quotes_for_shape_as_well_as_for_case_and_keywords(name: String, expected: String) {
        assertEquals(expected, Identifier.of(name).sql)
    }

    @Test
    fun an_embedded_double_quote_is_doubled_rather_than_closing_the_quoting() {
        val quoted = Identifier.of("we\"ird").sql
        assertEquals("\"we\"\"ird\"", quoted)
        assertEquals("we\"ird", SchemaUtils.unquote(quoted))
    }

    @Test
    fun a_name_carrying_ddl_stays_inside_its_delimiters() {
        val injection = "ix\" ON t(id); DROP TABLE victim; --"
        val quoted = Identifier.of(injection).sql
        assertEquals("\"ix\"\" ON t(id); DROP TABLE victim; --\"", quoted)
        assertEquals(injection, SchemaUtils.unquote(quoted))
    }

    /**
     * Weasel has a function usage: a type/function-name keyword (`left`) bare as a function name, a column-name
     * keyword (`between`) bare elsewhere. `quote_ident` has no usage and quotes both, everywhere: a quoted lower-case
     * keyword names the same object, so the DDL means the same.
     */
    @Test
    fun the_usage_distinction_still_decides_the_keyword_categories() {
        assertEquals("\"left\"", Identifier.of("left").sql)
        assertEquals("\"between\"", Identifier.of("between").sql)
    }

    /**
     * Weasel passes a name the caller already delimited through unchanged. `quote_ident` quotes it again, so the port
     * instead strips the delimiters where a name enters the model (table, column, key and constraint names) and quotes
     * the bare name once on the way out.
     */
    @Test
    fun a_name_the_caller_already_quoted_is_left_alone() {
        assertEquals("\"\"\"orders\"\"\"", Identifier.of("\"orders\"").sql)
        assertEquals("orders", Identifier.of(SchemaUtils.unquote("\"orders\"")).sql)
        assertEquals("\"we\"\"ird\"", Identifier.of(SchemaUtils.unquote("\"we\"\"ird\"")).sql)
    }

    /** The index half (`new IndexDefinition("\"ix normalized\"")`) is the index port's. */
    @Test
    fun names_the_caller_quoted_are_normalized_on_the_way_into_the_model() {
        val table = Table("quoting.normalized")
        table.addColumn("\"id\"", "int").asPrimaryKey()
        table.primaryKeyName = "\"pk normalized\""

        assertEquals("id", table.columns[0].name)
        assertEquals("pk normalized", table.primaryKeyName)
        assertEquals("fk normalized", ForeignKey("\"fk normalized\"").name.value)
        assertTrue(table.toBasicCreateTableSql().contains("CONSTRAINT \"pk normalized\" PRIMARY KEY (id)"))
    }
}
