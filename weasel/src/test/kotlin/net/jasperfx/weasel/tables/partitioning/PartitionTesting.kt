package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.schema.IntrospectionResults
import net.jasperfx.weasel.testing.Db
import java.sql.Connection

/**
 * Shared plumbing for the partitioning tests. Every test class works in its own `part_*` schema, created and dropped
 * by the class, so it never collides with another suite on the same database.
 */
internal object PartitionTesting {
    private const val PARTITIONS =
        "select c.relname, pg_get_expr(c.relpartbound, c.oid) from pg_inherits i " +
            "join pg_class c on c.oid = i.inhrelid join pg_class p on p.oid = i.inhparent " +
            "join pg_namespace n on n.oid = p.relnamespace where n.nspname = ? and p.relname = ? order by c.relname"

    fun resetSchema(schema: String) {
        val id = Identifier.of(schema)
        Db.exec(SqlText().append("drop schema if exists ").appendIdentifier(id).append(" cascade; create schema ").appendIdentifier(id).append(";").toString())
    }

    fun dropSchema(schema: String) {
        Db.exec(SqlText().append("drop schema if exists ").appendIdentifier(Identifier.of(schema)).append(" cascade;").toString())
    }

    /** Run the table's whole create DDL. */
    fun create(table: Table) = Db.exec(table.toCreateSql(PostgresqlMigrator()))

    /** DDL written by [write]. */
    fun ddl(write: (SqlText) -> Unit): String = SqlText().also(write).toString()

    /** `partition name → pg_get_expr(relpartbound)` for every partition of [parent], by name. */
    fun partitionsOf(parent: DbObjectName): Map<String, String> = Db.connect().use { c ->
        c.prepareStatement(PARTITIONS).use { ps ->
            ps.setString(1, parent.schema.value)
            ps.setString(2, parent.name.value)
            ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
        }
    }

    fun tableExists(schema: String, name: String): Boolean =
        Db.scalarLong("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?", schema, name) > 0

    /**
     * The table's partitioning as the database holds it, read through the #6 seam exactly as the table delta reads
     * it: [PartitionIntrospection.configureQueryCommand] in a command of its own, [PartitionIntrospection.read] over
     * its one result set. Weasel's tests reach it through `FetchExistingAsync`.
     */
    fun fetchPartitioning(table: Table, conn: Connection? = null): TablePartitioning? {
        fun run(c: Connection): TablePartitioning? {
            val builder = CommandBuilder()
            PartitionIntrospection.configureQueryCommand(builder, table)
            return c.prepareStatement(builder.compose(null)).use { ps ->
                builder.bind(ps)
                PartitionIntrospection.read(IntrospectionResults(ps), table)
            }
        }
        return if (conn != null) run(conn) else Db.connect().use { run(it) }
    }

    /**
     * A table standing for what the database holds, as far as the partition seam needs it: [table]'s name, the
     * columns the database has (names and `information_schema` types), and its partitioning as read back.
     */
    fun existing(table: Table, conn: Connection? = null): Table {
        fun read(c: Connection) = Table(table.identifier).also { existing ->
            c.prepareStatement("select column_name, data_type from information_schema.columns where table_schema = ? and table_name = ? order by ordinal_position").use { ps ->
                ps.setString(1, table.identifier.schema.value)
                ps.setString(2, table.identifier.name.value)
                ps.executeQuery().use { rs -> while (rs.next()) existing.addColumn(TableColumnOf(rs.getString(1), rs.getString(2))) }
            }
            existing.partitioning = fetchPartitioning(table, c)
        }
        return if (conn != null) read(conn) else Db.connect().use { read(it) }
    }

    @Suppress("FunctionName")
    private fun TableColumnOf(name: String, type: String) = net.jasperfx.weasel.tables.TableColumn(name, type, true)

    /** The partition half of [table]'s delta against the database: what `Table.createDelta` computes through the seam. */
    fun compare(table: Table, conn: Connection? = null): PartitionComparison = PartitionIntrospection.compare(table, existing(table, conn))

    /**
     * Apply the partition half of [table]'s delta, as the table delta would: [PartitionComparison.writeUpdate], under a
     * non-transactional migrator, so a rebuild opens its own transaction (its `LOCK TABLE` needs one). Returns the
     * comparison it applied.
     */
    fun applyPartitionDelta(table: Table, conn: Connection? = null): PartitionComparison {
        val comparison = compare(table, conn)
        val sql = ddl { comparison.writeUpdate(PostgresqlMigrator().also { m -> m.isTransactional = false }, it, table) }
        if (sql.isNotBlank()) {
            if (conn != null) Db.execOn(conn, sql) else Db.exec(sql)
        }
        return comparison
    }
}
