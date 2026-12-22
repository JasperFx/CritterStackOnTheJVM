package net.jasperfx.weasel.tables

import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.schema.toDropSql
import net.jasperfx.weasel.testing.Db

/**
 * The stand-in for Weasel's `IntegrationContext` in the schema model's tests (issue #5): each test class owns a
 * `tbl_`-prefixed schema, and objects are created by executing their own DDL, since applying a migration is issue #6.
 * Verification reads the catalog.
 */
internal object TestSchemas {
    /** `drop schema if exists … cascade; create schema …`. */
    fun reset(schema: String) {
        val name = Identifier.of(schema)
        Db.exec(SqlText().append("drop schema if exists ").appendIdentifier(name).append(" cascade; create schema ").appendIdentifier(name).toString())
    }

    fun drop(schema: String) {
        Db.exec(SqlText().append("drop schema if exists ").appendIdentifier(Identifier.of(schema)).append(" cascade").toString())
    }

    /** Weasel's `CreateSchemaObjectInDatabase`, reduced to executing the object's create DDL. */
    fun create(obj: SchemaObject) = Db.exec(obj.toCreateSql())

    fun dropObject(obj: SchemaObject) = Db.exec(obj.toDropSql())

    fun tableExists(schema: String, table: String): Boolean =
        Db.scalarLong("select count(*) from information_schema.tables where table_schema = ? and table_name = ?", schema, table) == 1L

    fun sequenceExists(schema: String, sequence: String): Boolean =
        Db.scalarLong("select count(*) from information_schema.sequences where sequence_schema = ? and sequence_name = ?", schema, sequence) == 1L

    fun functionExists(schema: String, function: String): Boolean =
        Db.scalarLong("select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = ?", schema, function) > 0L

    /** The text of one row/column, or null. */
    fun scalarText(sql: String, vararg parameters: Any?): String? = Db.connect().use { c ->
        c.prepareStatement(sql).use { ps ->
            Db.bind(c, ps, parameters)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }
}
