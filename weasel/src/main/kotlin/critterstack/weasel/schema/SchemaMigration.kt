package critterstack.weasel.schema

import critterstack.weasel.CommandBuilder
import critterstack.weasel.SqlText
import java.sql.Connection

/**
 * The deltas between a set of expected objects and the database, and the scripts that reconcile them: Weasel's
 * `SchemaMigration`.
 */
class SchemaMigration(deltas: List<SchemaObjectDelta>) {
    constructor(delta: SchemaObjectDelta) : this(listOf(delta))

    val deltas: List<SchemaObjectDelta> = deltas.toList()

    init {
        deferForeignKeysToTablesCreatedLater()
    }

    /**
     * Hold back every foreign key that points at a table this migration creates LATER: Weasel's
     * `deferForeignKeysToTablesCreatedLater`. Those keys are written after every delta ([writeDeferredForeignKeys]),
     * which is also what lets two tables that reference each other be created from scratch. Names match exactly.
     */
    private fun deferForeignKeysToTablesCreatedLater() {
        if (deltas.none { it is SchemaObjectDeltaWithDeferrableForeignKeys }) return
        val creations = HashMap<critterstack.weasel.DbObjectName, Int>()
        deltas.forEachIndexed { i, d -> if (d.difference == SchemaPatchDifference.CREATE) creations.putIfAbsent(d.schemaObject.identifier, i) }
        if (creations.isEmpty()) return
        deltas.forEachIndexed { i, d ->
            if (d !is SchemaObjectDeltaWithDeferrableForeignKeys) return@forEachIndexed
            for ((name, linkedTable) in d.foreignKeysToCreate) {
                val created = creations[linkedTable]
                if (created != null && created > i) d.deferForeignKey(name)
            }
        }
    }

    /** Every schema the objects live in. */
    val schemas: List<String> = this.deltas.map { it.schemaObject.identifier.schema.value }.distinct()

    /** The schemas of the objects that differ. */
    val changedSchemas: List<String> =
        this.deltas.filter { it.difference != SchemaPatchDifference.NONE }.map { it.schemaObject.identifier.schema.value }.distinct()

    /** The lowest difference of any delta: INVALID beats UPDATE beats CREATE beats NONE. */
    val difference: SchemaPatchDifference =
        this.deltas.map { it.difference }.minByOrNull { it.rank } ?: SchemaPatchDifference.NONE

    /** Write the update of every delta that differs, as [autoCreate] allows, then the deferred foreign keys. */
    fun writeAllUpdates(writer: SqlText, migrator: Migrator, autoCreate: AutoCreate) {
        assertPatchingIsValid(autoCreate)
        for (delta in deltas) migrator.writeUpdate(writer, delta)
        writeDeferredForeignKeys(writer, migrator)
    }

    /** The foreign keys held back by [SchemaObjectDeltaWithDeferrableForeignKeys] deltas: Weasel's `WriteDeferredForeignKeys`. */
    fun writeDeferredForeignKeys(writer: SqlText, migrator: Migrator) {
        for (delta in deltas) {
            if (delta is SchemaObjectDeltaWithDeferrableForeignKeys && delta.hasDeferredForeignKeys) delta.writeDeferredForeignKeys(migrator, writer)
        }
    }

    /**
     * Write the rollback of every delta, last first: Weasel's `WriteAllRollbacks`. A created object is dropped; an
     * update is rolled back by its delta; an invalid delta that rebuilt in place ([SchemaObjectDeltaWithRebuild]) is
     * rolled back by its reverse rebuild, any other is dropped and its previous shape restored.
     */
    fun writeAllRollbacks(writer: SqlText, migrator: Migrator) {
        for (delta in deltas.asReversed()) {
            when (delta.difference) {
                SchemaPatchDifference.NONE -> {}
                SchemaPatchDifference.CREATE -> delta.schemaObject.writeDropStatement(migrator, writer)
                SchemaPatchDifference.UPDATE -> delta.writeRollback(migrator, writer)
                SchemaPatchDifference.INVALID ->
                    if (delta is SchemaObjectDeltaWithRebuild && delta.canRebuildInPlace) delta.writeRollback(migrator, writer)
                    else {
                        delta.schemaObject.writeDropStatement(migrator, writer)
                        delta.writeRestorationOfPreviousState(migrator, writer)
                    }
            }
        }
    }

    /** Run [writeAllRollbacks] on [conn], as one script: Weasel's `RollbackAllAsync`. */
    fun rollbackAll(conn: Connection, migrator: Migrator) {
        val sql = SqlText().also { writeAllRollbacks(it, migrator) }.toString()
        if (sql.isBlank()) return
        conn.createStatement().use { it.execute(sql) } // sql-gate: DDL written by the schema model (SqlText)
    }

    /**
     * Refuse a migration [autoCreate] does not allow: Weasel's `AssertPatchingIsValid`. NONE refuses any difference;
     * CREATE_ONLY refuses updates and invalid deltas; CREATE_OR_UPDATE refuses invalid deltas, except one that rebuilds
     * in place ([SchemaObjectDeltaWithRebuild], weasel#538): the apply path rebuilds it rather than dropping it.
     */
    fun assertPatchingIsValid(autoCreate: AutoCreate) {
        if (difference == SchemaPatchDifference.NONE || autoCreate == AutoCreate.ALL) return
        val invalid = when (autoCreate) {
            AutoCreate.NONE -> deltas.filter { it.difference != SchemaPatchDifference.NONE }
            AutoCreate.CREATE_ONLY -> deltas.filter { it.difference == SchemaPatchDifference.UPDATE || it.difference == SchemaPatchDifference.INVALID }
            AutoCreate.CREATE_OR_UPDATE -> deltas.filter { it.difference == SchemaPatchDifference.INVALID && !(it is SchemaObjectDeltaWithRebuild && it.canRebuildInPlace) }
            AutoCreate.ALL -> emptyList()
        }
        if (invalid.isNotEmpty()) throw SchemaMigrationException(autoCreate, invalid)
    }

    companion object {
        /**
         * Read every object back in one round trip and compute its delta: Weasel's `DetermineAsync`. Each object
         * appends its catalog queries to one composite command; the result sets come back in the same order.
         */
        @JvmStatic
        fun determine(conn: Connection, vararg schemaObjects: SchemaObject): SchemaMigration = determine(conn, schemaObjects.toList())

        @JvmStatic
        fun determine(conn: Connection, schemaObjects: List<SchemaObject>): SchemaMigration {
            if (schemaObjects.isEmpty()) return SchemaMigration(emptyList())
            val builder = CommandBuilder()
            for (o in schemaObjects) {
                o.configureQueryCommand(builder)
                builder.startNewCommand()
            }
            val deltas = conn.prepareStatement(builder.compose(null)).use { ps ->
                builder.bind(ps)
                val results = IntrospectionResults(ps)
                schemaObjects.map { it.createDelta(results) }
            }
            for (d in deltas) if (d is SchemaObjectDeltaWithPostProcessing) d.postProcess(deltas)
            return SchemaMigration(deltas)
        }
    }
}

/** A migration the store may not apply: Weasel's `SchemaMigrationException`. */
class SchemaMigrationException : RuntimeException {
    constructor(message: String) : super(message)
    constructor(message: String, cause: Throwable?) : super(message, cause)
    constructor(autoCreate: AutoCreate, invalids: List<SchemaObjectDelta>) : super(
        "Cannot derive schema migrations for " + invalids.joinToString(", ") { describe(it) } + " AutoCreate." + autoCreate,
    )

    private companion object {
        fun describe(delta: SchemaObjectDelta): String {
            val reason = (delta as? SchemaObjectDeltaWithReason)?.invalidReason
            return if (delta.difference == SchemaPatchDifference.INVALID && reason != null) "$delta ($reason)" else delta.toString()
        }
    }
}

/** Where a migration reports what it does: Weasel's `IMigrationLogger`. */
interface MigrationLogger {
    /** A SQL statement about to run. */
    fun sqlExecuted(sql: String) {}

    /** A statement that failed. Throw to stop the migration (the default), return to go on. */
    fun onFailure(command: String, failure: Throwable): Unit = throw failure

    /** An object about to be dropped and recreated ([DestructiveChange.describe]), before any statement runs. */
    fun destructiveChange(description: String) {}

    /** A drop an add-only table withheld ([AddOnlyMigration.describe]), logged by a migration that runs. */
    fun withheldDrop(description: String) {}

    companion object {
        @JvmField
        val DEFAULT: MigrationLogger = object : MigrationLogger {}
    }
}
