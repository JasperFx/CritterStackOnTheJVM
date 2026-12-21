package critterstack.weasel.tables.indexes

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.partitioning.TablePartitioning
import critterstack.weasel.testing.Db
import java.sql.Connection

/** Database plumbing for the index tests. Every schema these tests create starts `idx_`, or lives in a rolled-back transaction. */
internal object IndexDb {
    /** Run [block] on one connection inside a transaction that is always rolled back: nothing is left for others to see. */
    fun <T> inRolledBackTransaction(block: (Connection) -> T): T = Db.connect().use { c ->
        c.autoCommit = false
        try {
            block(c)
        } finally {
            c.rollback()
        }
    }

    /** A single bigint on [conn]; values bound as parameters. */
    fun scalarLong(conn: Connection, sql: String, vararg parameters: Any?): Long =
        conn.prepareStatement(sql).use { ps ->
            Db.bind(conn, ps, parameters)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    /** Whether `pg_indexes` lists the index. */
    fun indexExists(conn: Connection, schema: String, table: String, index: String): Boolean =
        scalarLong(conn, "select count(*) from pg_indexes where schemaname = ? and tablename = ? and indexname = ?", schema, table, index) == 1L

    /** `drop schema if exists … cascade; create schema …`. */
    fun recreateSchema(conn: Connection, schema: String) {
        Db.execOn(conn, dropSchemaSql(schema))
        Db.execOn(conn, SqlText().append("create schema ").appendIdentifier(Identifier.of(schema)).toString())
    }

    fun dropSchemaSql(schema: String): String =
        SqlText().append("drop schema if exists ").appendIdentifier(Identifier.of(schema)).append(" cascade").toString()

    /**
     * Run a script the way Weasel's migrator does: each `--WEASEL_INDEX_CREATION_BEGIN … _END` block as a command of
     * its own (a concurrent build cannot run in a transaction block, nor in a multi-statement command), the rest as
     * commands between them.
     */
    fun runScript(script: String) = Db.connect().use { conn ->
        var rest = script
        while (rest.isNotBlank()) {
            val begin = rest.indexOf(IndexDefinition.INDEX_CREATION_BEGIN_COMMENT)
            if (begin < 0) {
                Db.execOn(conn, rest)
                break
            }
            val before = rest.substring(0, begin)
            if (before.isNotBlank()) Db.execOn(conn, before)
            val end = rest.indexOf(IndexDefinition.INDEX_CREATION_END_COMMENT, begin)
            check(end > begin) { "An index creation block was not closed" }
            Db.execOn(conn, rest.substring(begin + IndexDefinition.INDEX_CREATION_BEGIN_COMMENT.length, end))
            rest = rest.substring(end + IndexDefinition.INDEX_CREATION_END_COMMENT.length)
        }
    }
}

/**
 * A stand-in for list partitioning: the partitioning port is another part of issue #5, and the index DDL only needs
 * the partition columns and the partition tables' names. The tables themselves are created by the test.
 */
internal class StubPartitioning(override val columns: List<String>, private val names: List<String>) : TablePartitioning {
    override fun writePartitionBy(writer: SqlText) = throw UnsupportedOperationException("The test creates the table")
    override fun writeCreateStatement(writer: SqlText, parent: Table) = throw UnsupportedOperationException("The test creates the partitions")
    override fun partitionTableNames(parent: Table): List<String> = names
}
