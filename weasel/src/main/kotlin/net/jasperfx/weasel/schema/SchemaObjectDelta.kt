package net.jasperfx.weasel.schema

import net.jasperfx.weasel.SqlText

/** The difference between an expected [SchemaObject] and what the database holds: Weasel's `ISchemaObjectDelta`. */
interface SchemaObjectDelta {
    val schemaObject: SchemaObject
    val difference: SchemaPatchDifference

    /** The DDL that makes the database match. */
    fun writeUpdate(migrator: Migrator, writer: SqlText)

    /** The DDL that undoes [writeUpdate]. */
    fun writeRollback(migrator: Migrator, writer: SqlText)

    /** The DDL that restores what was there before, for a rollback of an update. */
    fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText)
}

/** A delta that knows a reason it is invalid: Weasel's `ISchemaObjectDeltaWithReason`. */
interface SchemaObjectDeltaWithReason : SchemaObjectDelta {
    val invalidReason: String?
}

/** A delta that looks across the whole migration once every delta is known: Weasel's `ISchemaObjectDeltaWithPostProcessing`. */
interface SchemaObjectDeltaWithPostProcessing : SchemaObjectDelta {
    fun postProcess(allDeltas: List<SchemaObjectDelta>)
}

/**
 * The delta of an object that is either there or not (a sequence, an extension, a schema): Weasel's
 * `SchemaObjectDelta`. CREATE writes the create statement and rolls back with the drop.
 */
open class SimpleSchemaObjectDelta(
    final override val schemaObject: SchemaObject,
    final override val difference: SchemaPatchDifference,
) : SchemaObjectDelta {
    override fun writeUpdate(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.CREATE) schemaObject.writeCreateStatement(migrator, writer)
    }

    override fun writeRollback(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.CREATE) schemaObject.writeDropStatement(migrator, writer)
    }

    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {}

    override fun toString(): String = "${schemaObject.identifier.qualifiedName}: $difference"
}

/**
 * The delta of an object that is replaced whole when it changes (a view, a trigger, a stored procedure, a
 * user-defined type): Weasel's non-generic `SchemaObjectDelta`. The update drops it, guarded, and creates it again;
 * the rollback of a creation drops it. Weasel writes no rollback at all; the drop is what
 * [SimpleSchemaObjectDelta] writes too.
 */
open class DropAndCreateDelta @JvmOverloads constructor(
    final override val schemaObject: SchemaObject,
    final override val difference: SchemaPatchDifference,
    final override val invalidReason: String? = null,
) : SchemaObjectDeltaWithReason {
    override fun writeUpdate(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.NONE) return
        schemaObject.writeDropStatement(migrator, writer)
        schemaObject.writeCreateStatement(migrator, writer)
    }

    override fun writeRollback(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.CREATE) schemaObject.writeDropStatement(migrator, writer)
    }

    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {}

    override fun toString(): String = "${schemaObject.identifier.qualifiedName}: $difference"
}
