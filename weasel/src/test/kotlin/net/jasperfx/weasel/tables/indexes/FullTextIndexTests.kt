package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TableColumn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/FullTextIndexDefinitionTests.cs (class `FullTextIndexTests`), every test. The expected DDL
 * is written out in full rather than templated (the SQL gate refuses templates in SQL text).
 */
class FullTextIndexTests {
    private val tableName = DbObjectName("public", "mt_doc_target")
    private val parent = Table(tableName)

    @Test
    fun creating_a_full_text_index_should_create_the_index_on_the_table() {
        val index = FullTextIndexDefinition(tableName, DATA_DOCUMENT_CONFIG, indexPrefix = TABLE_PREFIX)

        assertEquals(
            "CREATE INDEX mt_doc_target_idx_fts ON public.mt_doc_target USING gin (to_tsvector('english',data));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_custom_indexName_without_tableprefix_should_create_the_index_on_the_table() {
        val index = FullTextIndexDefinition(tableName, DATA_DOCUMENT_CONFIG, indexName = "custom_index_name", indexPrefix = TABLE_PREFIX)

        assertEquals(
            "CREATE INDEX mt_custom_index_name ON public.mt_doc_target USING gin (to_tsvector('english',data));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_custom_indexName_without_prefix_should_create_the_index_on_the_table() {
        val index = FullTextIndexDefinition(tableName, DATA_DOCUMENT_CONFIG, indexName = "custom_index_name")

        assertEquals(
            "CREATE INDEX custom_index_name ON public.mt_doc_target USING gin (to_tsvector('english',data));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_custom_document_configuration_should_create_the_index_without_regConfig_in_indexname_custom_document_configuration() {
        val index = FullTextIndexDefinition(tableName, "(data ->> 'AnotherString' || ' ' || 'test')")

        assertEquals(
            "CREATE INDEX mt_doc_target_idx_fts ON public.mt_doc_target USING gin (to_tsvector('english',(data ->> 'AnotherString' || ' ' || 'test')));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_custom_document_configuration_and_custom_regConfig_should_create_the_index_with_custom_regConfig_in_indexname_custom_document_configuration() {
        val index = FullTextIndexDefinition(tableName, "(data ->> 'AnotherString' || ' ' || 'test')", regConfig = "french", indexPrefix = TABLE_PREFIX)

        assertEquals(
            "CREATE INDEX mt_doc_target_french_idx_fts ON public.mt_doc_target USING gin (to_tsvector('french',(data ->> 'AnotherString' || ' ' || 'test')));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_single_member_should_create_the_index_without_regConfig_in_indexname_and_member_selectors() {
        val index = FullTextIndexDefinition(tableName, "(data ->> 'SomeProperty')", indexPrefix = TABLE_PREFIX)

        assertEquals(
            "CREATE INDEX mt_doc_target_idx_fts ON public.mt_doc_target USING gin (to_tsvector('english',(data ->> 'SomeProperty')));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_multiple_members_should_create_the_index_without_regConfig_in_indexname_and_members_selectors() {
        val index = FullTextIndexDefinition(tableName, "((data ->> 'SomeProperty') || ' ' || (data ->> 'AnotherProperty'))", indexPrefix = TABLE_PREFIX)

        assertEquals(
            "CREATE INDEX mt_doc_target_idx_fts ON public.mt_doc_target USING gin (to_tsvector('english',((data ->> 'SomeProperty') || ' ' || (data ->> 'AnotherProperty'))));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_a_full_text_index_with_multiple_members_and_custom_configuration_should_create_the_index_with_custom_configuration_and_members_selectors() {
        val index = FullTextIndexDefinition(
            tableName,
            "((data ->> 'SomeProperty') || ' ' || (data ->> 'AnotherProperty'))",
            "french",
            "custom_index_name",
            TABLE_PREFIX,
        )

        assertEquals(
            "CREATE INDEX mt_custom_index_name ON public.mt_doc_target USING gin (to_tsvector('french',((data ->> 'SomeProperty') || ' ' || (data ->> 'AnotherProperty'))));",
            index.toDDL(parent),
        )
    }

    @Test
    fun creating_multiple_full_text_index_with_different_regConfigs_and_custom_data_config_should_create_the_indexes_with_different_recConfigs() {
        // Given
        val column = parent.addColumn(TableColumn("data", "jsonb"))

        // When
        column.addFullTextIndex("french", "(data ->> 'SomeProperty')")
        column.addFullTextIndex("italian", "(data ->> 'AnotherProperty')")

        // Then
        assertEquals(2, parent.indexes.size)

        val frenchIndex = parent.indexes[0] as IndexDefinition
        val italianIndex = parent.indexes[1] as IndexDefinition

        assertEquals(
            "CREATE INDEX mt_doc_target_french_idx_fts ON public.mt_doc_target USING gin (to_tsvector('french',(data ->> 'SomeProperty')));",
            frenchIndex.toDDL(parent),
        )
        assertEquals(
            "CREATE INDEX mt_doc_target_italian_idx_fts ON public.mt_doc_target USING gin (to_tsvector('italian',(data ->> 'AnotherProperty')));",
            italianIndex.toDDL(parent),
        )
    }

    /**
     * Not in Weasel: the regconfig is a value, escaped as a literal. Weasel spliced it between quotes (`'{regConfig}'`),
     * the quoted-literal injection class issue #1 closes.
     */
    @Test
    fun a_reg_config_is_escaped_as_a_literal() {
        val index = FullTextIndexDefinition(tableName, DATA_DOCUMENT_CONFIG, regConfig = "english');drop table x;--", indexName = "fts")

        assertEquals(
            "CREATE INDEX fts ON public.mt_doc_target USING gin (to_tsvector('english'');drop table x;--',data));",
            index.toDDL(parent),
        )
    }

    private companion object {
        const val TABLE_PREFIX = "mt_"
        const val DATA_DOCUMENT_CONFIG = "data"
    }
}
