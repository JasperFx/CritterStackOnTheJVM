package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.IndexDefinition

/**
 * PLACEHOLDER for the full port of Weasel's `FullTextIndexDefinition` (issue #5). Keep this constructor: the table's
 * `addFullTextIndex` builds it.
 */
open class FullTextIndexDefinition(
    val parent: DbObjectName,
    val documentConfig: String,
    regConfig: String? = null,
    indexName: String? = null,
    indexPrefix: String? = null,
) : IndexDefinition(indexName ?: ((indexPrefix ?: "") + parent.name.value + "_idx_fts")) {
    val regConfig: String = regConfig ?: "english"
}
