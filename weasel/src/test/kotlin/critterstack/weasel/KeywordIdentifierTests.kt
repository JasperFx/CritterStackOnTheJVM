package critterstack.weasel

import critterstack.weasel.functions.Function
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.partitioning.ListPartition
import critterstack.weasel.tables.partitioning.RangePartition
import critterstack.weasel.tables.partitioning.writeDefaultPartition
import critterstack.weasel.views.View
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Port of Weasel.Postgresql.Tests `KeywordIdentifierTests`: tables, sequences and functions. The expected names are
 * `quote_ident`'s, written out. Two differ from Weasel's: `between` (a column-name keyword) Weasel leaves bare
 * outside a function name, and `authorization` (a type/function-name keyword) Weasel leaves bare in a function name;
 * `quote_ident` quotes both, which names the same object. The view, index and partition rows came with #6.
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

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|DROP VIEW IF EXISTS \"order\".\"order\";|CREATE VIEW \"order\".\"order\" AS SELECT 1 AS id;",
            "between|DROP VIEW IF EXISTS \"between\".\"between\";|CREATE VIEW \"between\".\"between\" AS SELECT 1 AS id;",
            "authorization|DROP VIEW IF EXISTS \"authorization\".\"authorization\";|CREATE VIEW \"authorization\".\"authorization\" AS SELECT 1 AS id;",
            "MyTable|DROP VIEW IF EXISTS \"MyTable\".\"MyTable\";|CREATE VIEW \"MyTable\".\"MyTable\" AS SELECT 1 AS id;",
        ],
    )
    fun view_ddl_quotes_keyword_schema_and_name(keyword: String, expectedDrop: String, expectedCreate: String) {
        val ddl = View(DbObjectName(keyword, keyword), "SELECT 1 AS id").toBasicCreateViewSql()
        assertTrue(ddl.contains(expectedDrop), ddl)
        assertTrue(ddl.contains(expectedCreate), ddl)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|CREATE INDEX \"order\" ON \"order\".\"order\"",
            "between|CREATE INDEX \"between\" ON \"between\".\"between\"",
            "authorization|CREATE INDEX \"authorization\" ON \"authorization\".\"authorization\"",
            "MyTable|CREATE INDEX \"MyTable\" ON \"MyTable\".\"MyTable\"",
        ],
    )
    fun index_ddl_quotes_keyword_schema_and_name(keyword: String, expected: String) {
        val table = Table(DbObjectName(keyword, keyword))
        table.addColumn("id", "integer")
        val index = IndexDefinition(keyword)
        index.columns = listOf("id")
        val ddl = index.toDDL(table)
        assertTrue(ddl.contains(expected), ddl)
    }

    /** Matched ignoring case, since Weasel writes this one `create table if not exists … partition of`. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|create table if not exists \"order\".order_one partition of \"order\".\"order\"",
            "between|create table if not exists \"between\".between_one partition of \"between\".\"between\"",
            "authorization|create table if not exists \"authorization\".authorization_one partition of \"authorization\".\"authorization\"",
        ],
    )
    fun hash_partition_ddl_quotes_keyword_table_names(keyword: String, expected: String) {
        val table = Table(DbObjectName(keyword, keyword))
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("role", "varchar").partitionByHash("one", "two")
        val sql = table.toCreateSql()
        assertTrue(sql.contains(expected, ignoreCase = true), sql)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|CREATE TABLE IF NOT EXISTS \"order\".order_a partition of \"order\".\"order\"",
            "between|CREATE TABLE IF NOT EXISTS \"between\".between_a partition of \"between\".\"between\"",
        ],
    )
    fun list_partition_ddl_quotes_keyword_table_names(keyword: String, expected: String) {
        val table = Table(DbObjectName(keyword, keyword))
        table.addColumn("id", "integer").asPrimaryKey()
        table.partitionByList("id").addPartition(ListPartition("a", "val1"))
        val sql = table.toCreateSql()
        assertTrue(sql.contains(expected, ignoreCase = true), sql)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|CREATE TABLE IF NOT EXISTS \"order\".order_a PARTITION OF \"order\".\"order\"",
            "between|CREATE TABLE IF NOT EXISTS \"between\".between_a PARTITION OF \"between\".\"between\"",
        ],
    )
    fun range_partition_ddl_quotes_keyword_table_names(keyword: String, expected: String) {
        val table = Table(DbObjectName(keyword, keyword))
        table.addColumn("id", "integer").asPrimaryKey()
        table.partitionByRange("id").addRange(RangePartition("a", 1, 100))
        val sql = table.toCreateSql()
        assertTrue(sql.contains(expected), sql)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "order|CREATE TABLE IF NOT EXISTS \"order\".order_default PARTITION OF \"order\".\"order\" DEFAULT;",
            "between|CREATE TABLE IF NOT EXISTS \"between\".between_default PARTITION OF \"between\".\"between\" DEFAULT;",
        ],
    )
    fun default_partition_ddl_quotes_keyword_table_names(keyword: String, expected: String) {
        val writer = SqlText()
        writeDefaultPartition(writer, DbObjectName(keyword, keyword))
        assertEquals(expected + "\n", writer.toString())
    }
}
