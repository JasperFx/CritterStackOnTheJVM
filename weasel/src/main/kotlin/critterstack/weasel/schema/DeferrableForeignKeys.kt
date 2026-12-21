package critterstack.weasel.schema

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText

/**
 * A delta that writes foreign keys as part of its object's creation, and can hold some of them back until every
 * delta in the migration has run: Weasel's `ISchemaObjectDeltaWithDeferrableForeignKeys`. A key pointing at a table
 * the same migration creates later references something that does not exist yet, and when two tables reference each
 * other no order solves it. [SchemaMigration] defers only the keys that would fail, so the DDL of a schema that never
 * had the problem is unchanged.
 */
interface SchemaObjectDeltaWithDeferrableForeignKeys : SchemaObjectDelta {
    /** The keys this delta creates: (name, linked table). */
    val foreignKeysToCreate: List<Pair<String, DbObjectName>>

    val hasDeferredForeignKeys: Boolean

    /** Hold back the key named [name], one of [foreignKeysToCreate]. */
    fun deferForeignKey(name: String)

    fun writeCreateWithoutDeferredForeignKeys(migrator: Migrator, writer: SqlText)

    fun writeDeferredForeignKeys(migrator: Migrator, writer: SqlText)
}
