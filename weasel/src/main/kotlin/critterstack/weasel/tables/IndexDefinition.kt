package critterstack.weasel.tables

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText

/**
 * PLACEHOLDER, replaced by the full port of Weasel's `IndexDefinition` (issue #5). Keep this constructor and the
 * [TableIndex] contract; everything else is the port's to define.
 */
open class IndexDefinition(name: String) : TableIndex {
    override val name: Identifier = Identifier.ofTruncated(name)
    var columns: List<String> = emptyList()

    override fun toCreateSql(parent: Table, concurrently: Boolean): String {
        val sql = SqlText().append("CREATE INDEX ").appendIdentifier(name).append(" ON ").appendIdentifier(parent.identifier).append(" (")
        columns.forEachIndexed { i, c -> if (i > 0) sql.append(", "); sql.appendIdentifier(Identifier.of(c)) }
        return sql.append(");").toString()
    }
}
