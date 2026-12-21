package critterstack.weasel.tables

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Locale

/** Port of Weasel.Postgresql.Tests `Tables/TableColumnTests`. */
class TableColumnTests {
    @Test
    fun set_as_null() {
        val states = Table("states")
        states.addColumn("col1", "varchar").allowNulls()
        assertTrue(states.columns.single().allowNulls)
    }

    @Test
    fun set_not_null() {
        val states = Table("states")
        states.addColumn("col1", "varchar").notNull()
        assertFalse(states.columns.single().allowNulls)
    }

    @Test
    fun allow_null_then_not_null() {
        val states = Table("states")
        states.addColumn("col1", "varchar").allowNulls().notNull()
        assertFalse(states.columns.single().allowNulls)
    }

    @Test
    fun not_null_then_allow_null() {
        val states = Table("states")
        states.addColumn("col1", "varchar").notNull().allowNulls()
        assertTrue(states.columns.single().allowNulls)
    }

    @Test
    fun determine_the_directive_with_basic_options() {
        val states = Table("states")
        val expression = states.addColumn("col1", "varchar")
        val column = states.columns.single()

        assertEquals("NULL", column.declaration())
        expression.allowNulls()
        assertEquals("NULL", column.declaration())
        expression.notNull()
        assertEquals("NOT NULL", column.declaration())
    }

    @Test
    fun automatically_allow_nulls_false_if_primary_key() {
        val states = Table("states")
        states.addColumn("col1", "varchar").asPrimaryKey()
        val column = states.columns.single()

        assertFalse(column.allowNulls)

        // ignored for a key column
        column.allowNulls = true
        assertEquals("NOT NULL", column.declaration())
    }

    @ParameterizedTest
    @MethodSource("tableColumnsCanAdd")
    fun can_add(column: TableColumn, canAdd: Boolean) {
        assertEquals(canAdd, column.canAdd())
    }

    @Test
    fun add_column_sql() {
        val table = Table("people")
        val column = table.addColumn("name1", "varchar").notNull().column
        assertEquals("alter table public.people add column name1 varchar NOT NULL;", column.addColumnSql(table))
    }

    /** Weasel maps NetTopologySuite's `Geometry` to `geometry`; here the type is named. */
    @Test
    fun add_column_sql_geometry() {
        val table = Table("map")
        val column = table.addColumn("geom", "geometry").notNull().column
        assertEquals("alter table public.map add column geom geometry NOT NULL;", column.addColumnSql(table))
    }

    @ParameterizedTest
    @ValueSource(strings = ["offset", "limit", "select", "user", "order", "all"])
    fun to_function_update_should_quote_reserved_keywords(keyword: String) {
        val column = TableColumn(keyword, "varchar")
        assertEquals("\"$keyword\" = p_$keyword", column.toFunctionUpdate())
    }

    @Test
    fun column_name_normalization_is_culture_invariant() {
        // In a Turkish locale "I".lowercase() with the default locale gives a dotless 'ı'
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val column = TableColumn("INFORMATION_SCHEMA", "VARCHAR")
            assertEquals("information_schema", column.name)
            assertEquals("varchar", column.type)
        } finally {
            Locale.setDefault(original)
        }
    }

    // -- beyond Weasel's class

    @Test
    fun a_delimited_name_is_unquoted_and_its_case_kept_only_when_asked() {
        assertEquals("order date", TableColumn("\"Order Date\"", "date").name)
        assertEquals("Order Date", TableColumn("\"Order Date\"", "date", preserveCase = true).name)
        assertEquals("\"Order Date\"", TableColumn("\"Order Date\"", "date", preserveCase = true).quotedName)
    }

    @Test
    fun raw_type_drops_every_size() {
        assertEquals("varchar", TableColumn("a", "varchar(200)").rawType())
        assertEquals("timestamp with time zone", TableColumn("a", "timestamp(3) with time zone").rawType())
    }

    @Test
    fun full_declaration_order() {
        val table = Table("t")
        val column = table.addColumn("total", "numeric").notNull().defaultValue(0).column
        column.columnChecks.add(object : ColumnCheck() {
            override fun declaration() = "CHECK (total >= 0)"
        }.also { it.name = "ck total" })

        assertEquals("NOT NULL DEFAULT 0 CONSTRAINT \"ck total\" CHECK (total >= 0)", column.declaration())

        val generated = table.addColumn("doubled", "numeric").generatedAs("total * 2").column
        assertEquals("NULL GENERATED ALWAYS AS (total * 2) STORED", generated.declaration())

        val identity = TableColumn("seq", "bigint").also { it.isAutoNumber = true; it.allowNulls = false }
        assertEquals("NOT NULL GENERATED BY DEFAULT AS IDENTITY", identity.declaration())
    }

    @Test
    fun function_arguments_are_weasels() {
        assertEquals("p_name text", TableColumn("name", "varchar(100)").toFunctionArgumentDeclaration())
        assertEquals("p_name nvarchar", TableColumn("name", "nvarchar(100)").toFunctionArgumentDeclaration())
        assertEquals("p_count integer", TableColumn("count", "integer").toFunctionArgumentDeclaration())
        // Weasel wrote p_Order Date bare; the port quotes it
        assertEquals("\"p_Order Date\" date", TableColumn("Order Date", "date", true).toFunctionArgumentDeclaration())
    }

    @Test
    fun drop_and_alter_column_sql() {
        val table = Table("people")
        val column = table.addColumn("Order", "varchar(20)").column
        assertEquals("alter table public.people drop column \"order\";", column.dropColumnSql(table))
        assertEquals("alter table public.people alter column \"order\" type varchar(20);", column.alterColumnTypeSql(table, column))
    }

    companion object {
        @JvmStatic
        fun tableColumnsCanAdd(): List<Arguments> {
            val table = Table("people")
            return listOf(
                Arguments.of(table.addColumn("name1", "varchar").column, true),
                Arguments.of(table.addColumn("name2", "varchar").allowNulls().column, true),
                Arguments.of(table.addColumn("name3", "varchar").notNull().column, false),
                Arguments.of(table.addColumn("name4", "varchar").defaultValueByString("foo").column, true),
                Arguments.of(table.addColumn("name5", "varchar").notNull().defaultValueByString("foo").column, true),
            )
        }
    }
}
