package critterstack.weasel.tables.indexes

import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.IndexMethod
import critterstack.weasel.tables.NullsSortOrder
import critterstack.weasel.tables.SortOrder
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Weasel's Tables/IndexDefinitionTests.cs: the DDL-generation tests. Parsing (`IndexDefinition.Parse`),
 * canonicalisation (`CanonicizeDdl`, `CanonicizeCast`, `CanonicizeSql`) and matching are introspection and deltas,
 * issue #6; where a test compared a parsed index with a constructed one, the constructed half's DDL assertions are
 * ported. See docs/weasel/port-notes-indexes.md.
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

    /** Partial: the constructed index's DDL. The parsed index and the canonical comparison are issue #6. */
    @Test
    fun ensure_asc_sort_order_nulls_default_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE

        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC NULLS LAST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_desc_sort_order_nulls_default_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("mt_immutable_timestamp(data ->> 'ArrivalDate'::text)")
        index2.method = IndexMethod.BTREE
        index2.sortOrder = SortOrder.DESC

        assertTrue(index2.toDDL(parent).contains("DESC"))
        assertFalse(index2.toDDL(parent).contains("DESC NULLS FIRST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_asc_sort_order_nulls_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.FIRST

        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertTrue(index2.toDDL(parent).contains("NULLS FIRST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_sort_order_nulls_first_without_asc_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.FIRST

        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertTrue(index2.toDDL(parent).contains("NULLS FIRST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_sort_order_nulls_last_without_asc_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.nullsSortOrder = NullsSortOrder.LAST

        assertFalse(index2.toDDL(parent).contains("ASC"))
        assertFalse(index2.toDDL(parent).contains("ASC NULLS LAST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_desc_sort_order_nulls_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.sortOrder = SortOrder.DESC
        index2.nullsSortOrder = NullsSortOrder.LAST

        assertTrue(index2.toDDL(parent).contains("DESC NULLS LAST"))
    }

    /** Partial: the constructed index's DDL. */
    @Test
    fun ensure_collation_is_handled_properly() {
        val index2 = IndexDefinition("idx_1").againstColumns("column1")
        index2.method = IndexMethod.BTREE
        index2.collation = "de_DE"

        assertTrue(index2.toDDL(parent).contains("COLLATE \"de_DE\""))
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
}
