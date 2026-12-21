package critterstack.weasel.tables.indexes

import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.IndexMethod
import critterstack.weasel.tables.NullsSortOrder
import critterstack.weasel.tables.SortOrder
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.indexes.canonicizeSql
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

/**
 * Weasel's Tables/IndexDefinitionTests.cs, every test: DDL generation (#5) and, from #6, parsing
 * (`IndexDefinition.parse`), canonicalisation (`canonicizeDdl`, `canonicizeCast`, `canonicizeSql`) and matching.
 * See docs/weasel/port-notes-indexes.md and port-notes-6-indexes-partitioning.md.
 */
class IndexDefinitionTests {
    private val theIndex = IndexDefinition("idx_1").againstColumns("column1")
    private val parent = Table("people")

    @ParameterizedTest
    @CsvSource("BTREE, true", "GIN, false", "BRIN, false", "GIST, false", "HASH, false")
    fun sort_order_only_applied_for_btree_index(method: IndexMethod, shouldUseSort: Boolean) {
        theIndex.method = method
        theIndex.sortOrder = SortOrder.DESC

        val ddl = theIndex.toDDL(parent)

        assertEquals(shouldUseSort, ddl.endsWith(" DESC);"), ddl)
    }

    @Test
    fun default_sort_order_is_asc() {
        assertEquals(SortOrder.ASC, theIndex.sortOrder)
    }

    @Test
    fun default_method_is_btree() {
        assertEquals(IndexMethod.BTREE, theIndex.method)
    }

    @Test
    fun is_not_unique_by_default() {
        assertFalse(theIndex.isUnique)
    }

    @Test
    fun is_not_concurrent_by_default() {
        assertFalse(theIndex.isConcurrent)
    }

    @Test
    fun write_basic_index() {
        assertEquals("CREATE INDEX idx_1 ON public.people USING btree (column1);", theIndex.toDDL(parent))
    }

    @Test
    fun write_unique_index() {
        theIndex.isUnique = true

        assertEquals("CREATE UNIQUE INDEX idx_1 ON public.people USING btree (column1);", theIndex.toDDL(parent))
    }

    @Test
    fun write_concurrent_index() {
        theIndex.isConcurrent = true

        assertEquals(
            "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE INDEX CONCURRENTLY idx_1 ON public.people USING btree (column1);\n" +
                "--WEASEL_INDEX_CREATION_END",
            theIndex.toDDL(parent),
        )
    }

    /** Weasel's `ToCreateSql(parent, concurrently: true)`, the caller deciding, is [IndexDefinition.buildCreateSql]. */
    @Test
    fun write_concurrent_index_when_the_caller_asks_for_it() {
        assertFalse(theIndex.isConcurrent)

        assertEquals(
            "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE INDEX CONCURRENTLY idx_1 ON public.people USING btree (column1);\n" +
                "--WEASEL_INDEX_CREATION_END",
            theIndex.buildCreateSql(parent, concurrently = true),
        )
    }

    @Test
    fun the_caller_can_also_ask_for_a_blocking_build_of_a_concurrent_index() {
        theIndex.isConcurrent = true

        assertEquals("CREATE INDEX idx_1 ON public.people USING btree (column1);", theIndex.buildCreateSql(parent, concurrently = false))
        // The TableIndex contract Table uses: false means build in place, whatever the index says
        assertEquals("CREATE INDEX idx_1 ON public.people USING btree (column1);", theIndex.toCreateSql(parent, false))
    }

    @Test
    fun write_unique_and_concurrent_index() {
        theIndex.isUnique = true
        theIndex.isConcurrent = true

        assertEquals(
            "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE UNIQUE INDEX CONCURRENTLY idx_1 ON public.people USING btree (column1);\n" +
                "--WEASEL_INDEX_CREATION_END",
            theIndex.toDDL(parent),
        )
    }

    /** Weasel writes `NULLS NOT DISTINCT ;` (a trailing space); this port does not. */
    @Test
    fun write_unique_and_concurrent_index_with_distinct_nulls() {
        theIndex.isUnique = true
        theIndex.nullsNotDistinct = true
        theIndex.isConcurrent = true

        assertEquals(
            "--WEASEL_INDEX_CREATION_BEGIN\n" +
                "CREATE UNIQUE INDEX CONCURRENTLY idx_1 ON public.people USING btree (column1) NULLS NOT DISTINCT;\n" +
                "--WEASEL_INDEX_CREATION_END",
            theIndex.toDDL(parent),
        )
    }

    @Test
    fun write_desc() {
        theIndex.sortOrder = SortOrder.DESC

        assertEquals("CREATE INDEX idx_1 ON public.people USING btree (column1 DESC);", theIndex.toDDL(parent))
    }

    @Test
    fun write_gin() {
        theIndex.method = IndexMethod.GIN

        assertEquals("CREATE INDEX idx_1 ON public.people USING gin (column1);", theIndex.toDDL(parent))
    }

    @Test
    fun write_with_namespace() {
        theIndex.tableSpace = "green"
        theIndex.method = IndexMethod.GIN

        assertEquals("CREATE INDEX idx_1 ON public.people USING gin (column1) TABLESPACE green;", theIndex.toDDL(parent))
    }

    @Test
    fun with_a_predicate() {
        theIndex.tableSpace = "green"
        theIndex.method = IndexMethod.GIN
        theIndex.predicate = "foo > 1"

        assertEquals("CREATE INDEX idx_1 ON public.people USING gin (column1) TABLESPACE green WHERE (foo > 1);", theIndex.toDDL(parent))
    }

    /**
     * Weasel writes `… TABLESPACE green WHERE (foo > 1) WITH (fillfactor='70');`, which PostgreSQL rejects: its grammar
     * puts `WITH` before `TABLESPACE` and `WHERE`. This port writes PostgreSQL's order (proven by
     * IndexDdlExecutionTests.storage_parameters_tablespace_and_predicate_in_postgresql_order).
     */
    @Test
    fun with_a_non_default_fill_factor() {
        theIndex.tableSpace = "green"
        theIndex.method = IndexMethod.GIN
        theIndex.predicate = "foo > 1"
        theIndex.fillFactor = 70

        assertEquals(
            "CREATE INDEX idx_1 ON public.people USING gin (column1) WITH (fillfactor='70') TABLESPACE green WHERE (foo > 1);",
            theIndex.toDDL(parent),
        )
    }

    @Test
    fun generate_ddl_for_descending_sort_order() {
        theIndex.sortOrder = SortOrder.DESC

        assertEquals("CREATE INDEX idx_1 ON public.people USING btree (column1 DESC);", theIndex.toDDL(parent))
    }

    private fun assertCanonicallyEqual(index1: IndexDefinition, index2: IndexDefinition, table: Table) =
        assertEquals(IndexDefinition.canonicizeDdl(index1, table), IndexDefinition.canonicizeDdl(index2, table))

    @Test
    fun ensure_asc_sort_order_nulls_default_is_handled_properly() {
        val table = Table("mt_doc_user")
        // NULLS LAST is explicitly added even though it is the default
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON mt_doc_user USING btree (column1 ASC NULLS LAST);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE

        assertFalse(index1.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertFalse(index1.toDDL(parent).contains("ASC NULLS LAST"))
        assertFalse(index2.toDDL(parent).contains("ASC NULLS LAST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_desc_sort_order_nulls_default_is_handled_properly() {
        val table = Table("mt_doc_user")
        // NULLS FIRST is explicitly added even though it is the default
        val index1 = IndexDefinition.parse(
            "CREATE INDEX idx_1 ON mt_doc_user USING btree (mt_immutable_timestamp(data ->> 'ArrivalDate'::text) DESC NULLS FIRST);")

        val index2 = IndexDefinition("idx_1").againstColumns("mt_immutable_timestamp(data ->> 'ArrivalDate'::text)")
        index2.method = IndexMethod.BTREE
        index2.sortOrder = SortOrder.DESC

        assertTrue(index1.toDDL(parent).contains("DESC"))
        assertTrue(index2.toDDL(parent).contains("DESC"))
        assertFalse(index1.toDDL(parent).contains("DESC NULLS FIRST"))
        assertFalse(index2.toDDL(parent).contains("DESC NULLS FIRST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_asc_sort_order_nulls_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON mt_doc_user USING btree (column1 ASC NULLS FIRST);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.FIRST

        assertFalse(index1.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertTrue(index1.toDDL(parent).contains("NULLS FIRST"))
        assertTrue(index2.toDDL(parent).contains("NULLS FIRST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_sort_order_nulls_first_without_asc_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON mt_doc_user USING btree (column1 NULLS FIRST);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.FIRST

        assertFalse(index1.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertTrue(index1.toDDL(parent).contains("NULLS FIRST"))
        assertTrue(index2.toDDL(parent).contains("NULLS FIRST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_sort_order_nulls_last_without_asc_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON mt_doc_user USING btree (column1 NULLS LAST);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.LAST

        assertFalse(index1.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertFalse(index1.toDDL(parent).contains("ASC NULLS LAST"))
        assertFalse(index2.toDDL(parent).contains("ASC NULLS LAST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_desc_sort_order_nulls_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON mt_doc_user USING btree (column1 DESC NULLS LAST);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.sortOrder = SortOrder.DESC
        index2.nullsSortOrder = NullsSortOrder.LAST

        assertTrue(index1.toDDL(parent).contains("DESC NULLS LAST"))
        assertTrue(index2.toDDL(parent).contains("DESC NULLS LAST"))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_collation_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING btree (column1 COLLATE \"de_DE\");")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.collation = "de_DE"

        assertTrue(index1.toDDL(parent).contains("COLLATE \"de_DE\""))
        assertTrue(index2.toDDL(parent).contains("COLLATE \"de_DE\""))
        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun nulls_not_distinct_should_generate_correct_index() {
        val index = IndexDefinition("index").againstColumns("column1", "column2")
        index.isUnique = true
        index.nullsNotDistinct = true

        assertEquals(
            "CREATE UNIQUE INDEX index ON public.\"table\" USING btree (column1, column2) NULLS NOT DISTINCT;",
            index.toDDL(Table("table")),
        )
    }

    @Test
    fun Bug191_write_index_with_prediction_and_include_columns_is_ordered_properly() {
        val index = IndexDefinition("idx_1").againstColumns("column1")
        index.predicate = "column2 IS NOT NULL"
        index.includeColumns = listOf("column3", "column4")

        assertEquals(
            "CREATE INDEX idx_1 ON public.\"table\" USING btree (column1) INCLUDE (column3, column4) WHERE (column2 IS NOT NULL);",
            index.toDDL(Table("table")),
        )
    }

    // ------------------------------------------------------------------ issue #6: parsing, canonicalisation, matching

    @ParameterizedTest
    @MethodSource("indexes")
    fun IndexParsing(expected: IndexDefinition) {
        val table = Table("people")
        val ddl = expected.toDDL(table)

        val actual = IndexDefinition.parse(ddl)

        expected.assertMatches(actual, table)
    }

    @Test
    fun Can_roundtrip_from_instance_to_ddl_and_back() {
        // (data->'RoleIds' jsonb_path_ops)
        val expected = IndexDefinition("idx_1").againstColumns("data->'RoleIds'")
        expected.toGinWithJsonbPathOps()

        val table = Table("test")
        val ddl = expected.toDDL(table)
        val parsed = IndexDefinition.parse(ddl)

        expected.assertMatches(parsed, table)

        assertEquals(expected.columns.single(), parsed.columns.single())
        assertEquals(expected.mask, parsed.mask)
    }

    @ParameterizedTest
    @CsvSource(
        "column1 <> column2, column1 != column2",
        "column1 != column2, column1 <> column2",
        "column1 <> column2, column1 <> column2",
        "column1 != column2, column1 != column2",
    )
    fun canonicalize_not_equals(actual: String, expected: String) {
        assertEquals(expected.canonicizeSql(), actual.canonicizeSql())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "column1|column1",
            "column1::uuid|CAST(column1 as uuid)",
            "CAST(data ->> 'SomeGuid' as uuid)|CAST(data ->> 'SomeGuid' as uuid)",
            "((data ->> 'SomeGuid'))::uuid|CAST(data ->> 'SomeGuid' as uuid)",
            "((data  ->> 'SomeGuid'))::uuid|CAST(data ->> 'SomeGuid' as uuid)",
            "(data  ->> 'SomeGuid')::uuid|CAST(data ->> 'SomeGuid' as uuid)",
        ],
    )
    fun canonicize_cast(actual: String, expected: String) {
        assertEquals(expected, IndexDefinition.canonicizeCast(actual))
    }

    @Test
    fun Bug30() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin ((data->'RoleIds') jsonb_path_ops)")
        val index2 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin ((data -> 'RoleIds') jsonb_path_ops)")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun test_multicolumn_index_with_fulltextsearch_vs_raw_sql() {
        val table = Table("mt_doc_mydata")
        val rawSql = "CREATE INDEX mt_doc_mydata_idx_fulltext_search ON public.mt_doc_mydata USING gin (tenant_id, type, is_active_and_not_archived, to_tsvector('english'::regconfig, (data ->> 'SearchableValue'::text)));"
        val index2 = IndexDefinition.parse(rawSql)

        assertEquals(IndexDefinition.canonicizeDdl(rawSql, "public"), IndexDefinition.canonicizeDdl(index2, table))
    }

    @Test
    fun test_multicolumn_index_with_fulltextsearch_vs_parsed_sql() {
        val table = Table("mt_doc_mydata")
        val index1 = IndexDefinition("mt_doc_mydata_idx_fulltext_search")
        index1.columns = listOf("tenant_id", "type", "is_active_and_not_archived", "to_tsvector('english', (data ->> 'SearchableValue'::text))")
        index1.method = IndexMethod.GIN
        val index2 = IndexDefinition.parse(
            "CREATE INDEX mt_doc_mydata_idx_fulltext_search ON public.mt_doc_mydata USING gin (tenant_id, type, is_active_and_not_archived, to_tsvector('english'::regconfig, (data ->> 'SearchableValue'::text)));")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_proper_delta_check_for_full_text_index_definition_between_db_and_instance() {
        val table = Table("mt_doc_user")
        // As the catalog renders it: ::regconfig, its own brackets and spacing
        val index1 = IndexDefinition.parse("CREATE INDEX mt_doc_user_idx_fts ON fulltext.mt_doc_user USING gin (to_tsvector('english'::regconfig, data))")
        // As the model writes it: no cast, more brackets and spaces
        val index2 = IndexDefinition.parse("CREATE INDEX mt_doc_user_idx_fts ON fulltext.mt_doc_user USING gin (( to_tsvector('english', data) ))")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_proper_delta_check_for_full_text_index_definition_with_multiple_columns_between_db_and_instance() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse(
            "CREATE INDEX mt_doc_user_idx_fts ON full_text_index.mt_doc_user USING gin (to_tsvector('english'::regconfig, (((data ->> 'FirstName'::text) || ' '::text) || (data ->> 'LastName'::text))))")
        val index2 = IndexDefinition.parse(
            "CREATE INDEX mt_doc_user_idx_fts ON full_text_index.mt_doc_user USING gin (to_tsvector('english',((data ->> 'FirstName') || ' ' || (data ->> 'LastName'))))")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun Bug36_custom_storage_parameters_and_custom_method() {
        val table = Table("mt_doc_user")
        val ddl = "CREATE INDEX idx_1 ON public.mt_doc_user USING pgroonga ((data->'RoleIds') pgroonga_text_full_text_search_ops_v2) WITH (normalizers='NormalizerNFKC100(\"unify_kana\", true)', tokenizer='MeCab', test = 1)"
        val index = IndexDefinition.parse(ddl)
        val expectedCanonicalizedDdl = IndexDefinition.canonicizeDdl(index, table)

        assertEquals(IndexMethod.CUSTOM, index.method)
        assertEquals("pgroonga", index.customMethod)
        assertEquals(3, index.storageParameters.size)
        assertEquals("NormalizerNFKC100(\"unify_kana\", true)", index.storageParameters["normalizers"])

        assertEquals(expectedCanonicalizedDdl, IndexDefinition.canonicizeDdl(index, table))
    }

    @Test
    fun ensure_include_columns_are_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin ((data->'RoleIds') jsonb_path_ops INCLUDE (column2))")

        val index2 = IndexDefinition("idx_1")
        index2.columns = listOf("data->'RoleIds'")
        index2.toGinWithJsonbPathOps()
        index2.includeColumns = listOf("column2")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_tablespace_is_handled_properly() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin ((data->'RoleIds') jsonb_path_ops) TABLESPACE pg_default;")

        val index2 = IndexDefinition("idx_1").againstColumns("data->'RoleIds'")
        index2.toGinWithJsonbPathOps()
        index2.tableSpace = "pg_default"

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun gin_index_with_fastupdate_on() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin (column1) WITH (fastupdate=on);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.GIN
        index2.storageParameters["FASTUPDATE"] = "ON"

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_handling_of_index_def_without_using_clause() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user (column1);")

        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun ensure_handling_of_index_def_with_column_name_using_pg_keyword() {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user using btree (\"time\" desc);")

        val index2 = IndexDefinition("idx_1").againstColumns("time")
        index2.method = IndexMethod.BTREE
        index2.sortOrder = SortOrder.DESC

        assertCanonicallyEqual(index1, index2, table)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "((  data->'RoleIds') jsonb_path_ops)|((data->'RoleIds') jsonb_path_ops)",
            "((data->'RoleIds'  ) jsonb_path_ops)|((data->'RoleIds') jsonb_path_ops)",
            "( (  data->'RoleIds'  ) jsonb_path_ops  )|((data->'RoleIds') jsonb_path_ops)",
        ],
    )
    fun ensure_proper_delta_check_for_parentheses_with_spaces(exprParenthesesWithSpaces: String, exprParenthesesWithoutSpaces: String) {
        val table = Table("mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin $exprParenthesesWithSpaces") // sql-gate: parsed, never executed: the C# test's own fixed inputs
        val index2 = IndexDefinition.parse("CREATE INDEX idx_1 ON public.mt_doc_user USING gin $exprParenthesesWithoutSpaces") // sql-gate: parsed, never executed: the C# test's own fixed inputs

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun should_be_able_to_parse_index_with_nulls_not_distinct() {
        var index = IndexDefinition.parse("CREATE UNIQUE INDEX index ON public.\"table\" USING btree (column1, column2) NULLS NOT DISTINCT;")
        assertTrue(index.isUnique)
        assertTrue(index.nullsNotDistinct)

        index = IndexDefinition.parse("CREATE UNIQUE INDEX index ON public.table USING btree (column1, column2) NULLS DISTINCT;")
        assertTrue(index.isUnique)
        assertFalse(index.nullsNotDistinct)
    }

    @Test
    fun Marten_bug_3068() {
        val table = Table("app.mt_doc_user")
        val index1 = IndexDefinition.parse("CREATE INDEX mt_doc_user_idx_fts ON app.mt_doc_user USING gin (app.mt_grams_vector(data ->> 'FirstName'))")
        val index2 = IndexDefinition.parse("CREATE INDEX mt_doc_user_idx_fts ON app.mt_doc_user USING gin (mt_grams_vector(data ->> 'FirstName'))")

        assertCanonicallyEqual(index1, index2, table)
    }

    @Test
    fun parse_index_with_column_type_character_varying_and_canonicize_as_varchar() {
        val table = Table("mt_doc_abccorp_wallets_sunshine_payments")
        val index1 = IndexDefinition.parse(
            "create index bwsp_idx_tomainaccountid on mt_doc_abccorp_wallets_sunshine_payments using btree (cast(data->>'tomainaccountid' as character varying))")

        assertTrue(IndexDefinition.canonicizeDdl(index1, table).contains("varchar"))
    }

    @Test
    fun Bug191_should_be_able_to_parse_index_with_prediction_and_include_columns() {
        val index = IndexDefinition.parse(
            "CREATE INDEX idx_1 ON public.\"table\" USING btree (column1) INCLUDE (column3, column4) WHERE (column2 IS NOT NULL);")

        assertEquals(listOf("column1"), index.columns)
        assertEquals(listOf("column3", "column4"), index.includeColumns)
        assertEquals("(column2 IS NOT NULL)", index.predicate)
    }

    @Test
    fun parse_an_index_on_only_a_partitioned_table_whose_name_contains_using() {
        // weasel#869: pg_get_indexdef prints ON ONLY for an index on a partitioned table
        val index = IndexDefinition.parse(
            "CREATE UNIQUE INDEX pk_mt_events_stream_and_version ON ONLY using_explicit_code.mt_events USING btree (stream_id, version, is_archived)")

        assertEquals("pk_mt_events_stream_and_version", index.name.value)
        assertTrue(index.isUnique)
        assertEquals(IndexMethod.BTREE, index.method)
        assertEquals(listOf("stream_id", "version", "is_archived"), index.columns)
    }

    @Test
    fun parse_an_index_on_only_a_partitioned_table() {
        val index = IndexDefinition.parse("CREATE INDEX idx_1 ON ONLY public.mt_events USING gin (data)")

        assertEquals(IndexMethod.GIN, index.method)
        assertEquals(listOf("data"), index.columns)
    }

    @Test
    fun parse_an_index_with_no_using_clause_on_a_table_whose_name_contains_using() {
        val index = IndexDefinition.parse("CREATE INDEX idx_1 ON public.using_things (column1)")

        assertEquals(IndexMethod.BTREE, index.method)
        assertEquals(listOf("column1"), index.columns)
    }

    // ------------------------------------------------------------------ added: quoting the port relies on

    /** A quoted mixed-case or spaced name stays one token and is unquoted on the way in (Weasel split it on the space). */
    @Test
    fun a_quoted_name_with_a_space_parses_as_one_column() {
        val table = Table("docs").also { it.addColumn("Order Date", "date") }
        val index = IndexDefinition.parse("CREATE INDEX \"Idx Mixed\" ON public.docs USING btree (\"Order Date\")")

        assertEquals("Idx Mixed", index.name.value)
        assertEquals(listOf("Order Date"), index.columns)
        val expected = IndexDefinition("Idx Mixed").againstColumns("Order Date")
        assertTrue(expected.matches(index, table))
    }

    /** weasel#503: an index the database marked invalid never matches, even when its definition does. */
    @Test
    fun an_invalid_index_does_not_match() {
        val table = Table("people")
        val actual = IndexDefinition.parse(theIndex.toDDL(table))
        assertTrue(theIndex.matches(actual, table))

        actual.isValidInDatabase = false
        assertFalse(theIndex.matches(actual, table))
    }

    @Test
    fun a_drop_is_concurrent_only_for_a_concurrent_index_and_runs_as_its_own_command() {
        val table = Table("people")
        assertEquals("drop index if exists public.idx_1;\n", critterstack.weasel.SqlText().also { theIndex.writeDropStatement(table, it) }.toString())

        theIndex.isConcurrent = true
        assertEquals(
            "--WEASEL_INDEX_CREATION_BEGIN\ndrop index concurrently if exists public.idx_1;\n--WEASEL_INDEX_CREATION_END\n",
            critterstack.weasel.SqlText().also { theIndex.writeDropStatement(table, it) }.toString(),
        )
    }

    companion object {
        @JvmStatic
        fun indexes(): Stream<Arguments> = Stream.of(
            Arguments.of(IndexDefinition("idx_1").againstColumns("name")),
            Arguments.of(IndexDefinition("idx_1").againstColumns("name", "age")),
            Arguments.of(IndexDefinition("idx_1").also { it.isUnique = true }.againstColumns("name", "age")),
            Arguments.of(IndexDefinition("idx_1").also { it.isUnique = true; it.nullsNotDistinct = true }.againstColumns("name", "age")),
            Arguments.of(IndexDefinition("idx_1").also { it.sortOrder = SortOrder.DESC }.againstColumns("name")),
        )
    }
}
