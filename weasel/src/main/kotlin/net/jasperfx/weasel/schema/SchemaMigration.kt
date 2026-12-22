package net.jasperfx.weasel.schema

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.SqlText
import java.io.PrintStream
import java.sql.Connection
import java.util.concurrent.ThreadLocalRandom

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
        val creations = HashMap<net.jasperfx.weasel.DbObjectName, Int>()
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

    /**
     * The schemas of every name the objects own, `public` left out: Weasel's `Schemas`. The migrator creates these
     * before it applies anything.
     */
    val schemas: List<String> = schemasOf(this.deltas)

    /** The schemas of the objects that differ, `public` left out (weasel#706): Weasel's `ChangedSchemas`. */
    val changedSchemas: List<String> = schemasOf(this.deltas.filter { it.difference != SchemaPatchDifference.NONE })

    /** The lowest difference of any delta: INVALID beats UPDATE beats CREATE beats NONE. */
    val difference: SchemaPatchDifference =
        this.deltas.map { it.difference }.minByOrNull { it.rank } ?: SchemaPatchDifference.NONE

    /**
     * Write the update of every delta that differs, as [autoCreate] allows, then the foreign keys held back to the end
     * ([writeDeferredForeignKeys]): Weasel's `WriteAllUpdates`.
     */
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
     * Write what undoes this migration once applied, in [Migrator.orderRollbacks]'s order: Weasel's
     * `WriteAllRollbacks`. A created object is dropped; an update is rolled back by its delta; an invalid delta that
     * rebuilt in place ([SchemaObjectDeltaWithRebuild]) is rolled back by its reverse rebuild (weasel#477), any other
     * is dropped and its previous state restored.
     */
    fun writeAllRollbacks(writer: SqlText, migrator: Migrator) {
        for (delta in migrator.orderRollbacks(deltas)) {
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

    /** Run the rollback of this migration on [conn], as [Migrator.executeRollback] runs it: Weasel's `RollbackAllAsync`. */
    fun rollbackAll(conn: Connection, migrator: Migrator) {
        val writer = SqlText()
        writeAllRollbacks(writer, migrator)
        migrator.executeRollback(this, conn, writer.toString())
    }

    /**
     * Refuse a migration [autoCreate] does not allow: Weasel's `AssertPatchingIsValid`. Under anything but ALL an
     * invalid delta is refused, unless it rebuilds in place ([SchemaObjectDeltaWithRebuild], weasel#538): the apply
     * path rebuilds it rather than dropping it. CREATE_ONLY also refuses updates (a rebuild among them). NONE refuses
     * nothing else: nothing is ever applied under it.
     */
    fun assertPatchingIsValid(autoCreate: AutoCreate) {
        if (autoCreate == AutoCreate.ALL || difference == SchemaPatchDifference.NONE) return

        if (difference == SchemaPatchDifference.INVALID) {
            val invalids = deltas.filter { it.difference == SchemaPatchDifference.INVALID && !(it is SchemaObjectDeltaWithRebuild && it.canRebuildInPlace) }
            if (invalids.isNotEmpty()) throw SchemaMigrationException(autoCreate, invalids)
        }

        if (autoCreate == AutoCreate.CREATE_ONLY && difference != SchemaPatchDifference.CREATE) {
            throw SchemaMigrationException(autoCreate, deltas.filter { it.difference.rank < SchemaPatchDifference.CREATE.rank })
        }
    }

    companion object {
        /** The budget for a migrator that reports none: Weasel's `DefaultParameterBudget` (SQL Server's 2100, less headroom). */
        const val DEFAULT_PARAMETER_BUDGET: Int = 2000

        /** Attempts of an introspection read, the first included: Weasel's `MaxIntrospectionAttempts`. */
        private const val MAX_INTROSPECTION_ATTEMPTS = 3

        /**
         * Read every object back in one round trip and compute its delta: Weasel's `DetermineAsync` without a migrator.
         * Each object appends its catalog queries to one composite command; the result sets come back in order.
         */
        @JvmStatic
        fun determine(conn: Connection, vararg schemaObjects: SchemaObject): SchemaMigration = determine(conn, schemaObjects.toList())

        @JvmStatic
        fun determine(conn: Connection, schemaObjects: List<SchemaObject>): SchemaMigration {
            if (schemaObjects.isEmpty()) return SchemaMigration(emptyList())
            val builder = CommandBuilder()
            configureBatch(builder, schemaObjects)
            val deltas = ArrayList<SchemaObjectDelta>(schemaObjects.size)
            executeBatch(conn, builder, schemaObjects, deltas)
            postProcess(deltas)
            return SchemaMigration(deltas)
        }

        /**
         * Batch the introspection so that no command binds more than [parameterBudget] parameters: Weasel's
         * `DetermineAsync(conn, ct, parameterBudget, …)`. Every object renders once; only a set too large for one
         * command renders a second time, batch by batch (weasel#557).
         */
        @JvmStatic
        fun determine(conn: Connection, parameterBudget: Int, schemaObjects: List<SchemaObject>): SchemaMigration =
            determineBatched(conn, parameterBudget, schemaObjects)

        /**
         * The migration path: [migrator]'s parameter budget, and a re-read from scratch while
         * [Migrator.isConcurrentIntrospectionFailure] says the catalog changed under the read (weasel#723). Weasel's
         * `DetermineAsync(conn, migrator, …)`.
         */
        @JvmStatic
        fun determine(conn: Connection, migrator: Migrator, schemaObjects: List<SchemaObject>): SchemaMigration {
            var attempt = 1
            while (true) {
                try {
                    return determineBatched(conn, migrator.maxParametersPerCommand, schemaObjects)
                } catch (e: Exception) {
                    if (attempt >= MAX_INTROSPECTION_ATTEMPTS || !migrator.isConcurrentIntrospectionFailure(e)) throw e
                    Thread.sleep(25L * attempt + ThreadLocalRandom.current().nextLong(50L * attempt))
                    attempt++
                }
            }
        }

        @JvmStatic
        fun determine(conn: Connection, migrator: Migrator, vararg schemaObjects: SchemaObject): SchemaMigration =
            determine(conn, migrator, schemaObjects.toList())

        private fun determineBatched(conn: Connection, parameterBudget: Int, schemaObjects: List<SchemaObject>): SchemaMigration {
            if (schemaObjects.isEmpty()) return SchemaMigration(emptyList())
            val budget = if (parameterBudget > 0) parameterBudget else DEFAULT_PARAMETER_BUDGET
            val deltas = ArrayList<SchemaObjectDelta>(schemaObjects.size)

            val builder = CommandBuilder()
            val costs = configureBatch(builder, schemaObjects)
            if (costs.sum() <= budget) {
                executeBatch(conn, builder, schemaObjects, deltas)
            } else {
                for (batch in batchByParameterBudget(schemaObjects, costs, budget)) {
                    val next = CommandBuilder()
                    configureBatch(next, batch)
                    executeBatch(conn, next, batch, deltas)
                }
            }

            postProcess(deltas)
            return SchemaMigration(deltas)
        }

        /** Render each object's queries, each closed with [CommandBuilder.startNewCommand]; what each one bound, by position. */
        private fun configureBatch(builder: CommandBuilder, schemaObjects: List<SchemaObject>): IntArray {
            val costs = IntArray(schemaObjects.size)
            var bound = 0
            for ((i, o) in schemaObjects.withIndex()) {
                o.configureQueryCommand(builder)
                builder.startNewCommand()
                costs[i] = builder.totalParameterCount - bound
                bound = builder.totalParameterCount
            }
            return costs
        }

        private fun executeBatch(conn: Connection, builder: CommandBuilder, schemaObjects: List<SchemaObject>, deltas: MutableList<SchemaObjectDelta>) {
            conn.prepareStatement(builder.compose(null)).use { ps ->
                builder.bind(ps)
                val results = IntrospectionResults(ps)
                for (o in schemaObjects) deltas += o.createDelta(results)
            }
        }

        private fun postProcess(deltas: List<SchemaObjectDelta>) {
            for (d in deltas.toList()) if (d is SchemaObjectDeltaWithPostProcessing) d.postProcess(deltas)
        }

        /**
         * Group [schemaObjects] into batches whose combined cost stays within [parameterBudget], in order: Weasel's
         * `BatchByParameterBudget`. An object costing more than the whole budget goes in a batch of its own; a budget of
         * 0 or less means [DEFAULT_PARAMETER_BUDGET].
         */
        @JvmStatic
        fun batchByParameterBudget(schemaObjects: List<SchemaObject>, parameterCost: (SchemaObject) -> Int, parameterBudget: Int): List<List<SchemaObject>> =
            batchByParameterBudget(schemaObjects, IntArray(schemaObjects.size) { parameterCost(schemaObjects[it]) }, parameterBudget)

        /** [batchByParameterBudget] with each object's cost by position. */
        @JvmStatic
        fun batchByParameterBudget(schemaObjects: List<SchemaObject>, parameterCosts: IntArray, parameterBudget: Int): List<List<SchemaObject>> {
            val budget = if (parameterBudget > 0) parameterBudget else DEFAULT_PARAMETER_BUDGET
            val batches = ArrayList<List<SchemaObject>>()
            var current = ArrayList<SchemaObject>()
            var used = 0
            for ((i, o) in schemaObjects.withIndex()) {
                val cost = parameterCosts[i]
                if (current.isNotEmpty() && used + cost > budget) {
                    batches += current
                    current = ArrayList()
                    used = 0
                }
                current += o
                used += cost
            }
            if (current.isNotEmpty()) batches += current
            return batches
        }

        /** `update.sql` → `update.drop.sql`, in the same folder: Weasel's `ToDropFileName`. */
        @JvmStatic
        fun toDropFileName(updateFile: String): String {
            val separator = maxOf(updateFile.lastIndexOf('/'), updateFile.lastIndexOf('\\'))
            val folder = if (separator >= 0) updateFile.substring(0, separator + 1) else ""
            val fileName = updateFile.substring(separator + 1)
            val dot = fileName.lastIndexOf('.')
            val raw = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            return "$folder$raw.drop$ext"
        }

        private fun schemasOf(deltas: List<SchemaObjectDelta>): List<String> =
            deltas.flatMap { it.schemaObject.allNames() }.map { it.schema.value }.filter { it != "public" }.distinct()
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
    /** A SQL statement about to run: Weasel's `SchemaChange`. */
    fun sqlExecuted(sql: String) {}

    /** A statement that failed. Throw to stop the migration (the default), return to go on. */
    fun onFailure(command: String, failure: Throwable): Unit = throw failure

    /** An object about to be dropped and recreated ([DestructiveChange.describe]), before any statement runs. */
    fun destructiveChange(description: String) {}

    /** A drop an add-only table withheld ([AddOnlyMigration.describe]), logged by a migration that runs. */
    fun withheldDrop(description: String) {}

    companion object {
        /** Says nothing and rethrows every failure. */
        @JvmField
        val DEFAULT: MigrationLogger = object : MigrationLogger {}

        /** Weasel's `DefaultMigrationLogger(TextWriter)`: every statement and destructive change written to [out]. */
        @JvmStatic
        fun writingTo(out: PrintStream): MigrationLogger = object : MigrationLogger {
            override fun sqlExecuted(sql: String) = out.println(sql)
            override fun destructiveChange(description: String) = out.println(description)
        }
    }
}
