package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.AddOnlyMigration
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaObjectDeltaWithDeferrableForeignKeys
import critterstack.weasel.schema.SchemaObjectDeltaWithPostProcessing
import critterstack.weasel.schema.SchemaObjectDeltaWithReason
import critterstack.weasel.schema.SchemaObjectDeltaNeedingTransactionBlock
import critterstack.weasel.schema.SchemaObjectDeltaWithWithheldDrops
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.partitioning.PartitionComparison
import critterstack.weasel.tables.partitioning.PartitionIntrospection
import java.util.TreeSet

/**
 * The difference between an expected [Table] and the one in the database ([actual], null when it is missing):
 * Weasel's `TableDelta`. Columns, indexes, foreign keys, check constraints, the primary key, storage parameters and
 * partitioning are compared; [writeUpdate] makes the database match and [writeRollback] undoes it.
 *
 * Every name in the DDL goes through [Identifier] (issue #1). Statements are Weasel's, lower case where Weasel writes
 * them in lower case. Open, as Weasel's is, so a custom delta (Wolverine's inbox) can wrap [writeUpdate].
 */
open class TableDelta(val expected: Table, val actual: Table?) :
    SchemaObjectDelta,
    SchemaObjectDeltaWithPostProcessing,
    SchemaObjectDeltaWithDeferrableForeignKeys,
    SchemaObjectDeltaWithReason,
    SchemaObjectDeltaWithWithheldDrops,
    SchemaObjectDeltaNeedingTransactionBlock {

    override val schemaObject: SchemaObject get() = expected

    private val withheld = ArrayList<String>()
    private val deferredForeignKeys = TreeSet(String.CASE_INSENSITIVE_ORDER)
    private var correctedForPartitionedTables = false

    /** Drops withheld because the table is add-only ([Table.addOnlyMigrations], weasel#629). */
    override val withheldDrops: List<String> get() = withheld

    /** Which change made this delta INVALID (weasel#600), for the warning and the refusal. */
    final override var invalidReason: String? = null
        private set

    var columns: ItemDelta<TableColumn> = ItemDelta.allMissing(emptyList())
        private set
    var indexes: ItemDelta<IndexDefinition> = ItemDelta.allMissing(emptyList())
        private set
    var foreignKeys: ItemDelta<ForeignKey> = ItemDelta.allMissing(emptyList())
        private set
    var checkConstraints: ItemDelta<CheckConstraint> = ItemDelta.allMissing(emptyList())
        private set

    /**
     * Storage parameters the model declares whose value in the database differs or is absent, per relation to alter:
     * the table, or each existing partition of a partitioned one (PostgreSQL refuses them on a partitioned parent).
     * A parameter in the database that the model does not declare is left alone.
     */
    var storageParameterChanges: List<StorageParameterChange> = emptyList()
        private set

    var primaryKeyDifference: SchemaPatchDifference = SchemaPatchDifference.NONE
        private set

    /** The partition half: NONE, UPDATE (partitions added in place) or REBUILD (the table is copied and recreated). */
    var partitionComparison: PartitionComparison = PartitionComparison.NONE
        private set

    /** Foreign keys of OTHER tables that reference this table and are dropped with its key or the table (PostProcess). */
    val referencingForeignKeys: MutableList<Pair<Table, ForeignKey>> = ArrayList()

    final override var difference: SchemaPatchDifference = compare()
        private set

    /** One relation's storage parameter change: (name, declared value, actual text or null). */
    class StorageParameterChange(val target: DbObjectName, val parameters: List<Triple<String, Any, String?>>)

    private val rebuildsPartitions: Boolean get() = partitionComparison.kind == PartitionComparison.Kind.REBUILD

    /**
     * A partitioning rebuild locks its table (weasel#882), and `LOCK TABLE` needs a transaction block: the migrator
     * runs a migration holding this delta with every command in `begin;` / `commit;` (Weasel's
     * `TableDelta { PartitionDelta: Rebuild }` test in `BuildMigrationCommands`).
     */
    override val needsTransactionBlock: Boolean get() = rebuildsPartitions && difference == SchemaPatchDifference.UPDATE

    // ------------------------------------------------------------------ comparison

    private fun compare(): SchemaPatchDifference {
        val actual = this.actual
        if (actual == null) {
            // Every item delta still exists, all missing: hasChanges() must not throw for a missing table (weasel#658)
            withheld.clear()
            columns = ItemDelta.allMissing(expected.columns)
            indexes = ItemDelta.allMissing(expectedIndexes())
            foreignKeys = ItemDelta.allMissing(expected.foreignKeys)
            checkConstraints = ItemDelta.allMissing(expected.checkConstraints)
            storageParameterChanges = emptyList()
            return SchemaPatchDifference.CREATE
        }

        withheld.clear()
        val detectDrift = expected.detectColumnDrift
        columns = ItemDelta(expected.columns, droppable(expected.columns, actual.columns, "column") { it.name }, { it.name }) { e, a ->
            e.matchesForDelta(a, detectDrift)
        }

        val expectedIndexes = expectedIndexes()
        val actualIndexes = actual.indexes.filterIsInstance<IndexDefinition>().filter { !expected.hasIgnoredIndex(it.name.value) }
        indexes = ItemDelta(expectedIndexes, droppable(expectedIndexes, actualIndexes, "index") { it.name.value }, { it.name.value }) { e, a ->
            // An index PostgreSQL holds as invalid (a failed concurrent build) is rebuilt (weasel#503)
            a.name.value !in actual.invalidIndexNames && e.matches(a, expected)
        }

        foreignKeys = ItemDelta(expected.foreignKeys, droppable(expected.foreignKeys, actual.foreignKeys, "foreign key") { it.name.value }, { it.name.value })

        // Only the checks the model declares take part: an unknown actual check is never an extra to drop
        val relevantChecks = actual.checkConstraints.filter { a -> expected.checkConstraints.any { it.name.value.equals(a.name.value, ignoreCase = true) } }
        checkConstraints = ItemDelta(expected.checkConstraints, relevantChecks, { it.name.value }) { e, a -> e.matches(a) }

        primaryKeyDifference = comparePrimaryKeys(expected, actual)
        storageParameterChanges = compareStorageParameters(expected, actual)
        partitionComparison = when {
            expected.partitioning == null && actual.partitioning == null -> PartitionComparison.NONE
            (expected.partitioning == null) != (actual.partitioning == null) -> PartitionComparison(PartitionComparison.Kind.REBUILD)
            else -> PartitionIntrospection.compare(expected, actual)
        }

        return determinePatchDifference()
    }

    private fun expectedIndexes(): List<IndexDefinition> =
        expected.indexes.filterIsInstance<IndexDefinition>().filter { !expected.hasIgnoredIndex(it.name.value) }

    /** On an add-only table, only the actual items the model declares may become extras (weasel#629). */
    private fun <T> droppable(expectedItems: List<T>, actualItems: List<T>, kind: String, nameOf: (T) -> String): List<T> =
        if (expected.addOnlyMigrations) AddOnlyMigration.declaredOnly(expectedItems, actualItems, kind, withheld, nameOf) else actualItems

    private fun comparePrimaryKeys(expected: Table, actual: Table): SchemaPatchDifference {
        val expectedName = expected.primaryKeyName
        val actualName = actual.primaryKeyName
        return when {
            expectedName.isEmpty() -> if (actualName.isNotEmpty()) SchemaPatchDifference.UPDATE else SchemaPatchDifference.NONE
            actualName.isEmpty() -> SchemaPatchDifference.CREATE
            // Case-insensitive, and clipped as PostgreSQL clips: "pkey_TestRecords_id" is stored folded (weasel#224)
            !actualName.equals(expectedName, ignoreCase = true) && !clip(actualName).equals(clip(expectedName), ignoreCase = true) ->
                SchemaPatchDifference.UPDATE
            !sameNames(expected.primaryKeyColumns, actual.primaryKeyColumns) &&
                !sameNames(expected.primaryKeyColumns.map(::clip), actual.primaryKeyColumns.map(::clip)) -> SchemaPatchDifference.UPDATE
            else -> SchemaPatchDifference.NONE
        }
    }

    private fun clip(name: String): String = if (name.isEmpty()) name else Identifier.ofTruncated(name).value

    private fun sameNames(a: List<String>, b: List<String>): Boolean =
        a.size == b.size && a.indices.all { a[it].equals(b[it], ignoreCase = true) }

    private fun compareStorageParameters(expected: Table, actual: Table): List<StorageParameterChange> {
        if (expected.storageParameters.isEmpty()) return emptyList()
        val declared = expected.storageParameters.declared(expected.identifier.toString())

        // A partitioning mismatch is rebuilt, and the rebuild creates everything with the declared parameters
        if ((expected.partitioning == null) != (actual.partitioning == null)) return emptyList()

        val targets: List<Pair<DbObjectName, StorageParameters>> =
            if (actual.partitioning == null) listOf(actual.identifier to actual.storageParameters)
            else actual.partitionStorageParameters.map { it.key to it.value }

        val changes = ArrayList<StorageParameterChange>()
        for ((target, existing) in targets) {
            val different = declared.map { (name, value) -> Triple(name, value, existing[name]?.toString()) }
                .filter { (_, value, actualValue) -> actualValue == null || !StorageParameters.storageValuesEqual(StorageParameters.comparisonText(value), actualValue) }
            if (different.isNotEmpty()) changes += StorageParameterChange(target, different)
        }
        return changes
    }

    private fun determinePatchDifference(): SchemaPatchDifference {
        invalidReason = null
        if (!hasChanges()) return SchemaPatchDifference.NONE

        val unalterable = columns.different.filter { !it.expected.canAlter(it.actual) }
        if (unalterable.isNotEmpty()) {
            invalidReason = unalterable.joinToString(" and ") { "column '${it.expected.name}'" } + " cannot be altered in place" // sql-gate: a message, not SQL
            return SchemaPatchDifference.INVALID
        }

        val unaddable = columns.missing.filter { !it.canAdd() }
        if (unaddable.isNotEmpty()) {
            invalidReason = unaddable.joinToString(" and ") { "column '${it.name}'" } + " cannot be added to an existing table" // sql-gate: a message, not SQL
            return SchemaPatchDifference.INVALID
        }

        val differences = listOf(
            columns.difference() to "a column change cannot be applied incrementally",
            foreignKeys.difference() to "a foreign key change cannot be applied incrementally",
            indexes.difference() to "an index change cannot be applied incrementally",
            checkConstraints.difference() to "a check constraint change cannot be applied incrementally",
            // ALTER TABLE … SET (…) applies in place on any table: never invalid
            (if (storageParameterChanges.isNotEmpty()) SchemaPatchDifference.UPDATE else SchemaPatchDifference.NONE) to
                "a storage parameter change is applied in place and is never invalid",
            // A key added to an existing table is an update of the table; CREATE means the table is missing (weasel#707)
            (if (primaryKeyDifference == SchemaPatchDifference.CREATE) SchemaPatchDifference.UPDATE else primaryKeyDifference) to
                "the primary key cannot be changed in place",
            (if (partitionComparison.kind == PartitionComparison.Kind.NONE) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE) to
                "the table's partitioning cannot be changed in place",
        )
        val worst = differences.minBy { it.first.rank }
        if (worst.first == SchemaPatchDifference.INVALID) invalidReason = worst.second
        return worst.first
    }

    /** Whether anything differs. A missing table always does, whatever it declares. */
    fun hasChanges(): Boolean {
        if (actual == null) return true
        return columns.hasChanges() || indexes.hasChanges() || foreignKeys.hasChanges() || checkConstraints.hasChanges() ||
            storageParameterChanges.isNotEmpty() || primaryKeyDifference != SchemaPatchDifference.NONE ||
            partitionComparison.kind != PartitionComparison.Kind.NONE
    }

    // ------------------------------------------------------------------ deferred foreign keys

    override val hasDeferredForeignKeys: Boolean get() = deferredForeignKeys.isNotEmpty()

    override fun deferForeignKey(name: String) {
        deferredForeignKeys += name
    }

    /** The keys this delta writes: every key of a created or rebuilt table, the missing ones of an updated table. */
    override val foreignKeysToCreate: List<Pair<String, DbObjectName>>
        get() = foreignKeysThisDeltaCreates().mapNotNull { fk -> fk.linkedTable?.let { fk.name.value to it } }

    private fun foreignKeysThisDeltaCreates(): List<ForeignKey> = when (difference) {
        SchemaPatchDifference.CREATE, SchemaPatchDifference.INVALID -> expected.foreignKeys
        SchemaPatchDifference.UPDATE -> foreignKeys.missing
        SchemaPatchDifference.NONE -> emptyList()
    }

    override fun writeCreateWithoutDeferredForeignKeys(migrator: Migrator, writer: SqlText) =
        expected.writeCreateStatement(migrator, writer, deferredForeignKeys, true)

    override fun writeDeferredForeignKeys(migrator: Migrator, writer: SqlText) {
        for (fk in expected.foreignKeys) if (fk.name.value in deferredForeignKeys) fk.writeAddStatement(expected, writer)
    }

    // ------------------------------------------------------------------ update

    override fun writeUpdate(migrator: Migrator, writer: SqlText) {
        check(difference != SchemaPatchDifference.INVALID) { "TableDelta for ${expected.identifier} is invalid" }
        if (difference == SchemaPatchDifference.CREATE) {
            expected.writeCreateStatement(migrator, writer)
            return
        }
        if (rebuildsPartitions) {
            writePartitionRebuild(migrator, writer)
            return
        }

        for (extra in indexes.extras) extra.writeDropStatement(expected, writer)
        for (change in indexes.different) change.actual.writeDropStatement(expected, writer)

        // A changed generation expression drops and re-adds the column, and PostgreSQL silently drops every index and
        // constraint on it; the matched ones have to be put back (weasel#638)
        val recreatedIndexes = matchedIndexesOnRegeneratedColumns()
        val recreatedForeignKeys = matchedForeignKeysOnRegeneratedColumns()
        for (index in recreatedIndexes) index.writeDropStatement(expected, writer)
        for (fk in recreatedForeignKeys) fk.writeDropStatement(expected, writer)

        writeMissingAndDifferentColumns(writer)
        writeForeignKeyUpdates(writer)
        writeCheckConstraintUpdates(writer)
        writeStorageParameterUpdates(writer)

        // This table exists, so every index written here is built against rows: the migrator can ask for them all to
        // be built concurrently (Weasel's `BuildIndexesConcurrentlyOnAlter`); creating a table never does
        val concurrently = migrator is critterstack.weasel.schema.PostgresqlMigrator && migrator.buildIndexesConcurrentlyOnAlter
        for (index in indexes.missing) writer.appendFragment(index.buildCreateSql(expected, concurrently || index.isConcurrent)).appendLine()
        for (change in indexes.different) writer.appendFragment(change.expected.buildCreateSql(expected, concurrently || change.expected.isConcurrent)).appendLine()

        for (fk in recreatedForeignKeys) fk.writeAddStatement(expected, writer)
        for (index in recreatedIndexes) writer.appendFragment(index.buildCreateSql(expected, index.isConcurrent)).appendLine()

        // Primary key changes before extra columns are dropped
        writePrimaryKeyChanges(writer)

        for (column in columns.extras) writer.appendFragment(column.dropColumnSql(expected)).appendLine()

        if (partitionComparison.kind == PartitionComparison.Kind.UPDATE) {
            writer.appendLine()
            partitionComparison.writeUpdate(writer, expected)
        }
    }

    /**
     * A change of partitioning cannot be made in place: the table is copied aside, dropped, created from the model
     * and filled again (weasel#871), under `ACCESS EXCLUSIVE` so a concurrent insert is not lost with the old table
     * (weasel#882). Only column changes are made against the old table first. `LOCK TABLE` needs a transaction: when
     * [writer] already runs in one ([SqlText.runsInOneTransaction]: a migration command the migrator wrapped in
     * `begin;` / `commit;` because of [needsTransactionBlock], or the `DO` block of a transactional script) the
     * rebuild opens none; otherwise it writes its own `begin;` / `commit;` (Weasel's `RunsInOneTransaction`).
     */
    private fun writePartitionRebuild(migrator: Migrator, writer: SqlText) {
        val ownTransaction = !writer.runsInOneTransaction
        if (ownTransaction) writer.append("begin;").appendLine()
        writer.append("lock table ").appendIdentifier(expected.identifier).append(" in access exclusive mode;").appendLine()

        writeMissingAndDifferentColumns(writer)

        // Extra columns are not dropped first: the copy back selects only the expected columns, and an extra one may
        // be the partition column, which PostgreSQL will not drop from a partitioned table
        val temp = DbObjectName(expected.identifier.schema, Identifier.ofTruncated(expected.identifier.name.value + "_temp"))
        writer.append("create table ").appendIdentifier(temp).append(" as select * from ").appendIdentifier(expected.identifier).append(";").appendLine()
        writer.append("drop table ").appendIdentifier(expected.identifier).append(" cascade;").appendLine()

        // No concurrent index build: the table is empty, and the rebuild runs in a transaction
        expected.writeCreateStatement(migrator, writer, deferredForeignKeys, false)
        writer.appendLine()

        writer.append("insert into ").appendIdentifier(expected.identifier).append("(")
        writeColumnList(writer)
        writer.append(") select ")
        writeColumnList(writer)
        writer.append(" from ").appendIdentifier(temp).append(";").appendLine()
        writer.append("drop table ").appendIdentifier(temp).append(" cascade;").appendLine()

        // The drop cascaded to the foreign keys of other tables that reference this one
        for ((owner, fk) in referencingForeignKeys) fk.writeAddStatement(owner, writer)

        if (ownTransaction) writer.append("commit;").appendLine()
    }

    private fun writeColumnList(writer: SqlText) {
        expected.columns.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(c.identifier) }
    }

    private fun writeMissingAndDifferentColumns(writer: SqlText) {
        for (column in columns.missing) writer.appendFragment(column.addColumnSql(expected)).appendLine()
        for (change in columns.different) {
            when {
                // A generation expression cannot be altered; the data is derived, so drop and re-add is lossless
                change.expected.computedDefinitionChanged(change.actual) -> {
                    writer.appendFragment(change.expected.dropColumnSql(expected)).appendLine()
                    writer.appendFragment(change.expected.addColumnSql(expected)).appendLine()
                }
                // Same name and type: the difference is default or nullability drift
                change.expected == change.actual -> change.expected.writeDriftCorrections(expected, change.actual, writer)
                else -> writer.appendFragment(change.expected.alterColumnTypeSql(expected, change.actual)).appendLine()
            }
        }
    }

    private fun writePrimaryKeyChanges(writer: SqlText) {
        val actual = this.actual ?: return
        when (primaryKeyDifference) {
            SchemaPatchDifference.INVALID, SchemaPatchDifference.UPDATE -> {
                if (sameNames(expected.primaryKeyColumns, actual.primaryKeyColumns)) {
                    // Only the constraint's name changed
                    writer.append("alter table ").appendIdentifier(expected.identifier).append(" rename constraint ")
                        .appendIdentifier(Identifier.of(actual.primaryKeyName)).append(" to ")
                        .appendIdentifier(Identifier.of(expected.primaryKeyName)).append(";").appendLine()
                    return
                }
                // CASCADE drops the keys of other tables that reference this one: they are put back below
                writer.append("alter table ").appendIdentifier(expected.identifier).append(" drop constraint ")
                    .appendIdentifier(Identifier.of(actual.primaryKeyName)).append(" CASCADE;").appendLine()
                // A table that no longer declares a key only loses the old one (weasel#707)
                if (expected.primaryKeyColumns.isNotEmpty()) writeAddPrimaryKey(writer, expected)
                for ((owner, fk) in referencingForeignKeys) fk.writeAddStatement(owner, writer)
            }
            SchemaPatchDifference.CREATE -> writeAddPrimaryKey(writer, expected)
            SchemaPatchDifference.NONE -> {}
        }
    }

    private fun writeAddPrimaryKey(writer: SqlText, table: Table) {
        writer.append("alter table ").appendIdentifier(expected.identifier).append(" add ").appendFragment(table.primaryKeyDeclaration()).append(";").appendLine()
    }

    private fun regeneratedColumnNames(): Set<String> =
        columns.different.filter { it.expected.computedDefinitionChanged(it.actual) }.mapTo(TreeSet(String.CASE_INSENSITIVE_ORDER)) { it.expected.name }

    private fun matchedIndexesOnRegeneratedColumns(): List<IndexDefinition> {
        val regenerated = regeneratedColumnNames()
        if (regenerated.isEmpty()) return emptyList()
        return indexes.matched.filter { index -> index.columns.any { IndexDefinition.unquote(it) in regenerated } }
    }

    private fun matchedForeignKeysOnRegeneratedColumns(): List<ForeignKey> {
        val regenerated = regeneratedColumnNames()
        if (regenerated.isEmpty()) return emptyList()
        return foreignKeys.matched.filter { fk -> fk.columnNames.any { IndexDefinition.unquote(it) in regenerated } }
    }

    private fun writeForeignKeyUpdates(writer: SqlText) {
        for (fk in foreignKeys.missing) if (fk.name.value !in deferredForeignKeys) fk.writeAddStatement(expected, writer)
        for (fk in foreignKeys.extras) fk.writeDropStatement(expected, writer)
        for (change in foreignKeys.different) {
            change.actual.writeDropStatement(expected, writer)
            // A deferred one goes back at the end of the migration, with the other deferred keys
            if (change.expected.name.value !in deferredForeignKeys) change.expected.writeAddStatement(expected, writer)
        }
    }

    private fun writeCheckConstraintUpdates(writer: SqlText) {
        for (check in checkConstraints.missing) writeAddCheck(writer, check)
        for (change in checkConstraints.different) {
            writeDropCheck(writer, change.actual, false)
            writeAddCheck(writer, change.expected)
        }
    }

    private fun writeAddCheck(writer: SqlText, check: CheckConstraint) {
        writer.append("alter table ").appendIdentifier(expected.identifier).append(" add ").appendFragment(check.declaration()).append(";").appendLine()
    }

    private fun writeDropCheck(writer: SqlText, check: CheckConstraint, ifExists: Boolean) {
        writer.append("alter table ").appendIdentifier(expected.identifier)
        if (ifExists) writer.append(" drop constraint if exists ") else writer.append(" drop constraint ")
        writer.appendIdentifier(check.name).append(";").appendLine()
    }

    private fun writeStorageParameterUpdates(writer: SqlText) {
        for (change in storageParameterChanges) {
            StorageParameters.writeAlterSet(writer, change.target, change.parameters.map { it.first to it.second })
        }
    }

    // ------------------------------------------------------------------ rollback

    override fun writeRollback(migrator: Migrator, writer: SqlText) {
        val actual = this.actual
        if (actual == null) {
            expected.writeDropStatement(migrator, writer)
            return
        }

        for (change in storageParameterChanges) {
            val restore = change.parameters.filter { it.third != null }
            if (restore.isNotEmpty()) StorageParameters.writeAlterSet(writer, change.target, restore.map { it.first to (it.third as Any) })
            val reset = change.parameters.filter { it.third == null }.map { it.first }
            if (reset.isNotEmpty()) StorageParameters.writeAlterReset(writer, change.target, reset)
        }

        for (fk in foreignKeys.missing) fk.writeDropStatement(expected, writer)
        for (change in foreignKeys.different) change.expected.writeDropStatement(expected, writer)

        // Drop what was added, restore what was replaced
        for (check in checkConstraints.missing) writeDropCheck(writer, check, true)
        for (change in checkConstraints.different) {
            writeDropCheck(writer, change.expected, true)
            writeAddCheck(writer, change.actual)
        }

        for (column in columns.extras) writer.appendFragment(column.addColumnSql(expected)).appendLine()
        for (change in columns.different) {
            when {
                change.expected.computedDefinitionChanged(change.actual) -> {
                    writer.appendFragment(change.expected.dropColumnSql(expected)).appendLine()
                    writer.appendFragment(change.actual.addColumnSql(expected)).appendLine()
                }
                change.expected == change.actual -> change.actual.writeDriftCorrections(expected, change.expected, writer)
                else -> writer.appendFragment(change.actual.alterColumnTypeSql(actual, change.expected)).appendLine()
            }
        }

        for (change in foreignKeys.different) change.actual.writeAddStatement(expected, writer)

        for (index in indexes.missing) index.writeDropStatement(expected, writer)
        for (extra in indexes.extras) writer.appendFragment(extra.toCreateSql(actual)).appendLine()
        for (change in indexes.different) {
            change.expected.writeDropStatement(actual, writer)
            writer.appendFragment(change.actual.toCreateSql(actual)).appendLine()
        }

        for (column in columns.missing) writer.appendFragment(column.dropColumnSql(expected)).appendLine()

        for (fk in foreignKeys.extras) fk.writeAddStatement(expected, writer)

        when (primaryKeyDifference) {
            SchemaPatchDifference.INVALID, SchemaPatchDifference.UPDATE -> {
                // Rolling back a removed primary key: there is no expected one to drop (weasel#707)
                if (expected.primaryKeyColumns.isNotEmpty()) writeDropPrimaryKey(writer)
                writer.append("alter table ").appendIdentifier(expected.identifier).append(" add ").appendFragment(actual.primaryKeyDeclaration()).append(";").appendLine()
            }
            SchemaPatchDifference.CREATE -> writeDropPrimaryKey(writer)
            SchemaPatchDifference.NONE -> {}
        }

        if (partitionComparison.kind == PartitionComparison.Kind.UPDATE) partitionComparison.writeRollback(writer, expected)
    }

    private fun writeDropPrimaryKey(writer: SqlText) {
        writer.append("alter table ").appendIdentifier(expected.identifier).append(" drop constraint if exists ")
            .appendIdentifier(Identifier.of(expected.primaryKeyName)).append(";").appendLine()
    }

    /** The table as it was: Weasel's `SchemaObjectDelta<T>.WriteRestorationOfPreviousState`. */
    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {
        actual?.writeCreateStatement(migrator, writer)
    }

    // ------------------------------------------------------------------ post processing

    /**
     * Look across the migration once every delta is known: Weasel's `PostProcess`. Foreign keys to partitioned tables
     * are read against the other tables. When this table's primary key changes, or its partitioning is rebuilt, the
     * keys of other tables that reference it are dropped by CASCADE: they are put back by this delta, unless the
     * other table's own delta writes them, in which case a key that delta writes before this one rebuilt the primary
     * key waits until the end of the migration (weasel#883).
     */
    override fun postProcess(allDeltas: List<SchemaObjectDelta>) {
        correctForeignKeysToPartitionedTables(allDeltas)
        referencingForeignKeys.clear()

        val keyChanges = (primaryKeyDifference == SchemaPatchDifference.INVALID || primaryKeyDifference == SchemaPatchDifference.UPDATE) &&
            expected.primaryKeyColumns.isNotEmpty()
        if (!keyChanges && !rebuildsPartitions) return

        val position = allDeltas.indexOf(this)
        for (other in allDeltas.filterIsInstance<TableDelta>()) {
            if (other === this) continue
            // The other delta's foreign keys have to be final before they are sorted
            other.correctForeignKeysToPartitionedTables(allDeltas)
            for (fk in other.expected.foreignKeys) {
                if (fk.linkedTable != expected.identifier) continue
                if (!other.writesForeignKey(fk)) {
                    referencingForeignKeys += other.expected to fk
                    continue
                }
                // Left to the other delta, after any column it needs; if that delta comes first, the key waits for
                // the primary key this delta has not built yet
                if (allDeltas.indexOf(other) < position) other.deferForeignKey(fk.name.value)
            }
        }
    }

    private fun correctForeignKeysToPartitionedTables(allDeltas: List<SchemaObjectDelta>) {
        if (correctedForPartitionedTables) return
        correctedForPartitionedTables = true
        val actual = this.actual ?: return
        if (actual.partitioning == null) return
        val others = allDeltas.filterIsInstance<TableDelta>().mapNotNull { it.actual }.filter { it.partitioning != null }
        actual.readOtherTables(others)
        difference = compare()
    }

    /** Does this delta add [fk] itself? When it creates or rebuilds the table, or the key is missing or different. */
    private fun writesForeignKey(fk: ForeignKey): Boolean {
        if (difference != SchemaPatchDifference.NONE && difference != SchemaPatchDifference.UPDATE) return true
        if (rebuildsPartitions) return true
        return foreignKeys.missing.any { it.name.value.equals(fk.name.value, ignoreCase = true) } ||
            foreignKeys.different.any { it.expected.name.value.equals(fk.name.value, ignoreCase = true) }
    }

    override fun toString(): String = "TableDelta for ${expected.identifier}"
}
