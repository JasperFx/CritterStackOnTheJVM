package net.jasperfx.weasel.schema

/**
 * A delta that can carry out an [SchemaPatchDifference.INVALID] change without discarding the object's data:
 * Weasel's `ISchemaObjectDeltaWithRebuild` (weasel#477, #538). When [canRebuildInPlace] is true, [Migrator.writeUpdate]
 * calls [writeUpdate] instead of dropping and recreating, [SchemaMigration.assertPatchingIsValid] does not refuse it
 * under [AutoCreate.CREATE_OR_UPDATE] (CREATE_ONLY still does: a rebuild is an update), and
 * [SchemaMigration.writeAllRollbacks] calls [writeRollback], which has to be the reverse rebuild.
 */
interface SchemaObjectDeltaWithRebuild : SchemaObjectDelta {
    val canRebuildInPlace: Boolean
}

/**
 * The migrator's one data-destroying branch, named so it can be warned about before it runs and refused by teams who
 * want [AutoCreate.ALL]'s convenience for additive changes only: Weasel's `DestructiveChange` (weasel#600). An
 * [SchemaPatchDifference.INVALID] delta that cannot rebuild in place is answered by a DROP and a CREATE, which for a
 * table is its data.
 */
object DestructiveChange {
    /** Would applying [delta] drop and recreate the object rather than alter or rebuild it? */
    @JvmStatic
    fun dropsAndRecreates(delta: SchemaObjectDelta): Boolean =
        delta.difference == SchemaPatchDifference.INVALID && !(delta is SchemaObjectDeltaWithRebuild && delta.canRebuildInPlace)

    /** Why [delta] cannot be applied incrementally: its own reason when it gives one, a generic one when not. */
    @JvmStatic
    fun describeReason(delta: SchemaObjectDelta): String {
        val reason = (delta as? SchemaObjectDeltaWithReason)?.invalidReason
        return if (!reason.isNullOrBlank()) reason else "the change cannot be expressed as an ALTER"
    }

    /**
     * The warning logged before the DROP runs ([MigrationLogger.destructiveChange]). Weasel's text points at `db-patch`
     * and `AutoCreate.CreateOrUpdate`; the JVM has no `db-patch`, so it points at [SchemaMigration.writeAllUpdates].
     */
    @JvmStatic
    fun describe(delta: SchemaObjectDelta): String =
        "AutoCreate.ALL is dropping and recreating ${delta.schemaObject.identifier.qualifiedName} because ${describeReason(delta)}; " +
            "any rows in it will be lost. Write the migration with SchemaMigration.writeAllUpdates to see it, or use " +
            "AutoCreate.CREATE_OR_UPDATE to be refused instead."

    /** The same sentence in the future tense, for reporting a migration without applying it. */
    @JvmStatic
    fun describePending(delta: SchemaObjectDelta): String =
        "${delta.schemaObject.identifier.qualifiedName} would be dropped and recreated because ${describeReason(delta)}; any rows in it would be lost."
}
