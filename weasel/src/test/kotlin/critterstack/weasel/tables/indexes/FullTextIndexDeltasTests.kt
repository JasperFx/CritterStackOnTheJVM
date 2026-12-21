package critterstack.weasel.tables.indexes

import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/FullTextIndexDefinitionDeltasTests.cs (class `FullTextIndexDeltasTests`): a full-text
 * index as `pg_get_indexdef` renders it (`::regconfig`, `::text`, its own brackets) is the index the model declared,
 * and a changed one is an update or a recreation. Through [IndexSeam]. Schema `ip6_fts_deltas`.
 */
internal class FullTextIndexDeltasTests : IndexDeltasDetectionContext("ip6_fts_deltas", "users") {
    @Test
    fun wholedoc_fts_index_comparison_works() {
        theTable.modifyColumn("data").addFullTextIndex()

        assertNoDeltasAfterPatching()
    }

    @Test
    fun fts_index_comparison_must_take_into_account_automatic_cast() {
        theTable.modifyColumn("data").addFullTextIndex(documentConfig = "(data ->> 'Name')")

        assertNoDeltasAfterPatching()
    }

    @Test
    fun multifield_fts_index_comparison_must_take_into_account_automatic_cast() {
        theTable.modifyColumn("data").addFullTextIndex(documentConfig = "((data ->> 'FirstName') || ' ' || (data ->> 'LastName'))")

        assertNoDeltasAfterPatching()
    }

    @Test
    fun modified_fts_index_comparison_must_generate_index_update() {
        theTable.modifyColumn("data").addFullTextIndex(documentConfig = "(data ->> 'Name')")

        createSchemaObjectInDatabase()

        theTable.indexes.clear()
        theTable.modifyColumn("data").addFullTextIndex(documentConfig = "((data ->> 'FirstName') || ' ' || (data ->> 'LastName'))")

        assertIndexUpdate("${theTable.identifier.name.value}_idx_fts")
    }

    @Test
    fun modified_fts_index_by_regConfig_comparison_must_generate_index_update() {
        val documentConfig = "(data ->> 'Name')"
        theTable.modifyColumn("data").addFullTextIndex(documentConfig = documentConfig)

        createSchemaObjectInDatabase()

        theTable.indexes.clear()
        val newRegConfig = "italian"
        theTable.modifyColumn("data").addFullTextIndex(newRegConfig, documentConfig)

        assertIndexRecreation("${theTable.identifier.name.value}_${newRegConfig}_idx_fts", "${theTable.identifier.name.value}_idx_fts")
    }

    @Test
    fun modified_fts_index_with_customIndex_by_regConfig_comparison_must_generate_index_update() {
        val documentConfig = "(data ->> 'Name')"
        val indexName = "custom_index_name"

        theTable.modifyColumn("data").addFullTextIndex(documentConfig = documentConfig, indexName = indexName)

        createSchemaObjectInDatabase()

        theTable.indexes.clear()
        val newRegConfig = "italian"
        theTable.modifyColumn("data").addFullTextIndex(newRegConfig, documentConfig, indexName = indexName)

        assertIndexUpdate(indexName)
    }
}
