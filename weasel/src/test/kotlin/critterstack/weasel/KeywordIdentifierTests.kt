package critterstack.weasel

import critterstack.weasel.functions.Function
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Port of Weasel.Postgresql.Tests `KeywordIdentifierTests`: tables, sequences and functions. The expected names are
 * `quote_ident`'s, written out. Two differ from Weasel's: `between` (a column-name keyword) Weasel leaves bare
 * outside a function name, and `authorization` (a type/function-name keyword) Weasel leaves bare in a function name;
 * `quote_ident` quotes both, which names the same object. Views, indexes and partitions are other ports'.
 */
class KeywordIdentifierTests {
    @Test
    fun function_time_identifier_is_quoted() {
        val function = Function(DbObjectName("time", "time"), "select 1;")
        assertEquals("\"time\".\"time\"", function.identifier.sql)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|\"order\".\"order\"",
            "between|\"between\".\"between\"",
            "authorization|\"authorization\".\"authorization\"",
            "MyTable|\"MyTable\".\"MyTable\"",
        ],
    )
    fun table_ddl_quotes_keyword_schema_and_name(keyword: String, expected: String) {
        val table = Table(DbObjectName(keyword, keyword))
        table.addColumn("id", "integer")
        assertEquals(expected + " (", table.toBasicCreateTableSql().lines().first().removePrefix("CREATE TABLE IF NOT EXISTS "))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|\"order\".\"order\"",
            "between|\"between\".\"between\"",
            "authorization|\"authorization\".\"authorization\"",
            "MyTable|\"MyTable\".\"MyTable\"",
        ],
    )
    fun sequence_ddl_quotes_keyword_schema_and_name(keyword: String, expected: String) {
        val sequence = Sequence(DbObjectName(keyword, keyword))
        assertEquals(expected + ";", sequence.toCreateSql().lines().first().removePrefix("CREATE SEQUENCE "))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|\"order\".\"order\"",
            "between|\"between\".\"between\"",
            "authorization|\"authorization\".\"authorization\"",
            "MyTable|\"MyTable\".\"MyTable\"",
        ],
    )
    fun function_identifier_quotes_keyword_schema_and_name(keyword: String, expected: String) {
        val function = Function(DbObjectName(keyword, keyword), "select 1;")
        assertEquals(expected, function.identifier.sql)
    }

    /** Weasel builds the rebuild's temp table name with `PostgresqlObjectName.From`; here it is a [DbObjectName]. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = ["order|\"order\".order_temp", "between|\"between\".between_temp"])
    fun partition_rebuild_temp_table_uses_correct_quoting(keyword: String, expected: String) {
        assertEquals(expected, DbObjectName(keyword, keyword + "_temp").sql)
    }
}
