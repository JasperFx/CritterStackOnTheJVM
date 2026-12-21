package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db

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
}
