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

    /** Every schema the objects live in. */
    val schemas: List<String> = this.deltas.map { it.schemaObject.identifier.schema.value }.distinct()

    /** The schemas of the objects that differ. */
    val changedSchemas: List<String> =
        this.deltas.filter { it.difference != SchemaPatchDifference.NONE }.map { it.schemaObject.identifier.schema.value }.distinct()

    /** The lowest difference of any delta: INVALID beats UPDATE beats CREATE beats NONE. */
    val difference: SchemaPatchDifference =
        this.deltas.map { it.difference }.minByOrNull { it.rank } ?: SchemaPatchDifference.NONE

    /** Write the update of every delta that differs, as [autoCreate] allows. */
    fun writeAllUpdates(writer: SqlText, migrator: Migrator, autoCreate: AutoCreate) {
        assertPatchingIsValid(autoCreate)
        for (delta in deltas) migrator.writeUpdate(writer, delta)
    }

    /** Write the rollback of every delta, last first. */
    fun writeAllRollbacks(writer: SqlText, migrator: Migrator) {
        for (delta in deltas.asReversed()) {
            when (delta.difference) {
                SchemaPatchDifference.NONE -> {}
                SchemaPatchDifference.CREATE -> delta.writeRollback(migrator, writer)
                SchemaPatchDifference.UPDATE -> delta.writeRollback(migrator, writer)
                SchemaPatchDifference.INVALID -> delta.writeRestorationOfPreviousState(migrator, writer)
            }
        }
    }

    /**
     * Refuse a migration [autoCreate] does not allow: Weasel's `AssertPatchingIsValid`. NONE refuses any difference;
     * CREATE_ONLY refuses updates and invalid deltas; CREATE_OR_UPDATE refuses invalid deltas.
     */
    fun assertPatchingIsValid(autoCreate: AutoCreate) {
        if (difference == SchemaPatchDifference.NONE || autoCreate == AutoCreate.ALL) return
        val invalid = when (autoCreate) {
            AutoCreate.NONE -> deltas.filter { it.difference != SchemaPatchDifference.NONE }
            AutoCreate.CREATE_ONLY -> deltas.filter { it.difference == SchemaPatchDifference.UPDATE || it.difference == SchemaPatchDifference.INVALID }
            AutoCreate.CREATE_OR_UPDATE -> deltas.filter { it.difference == SchemaPatchDifference.INVALID }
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

    /** An object about to be dropped and recreated. */
    fun destructiveChange(description: String) {}

    companion object {
        @JvmField
        val DEFAULT: MigrationLogger = object : MigrationLogger {}
    }
}
