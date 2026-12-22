package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.NullsSortOrder
import net.jasperfx.weasel.tables.SortOrder
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException

/**
 * Not a Weasel test class: the database half of this port. Every DDL shape the ported text tests assert is run
 * against PostgreSQL, so a statement that reads right but does not parse (Weasel's `WITH` after `WHERE`) cannot
 * pass. Schema `idx_ddl`.
 */
class IndexDdlExecutionTests {
    private val schema = "idx_ddl"

    @BeforeEach
    fun createSchema() = Db.connect().use { IndexDb.recreateSchema(it, schema) }

    @AfterEach
    fun dropSchema() { Db.exec("drop table if exists public.idx_sqli_marker; drop schema if exists idx_ddl cascade") }

    private fun people(preserveCase: Boolean = false): Table {
        val table = Table(DbObjectName(schema, "people"))
        table.preserveIdentifierCase = preserveCase
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("body", "text")
        table.addColumn("n", "integer")
        table.addColumn("time", "timestamptz")
        table.addColumn("data", "jsonb")
        if (preserveCase) table.addColumn("UserName", "text")
        return table
    }

    private fun create(table: Table, vararg indexes: IndexDefinition) {
        indexes.forEach { table.indexes.add(it) }
        IndexDb.runScript(table.toCreateSql())
        Db.connect().use { conn ->
            for (index in indexes) assertTrue(IndexDb.indexExists(conn, schema, table.identifier.name.value, index.name.value), index.name.value)
        }
    }

    @Test
    fun unique_and_nulls_not_distinct_run() {
        create(
            people(),
            IndexDefinition("idx_unique").againstColumns("body", "n").also { it.isUnique = true },
            IndexDefinition("idx_nnd").againstColumns("n").also { it.isUnique = true; it.nullsNotDistinct = true },
        )
    }

    @Test
    fun sort_orders_nulls_orders_and_a_collation_run() {
        create(
            people(),
            IndexDefinition("idx_desc").againstColumns("n").also { it.sortOrder = SortOrder.DESC },
            IndexDefinition("idx_desc_nl").againstColumns("n").also { it.sortOrder = SortOrder.DESC; it.nullsSortOrder = NullsSortOrder.LAST },
            IndexDefinition("idx_nf").againstColumns("n").also { it.nullsSortOrder = NullsSortOrder.FIRST },
            IndexDefinition("idx_collate").againstColumns("body").also { it.collation = "C" },
        )
    }

    /** The order PostgreSQL's grammar requires: INCLUDE, NULLS NOT DISTINCT, WITH, TABLESPACE, WHERE. */
    @Test
    fun storage_parameters_tablespace_and_predicate_in_postgresql_order() {
        val index = IndexDefinition("idx_everything").againstColumns("n").also {
            it.isUnique = true
            it.nullsNotDistinct = true
            it.includeColumns = listOf("body")
            it.fillFactor = 70
            it.tableSpace = "pg_default"
            it.predicate = "n > 1"
        }
        val table = people()
        assertEquals(
            "CREATE UNIQUE INDEX idx_everything ON idx_ddl.people USING btree (n) INCLUDE (body) NULLS NOT DISTINCT " +
                "WITH (fillfactor='70') TABLESPACE pg_default WHERE (n > 1);",
            index.toDDL(table),
        )
        create(table, index)

        // Weasel's order is a syntax error
        val weaselOrder = "CREATE INDEX idx_weasel_order ON idx_ddl.people USING btree (n) TABLESPACE pg_default WHERE (n > 1) WITH (fillfactor='70');"
        val e = assertThrows(SQLException::class.java) { Db.exec(weaselOrder) }
        assertEquals("42601", e.sqlState)
    }

    @Test
    fun gin_with_jsonb_path_ops_and_an_upper_case_storage_parameter_run() {
        val index = IndexDefinition("idx_gin").againstColumns("data").also {
            it.toGinWithJsonbPathOps()
            it.storageParameters["FASTUPDATE"] = "ON"
        }
        val table = people()
        assertEquals("CREATE INDEX idx_gin ON idx_ddl.people USING gin (data jsonb_path_ops) WITH (fastupdate='ON');", index.toDDL(table))
        create(table, index)
    }

    @Test
    fun expressions_keywords_and_mixed_case_columns_run() {
        val table = people()
        val expression = IndexDefinition("idx_lower").againstColumns("lower(body)")
        val jsonPath = IndexDefinition("idx_json").againstColumns("(data ->> 'Name')")
        val keyword = IndexDefinition("idx_time").againstColumns("time")
        // Declared lower-case (the table folds case): the index finds it whatever case it is given in
        val folded = IndexDefinition("idx_folded").againstColumns("Body")
        assertEquals("CREATE INDEX idx_time ON idx_ddl.people USING btree (\"time\");", keyword.toDDL(table))
        assertEquals("CREATE INDEX idx_folded ON idx_ddl.people USING btree (body);", folded.toDDL(table))
        assertEquals("CREATE INDEX idx_json ON idx_ddl.people USING btree ((data ->> 'Name'));", jsonPath.toDDL(table))
        create(table, expression, jsonPath, keyword, folded)
    }

    @Test
    fun a_case_preserving_table_quotes_its_columns() {
        val table = people(preserveCase = true)
        val index = IndexDefinition("idx_user_name").againstColumns("UserName")
        assertEquals("CREATE INDEX idx_user_name ON idx_ddl.people USING btree (\"UserName\");", index.toDDL(table))
        create(table, index)
    }

    @Test
    fun full_text_indexes_run() {
        val table = people()
        val parent = table.identifier
        create(
            table,
            FullTextIndexDefinition(parent, "(data ->> 'Name')", "french"),
            FullTextIndexDefinition.forTsVector(
                parent,
                "setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A') || " +
                    "setweight(to_tsvector('english', coalesce(data ->> 'Description', '')), 'C')",
                indexName = "people_weighted_fts",
            ),
        )
    }

    /** The regconfig is a literal: a hostile one is one bad configuration name, and runs nothing. */
    @Test
    fun a_hostile_reg_config_stays_a_literal() {
        val table = people()
        IndexDb.runScript(table.toCreateSql())
        val index = FullTextIndexDefinition(table.identifier, "body", "english');create table public.idx_sqli_marker(i int);--", indexName = "idx_hostile")

        val e = assertThrows(SQLException::class.java) { Db.exec(index.toDDL(table)) }
        // invalid_name: the whole literal was read as one (unparseable) configuration name
        assertEquals("42602", e.sqlState, e.message)
        assertEquals(0L, Db.scalarLong("select count(*) from pg_class where relname = ?", "idx_sqli_marker"))
    }

    /** Weasel's three steps (weasel#494): the parent ON ONLY, each partition's index concurrently, then attached. */
    @Test
    fun a_concurrent_index_on_a_partitioned_table_is_built_in_three_steps() {
        Db.exec(
            "create table idx_ddl.part_docs (id uuid not null, tenant_id varchar not null, body varchar, primary key (id, tenant_id)) partition by list (tenant_id);" +
                "create table idx_ddl.part_docs_one partition of idx_ddl.part_docs for values in ('one');" +
                "create table idx_ddl.part_docs_two partition of idx_ddl.part_docs for values in ('two');",
        )
        val table = Table(DbObjectName(schema, "part_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("body", "varchar")
        table.partitioning = StubPartitioning(listOf("tenant_id"), listOf("part_docs_one", "part_docs_two"))
        // Unique: the partition column is added, as PostgreSQL requires of a unique index on a partitioned table
        val index = IndexDefinition("idx_part_docs_body").againstColumns("body").also { it.isUnique = true; it.isConcurrent = true }

        val script = index.toCreateSql(table)
        assertEquals(
            "CREATE UNIQUE INDEX idx_part_docs_body ON ONLY idx_ddl.part_docs USING btree (body, tenant_id);\n" +
                "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "DROP INDEX CONCURRENTLY IF EXISTS idx_ddl.idx_part_docs_body_one;\n" +
                "--WEASEL_INDEX_CREATION_END\n" +
                "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE UNIQUE INDEX CONCURRENTLY idx_part_docs_body_one ON idx_ddl.part_docs_one USING btree (body, tenant_id);\n" +
                "--WEASEL_INDEX_CREATION_END\n" +
                "ALTER INDEX idx_ddl.idx_part_docs_body ATTACH PARTITION idx_ddl.idx_part_docs_body_one;\n" +
                "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "DROP INDEX CONCURRENTLY IF EXISTS idx_ddl.idx_part_docs_body_two;\n" +
                "--WEASEL_INDEX_CREATION_END\n" +
                "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE UNIQUE INDEX CONCURRENTLY idx_part_docs_body_two ON idx_ddl.part_docs_two USING btree (body, tenant_id);\n" +
                "--WEASEL_INDEX_CREATION_END\n" +
                "ALTER INDEX idx_ddl.idx_part_docs_body ATTACH PARTITION idx_ddl.idx_part_docs_body_two;\n",
            script,
        )

        IndexDb.runScript(script)

        assertEquals(1L, Db.scalarLong(
            "select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace " +
                "where n.nspname = ? and c.relname = ? and i.indisvalid",
            schema, "idx_part_docs_body",
        ))
        assertEquals(2L, Db.scalarLong(
            "select count(*) from pg_inherits h join pg_class p on p.oid = h.inhparent join pg_namespace n on n.oid = p.relnamespace " +
                "where n.nspname = ? and p.relname = ?",
            schema, "idx_part_docs_body",
        ))
    }
}
