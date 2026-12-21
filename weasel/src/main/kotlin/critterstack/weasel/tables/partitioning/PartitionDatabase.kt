package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.tables.Table
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException

/**
 * What the managed partitions need of a database: the two members of Weasel's `PostgresqlDatabase` they use. A
 * connection to run on, and every schema object the database owns, so a manager can find the tables it partitions
 * (`AllObjects().OfType<Table>()`). A future `Database` type implements it.
 */
interface PartitionedDatabase {
    /** A new open connection. The caller closes it. */
    fun openConnection(): Connection

    /** Every schema object this database creates: Weasel's `AllObjects()`. */
    fun allObjects(): List<SchemaObject>
}

/** How adding partitions to one table went: Weasel's `PartitionMigrationStatus`. */
enum class PartitionMigrationStatus { COMPLETE, FAILED, REQUIRES_TABLE_REBUILD }

/** Weasel's `TablePartitionStatus`. */
data class TablePartitionStatus(val identifier: DbObjectName, val status: PartitionMigrationStatus)

/**
 * The JDBC plumbing the managed partitions share. Values are bound as `?` parameters; names reach SQL only through
 * the [critterstack.weasel.SqlText] the callers build their statements with.
 */
internal object PartitionSql {
    const val UNDEFINED_TABLE = "42P01"
    const val DUPLICATE_TABLE = "42P07"
    const val UNIQUE_VIOLATION = "23505"

    fun bind(conn: Connection, ps: PreparedStatement, parameters: Array<out Any?>) {
        parameters.forEachIndexed { i, p ->
            when (p) {
                null -> ps.setNull(i + 1, java.sql.Types.VARCHAR)
                is Array<*> -> ps.setArray(i + 1, conn.createArrayOf("text", p))
                is Collection<*> -> ps.setArray(i + 1, conn.createArrayOf("text", p.toTypedArray()))
                else -> ps.setObject(i + 1, p)
            }
        }
    }

    /** Run one statement written in code or by the schema model, values bound as parameters. */
    fun execute(conn: Connection, sql: String, vararg parameters: Any?) {
        conn.prepareStatement(sql).use { ps ->
            bind(conn, ps, parameters)
            ps.execute()
        }
    }

    /** The rows of one query, each mapped by [read]. */
    fun <T> query(conn: Connection, sql: String, vararg parameters: Any?, read: (java.sql.ResultSet) -> T): List<T> =
        conn.prepareStatement(sql).use { ps ->
            bind(conn, ps, parameters)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
        }

    /** The single boolean of one query. */
    fun bool(conn: Connection, sql: String, vararg parameters: Any?): Boolean =
        query(conn, sql, *parameters) { it.getBoolean(1) }.firstOrNull() ?: false

    /**
     * Run [block] in one transaction on [conn], committed on success and rolled back on failure, the connection's
     * auto-commit restored either way.
     */
    fun <T> inTransaction(conn: Connection, block: () -> T): T {
        val wasAutoCommit = conn.autoCommit
        if (wasAutoCommit) conn.autoCommit = false
        try {
            val result = block()
            conn.commit()
            return result
        } catch (e: Throwable) {
            runCatching { conn.rollback() }
            throw e
        } finally {
            if (wasAutoCommit) conn.autoCommit = true
        }
    }

    /** Whether the table is there: `to_regclass(name) is not null`, the name a parameter. */
    fun exists(conn: Connection, table: DbObjectName): Boolean = bool(conn, "select to_regclass(?) is not null", table.sql)

    /** The SQLSTATE of [e], or of the first chained exception that has one. */
    fun sqlState(e: Throwable): String? {
        var current: Throwable? = e
        while (current != null) {
            if (current is SQLException && current.sqlState != null) return current.sqlState
            current = current.cause
        }
        return null
    }
}

/**
 * Weasel.Core's `ReferencingTablesFirst`: [tables] ordered so a table holding a foreign key to another one in the set
 * comes before that table, the order rows and partitions have to be removed in. Self-references are ignored; a cycle
 * is broken, not refused, so the removal then fails on it as it would have unordered. Otherwise stable.
 */
internal fun referencingTablesFirst(tables: List<Table>): List<Table> {
    if (tables.size < 2) return tables.toList()
    val result = ArrayList<Table>(tables.size)
    val done = HashSet<Table>()
    val visiting = HashSet<Table>()

    fun referencing(referenced: Table) = tables.filter { other ->
        other !== referenced && other.foreignKeys.any { it.linkedTable != null && it.linkedTable == referenced.identifier }
    }

    fun visit(table: Table) {
        if (table in done || !visiting.add(table)) return
        for (dependency in referencing(table)) visit(dependency)
        visiting.remove(table)
        if (done.add(table)) result += table
    }

    for (table in tables) visit(table)
    return result
}
