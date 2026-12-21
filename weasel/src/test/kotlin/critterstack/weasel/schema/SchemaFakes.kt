package critterstack.weasel.schema

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText

/** Fakes for the Weasel.Core migration tests: an object that writes marker lines, and deltas over it. */
internal open class FakeSchemaObject(
    schema: String = "public",
    name: String = "fake",
    private val create: String = "",
    private val drop: String = "",
) : SchemaObject {
    override val identifier: DbObjectName = DbObjectName(schema, name)

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        if (create.isNotEmpty()) writer.appendFragment(create).appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        if (drop.isNotEmpty()) writer.appendFragment(drop).appendLine()
    }
}

internal open class FakeDelta(
    override val difference: SchemaPatchDifference,
    override val schemaObject: SchemaObject,
    private val name: String = "FakeDelta for ${schemaObject.identifier.qualifiedName}",
    private val update: String = "",
    private val rollback: String = "",
    private val restoration: String = "",
) : SchemaObjectDelta {
    override fun writeUpdate(migrator: Migrator, writer: SqlText) { if (update.isNotEmpty()) writer.appendFragment(update).appendLine() }
    override fun writeRollback(migrator: Migrator, writer: SqlText) { if (rollback.isNotEmpty()) writer.appendFragment(rollback).appendLine() }
    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {
        if (restoration.isNotEmpty()) writer.appendFragment(restoration).appendLine()
    }
    override fun toString(): String = name
}
