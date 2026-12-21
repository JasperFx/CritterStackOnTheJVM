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

/**
 * The index half of a table delta, driven through the #6 seam the table delta calls: the table's indexes read back
 * from `pg_get_indexdef` with `indisvalid` ([IndexDefinition.parse], [IndexDefinition.isValidInDatabase]), paired with
 * the expected ones by name, compared with [IndexDefinition.matches], and applied as Weasel's `TableDelta` writes
 * them: extra and different indexes dropped ([IndexDefinition.writeDropStatement]), missing and different ones built
 * ([IndexDefinition.buildCreateSql], concurrently when the index asks). Weasel's index tests reach this through
 * `FindDeltaAsync` / `ApplyAllAsync`; until the table delta lands here, they reach it through this.
 */
internal object IndexSeam {
    private const val EXISTING =
        "select pg_get_indexdef(i.oid), idx.indisvalid from pg_index idx join pg_class i on i.oid = idx.indexrelid " +
            "join pg_class t on t.oid = idx.indrelid join pg_namespace n on n.oid = t.relnamespace " +
            "where n.nspname = ? and t.relname = ? and not idx.indisprimary order by i.relname"

    /** The table's indexes as the database holds them, the primary key's left out (as Weasel's read does). */
    fun existingIndexes(table: Table, conn: Connection? = null): List<IndexDefinition> {
        fun read(c: Connection) = c.prepareStatement(EXISTING).use { ps ->
            ps.setString(1, table.identifier.schema.value)
            ps.setString(2, table.identifier.name.value)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(IndexDefinition.parse(rs.getString(1)).also { it.isValidInDatabase = rs.getBoolean(2) }) }
            }
        }
        return if (conn != null) read(conn) else Db.connect().use { read(it) }
    }

    class Changes(val missing: List<IndexDefinition>, val different: List<Pair<IndexDefinition, IndexDefinition>>, val extras: List<IndexDefinition>) {
        val hasChanges: Boolean get() = missing.isNotEmpty() || different.isNotEmpty() || extras.isNotEmpty()
        override fun toString() = "missing ${missing.map { it.name.value }}, different ${different.map { it.first.name.value }}, extra ${extras.map { it.name.value }}"
    }

    /** Weasel's `ItemDelta<IndexDefinition>` for [table]: by name, case-insensitively, then [IndexDefinition.matches]. */
    fun changes(table: Table, conn: Connection? = null): Changes {
        val expected = table.indexes.filterIsInstance<IndexDefinition>().filter { !table.hasIgnoredIndex(it.name.value) }
        val actual = existingIndexes(table, conn).filter { !table.hasIgnoredIndex(it.name.value) }
        fun named(list: List<IndexDefinition>, name: String) = list.firstOrNull { it.name.value.equals(name, ignoreCase = true) }

        val missing = expected.filter { named(actual, it.name.value) == null }
        val different = expected.mapNotNull { e -> named(actual, e.name.value)?.let { a -> if (e.matches(a, table)) null else e to a } }
        val extras = actual.filter { named(expected, it.name.value) == null }
        return Changes(missing, different, extras)
    }

    /** The index DDL the table delta writes for [changes]. */
    fun updateSql(table: Table, changes: Changes): String {
        val sql = SqlText()
        for (extra in changes.extras) extra.writeDropStatement(table, sql)
        for ((_, actual) in changes.different) actual.writeDropStatement(table, sql)
        for (index in changes.missing) sql.appendFragment(index.buildCreateSql(table, index.isConcurrent)).appendLine()
        for ((expected, _) in changes.different) sql.appendFragment(expected.buildCreateSql(table, expected.isConcurrent)).appendLine()
        return sql.toString()
    }

    /**
     * Weasel's `ApplyAllAsync` of one table, its index half: create the table from its DDL when it is missing, else
     * apply its index changes. On [conn] when given (inside a transaction, no concurrent build), else as scripts.
     */
    fun applyTable(table: Table, conn: Connection? = null) {
        val exists = { c: Connection ->
            IndexDb.scalarLong(c, "select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?",
                table.identifier.schema.value, table.identifier.name.value) > 0
        }
        val present = if (conn != null) exists(conn) else Db.connect().use(exists)
        if (!present) {
            val ddl = SqlText().append("create schema if not exists ").appendIdentifier(table.identifier.schema).append(";").appendLine()
                .appendFragment(critterstack.weasel.schema.PostgresqlMigrator().let { m -> SqlText().also { table.writeCreateStatement(m, it) }.toString() })
                .toString()
            if (conn != null) Db.execOn(conn, ddl) else IndexDb.runScript(ddl)
        } else {
            apply(table, conn)
        }
    }

    /** Apply the index changes: on [conn] when given (no concurrent build), else as a script split on the markers. */
    fun apply(table: Table, conn: Connection? = null): Changes {
        val changes = changes(table, conn)
        val sql = updateSql(table, changes)
        if (sql.isNotBlank()) {
            if (conn != null) Db.execOn(conn, sql) else IndexDb.runScript(sql)
        }
        return changes
    }
}
