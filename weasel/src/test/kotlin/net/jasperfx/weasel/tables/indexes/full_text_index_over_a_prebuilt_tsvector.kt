package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Weasel's Tables/Indexes/full_text_index_over_a_prebuilt_tsvector.cs (weasel#541), every test: an expression that
 * already is a `tsvector` (per-member `setweight` weighting) is indexed as is, not wrapped in another `to_tsvector`.
 * Expected DDL is written out in full (the SQL gate refuses templates in SQL text).
 */
class full_text_index_over_a_prebuilt_tsvector {
    private val tableName = DbObjectName("public", "mt_doc_achievement")
    private val parent = Table(tableName)

    @Test
    fun the_expression_is_indexed_without_a_to_tsvector_wrapper() {
        val index = FullTextIndexDefinition.forTsVector(tableName, WEIGHTED)

        assertEquals(
            "CREATE INDEX mt_doc_achievement_idx_fts ON public.mt_doc_achievement USING gin ((" +
                "setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'Description', '')), 'C')));",
            index.toDDL(parent),
        )
    }

    @Test
    fun the_ddl_does_not_convert_the_vector_again() {
        val ddl = FullTextIndexDefinition.forTsVector(tableName, WEIGHTED).toDDL(parent)

        assertFalse(ddl.contains("to_tsvector('english',setweight"))
        assertTrue(ddl.contains("gin ((setweight("))
    }

    @Test
    fun the_index_name_still_derives_and_still_takes_a_prefix() {
        assertEquals("mt_doc_achievement_idx_fts", FullTextIndexDefinition.forTsVector(tableName, WEIGHTED).name.value)

        assertEquals("mt_ranked", FullTextIndexDefinition.forTsVector(tableName, WEIGHTED, "ranked", TABLE_PREFIX).name.value)
    }

    @Test
    fun the_indexed_vector_is_readable_back_off_the_definition() {
        assertEquals("($WEIGHTED)", FullTextIndexDefinition.forTsVector(tableName, WEIGHTED).indexedTsVector)

        assertEquals("to_tsvector('english',data)", FullTextIndexDefinition(tableName, "data").indexedTsVector)

        assertEquals("to_tsvector('italian',data)", FullTextIndexDefinition(tableName, "data", "italian").indexedTsVector)
    }

    @Test
    fun the_indexed_vector_is_exactly_what_lands_in_the_ddl() {
        for (index in listOf(
            FullTextIndexDefinition.forTsVector(tableName, WEIGHTED),
            FullTextIndexDefinition(tableName, "data"),
            FullTextIndexDefinition(tableName, "(data ->> 'Name')", "italian"),
        )) {
            val expected = StringBuilder().append("USING gin (").append(index.indexedTsVector).append(");").toString()
            assertTrue(index.toDDL(parent).contains(expected), index.toDDL(parent))
        }
    }

    /** Weasel throws `ArgumentOutOfRangeException`; the Kotlin argument check is [IllegalArgumentException]. */
    @Test
    fun an_empty_tsvector_expression_is_refused() {
        assertThrows(IllegalArgumentException::class.java) { FullTextIndexDefinition.forTsVector(tableName, "  ") }
    }

    @Test
    fun clearing_the_expression_falls_back_to_the_document_config() {
        val index = FullTextIndexDefinition(tableName, "data").also { it.tsVectorExpression = WEIGHTED }

        assertEquals("($WEIGHTED)", index.indexedTsVector)

        index.tsVectorExpression = "   "

        assertNull(index.tsVectorExpression)
        assertEquals("to_tsvector('english',data)", index.indexedTsVector)
    }

    @ParameterizedTest
    @MethodSource("untouchedDefinitions")
    fun an_untouched_definition_emits_exactly_what_it_always_did(documentConfig: String, regConfig: String?, expectedDdl: String) {
        val index = FullTextIndexDefinition(tableName, documentConfig, regConfig)

        assertEquals(expectedDdl, index.toDDL(parent))
    }

    companion object {
        private const val TABLE_PREFIX = "mt_"

        private const val WEIGHTED =
            "setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'Description', '')), 'C')"

        @JvmStatic
        fun untouchedDefinitions(): List<Arguments> = listOf(
            Arguments.of(
                "data", null,
                "CREATE INDEX mt_doc_achievement_idx_fts ON public.mt_doc_achievement USING gin (to_tsvector('english',data));",
            ),
            Arguments.of(
                "data", "italian",
                "CREATE INDEX mt_doc_achievement_italian_idx_fts ON public.mt_doc_achievement USING gin (to_tsvector('italian',data));",
            ),
            Arguments.of(
                "(data ->> 'AnotherString' || ' ' || 'test')", null,
                "CREATE INDEX mt_doc_achievement_idx_fts ON public.mt_doc_achievement USING gin (to_tsvector('english',(data ->> 'AnotherString' || ' ' || 'test')));",
            ),
            Arguments.of(
                "((data ->> 'FirstName') || ' ' || (data ->> 'LastName'))", "french",
                "CREATE INDEX mt_doc_achievement_french_idx_fts ON public.mt_doc_achievement USING gin (to_tsvector('french',((data ->> 'FirstName') || ' ' || (data ->> 'LastName'))));",
            ),
        )
    }
}
