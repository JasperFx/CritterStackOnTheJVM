package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import java.lang.System.Logger
import java.lang.System.Logger.Level
import java.sql.Connection
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tenant list partitions driven by a registry table: Weasel's `ManagedListPartitions`. Attach it with
 * `table.partitionByList("tenant_id").usePartitionManager(manager)`; the table's DDL then carries one partition per
 * suffix, holding every value registered under it.
 *
 * The registry ([table]: `partition_value` primary key, `partition_suffix`) maps each value to its suffix; several
 * values may share one suffix ("bucketing", weasel#391), and then share one partition. The published map is an
 * immutable snapshot swapped copy-on-write (weasel#583). Against a database ([PartitionedDatabase]):
 * [initialize] loads the registry, [resetValues] replaces it, [addPartitionToAllTables] registers values and
 * creates or widens their partitions on every managed table, and [dropPartitionFromAllTables] /
 * [dropPartitionFromAllTablesForValue] remove them, a bucket member at a time when the bucket is shared.
 *
 * Every value and suffix is untrusted, a tenant id read back from the database: values are bound as parameters or
 * written as escaped literals in partition bounds, and partition names go through [Identifier].
 */
class ManagedListPartitions(val identifier: String, tableName: DbObjectName) : ListPartitionManager {
    /** The registry table. */
    val table: Table = Table(tableName).apply {
        addColumn("partition_value", "varchar").asPrimaryKey().notNull()
        // null: the value lower-cased is the suffix
        addColumn("partition_suffix", "varchar")
    }

    /** The schema objects this feature owns. */
    fun schemaObjects(): List<SchemaObject> = listOf(table)

    // Never mutated once published: readers that captured a snapshot keep enumerating a complete map (weasel#583)
    @Volatile
    private var snapshot: Map<String, String> = emptyMap()
    private val lock = Any()

    @Volatile
    private var hasInitialized = false
    private val initializing = ReentrantLock()

    /** The registered `value → suffix` pairs: an immutable snapshot. Weasel's `Partitions`. */
    val values: Map<String, String> get() = snapshot

    /**
     * Replace the registered pairs in memory, as [initialize] does with the rows it read: a null suffix means the
     * value itself, and suffixes are lower-cased. Published in one assignment, so no reader sees it half-loaded.
     */
    fun publishValues(values: Map<String, String?>) {
        val map = LinkedHashMap<String, String>(values.size)
        for ((value, suffix) in values) map[value] = (suffix ?: value).lowercase()
        synchronized(lock) { snapshot = java.util.Collections.unmodifiableMap(map) }
    }

    /** Register more pairs in memory (copy-on-write). */
    fun addValues(values: Map<String, String?>) = swap { map -> for ((value, suffix) in values) map[value] = (suffix ?: value).lowercase() }

    private fun swap(mutation: (MutableMap<String, String>) -> Unit) {
        synchronized(lock) {
            val map = LinkedHashMap(snapshot)
            mutation(map)
            snapshot = java.util.Collections.unmodifiableMap(map)
        }
    }

    /**
     * One partition per bucket, carrying every value registered under it. Grouped by the SANITIZED suffix: that is
     * the partition table's name, so it is the real bucket key (weasel#391's rule; Weasel grouped this path by the
     * raw suffix).
     */
    override fun partitions(): List<ListPartition> {
        val current = snapshot
        return current.entries.groupBy({ ListPartition.sanitizeSuffix(it.value) }, { PartitionValue.Text(it.key) })
            .map { (suffix, values) -> ListPartition(suffix, values) }
    }

    // ------------------------------------------------------------------ the registry (issue #6)

    /** Forget what was loaded: the next [initialize] reads the registry again. Weasel's `ForceReload`. */
    fun forceReload() {
        hasInitialized = false
    }

    /** Load the registry once: Weasel's `InitializeAsync(database)`. */
    fun initialize(database: PartitionedDatabase) = database.openConnection().use { initialize(it) }

    /**
     * Load the registry once (idempotent until [forceReload]): Weasel's `InitializeAsync(conn)`. A missing registry
     * table (42P01) means no partitions. The map is built aside and published in one assignment (weasel#583).
     */
    fun initialize(conn: Connection) {
        if (hasInitialized) return
        initializing.withLock {
            if (hasInitialized) return
            val loaded = try {
                PartitionSql.query(conn, SqlText().append("select partition_value, partition_suffix from ").appendIdentifier(table.identifier).toString()) {
                    it.getString(1) to it.getString(2)
                }
            } catch (e: java.sql.SQLException) {
                if (PartitionSql.sqlState(e) != PartitionSql.UNDEFINED_TABLE) throw e
                emptyList()
            }
            publishValues(loaded.toMap())
            hasInitialized = true
        }
    }

    /** Create the registry table if it is missing: `create schema if not exists`, then its `CREATE TABLE IF NOT EXISTS`. */
    private fun migrateRegistry(conn: Connection) {
        PartitionSql.execute(conn, SqlText().append("create schema if not exists ").appendIdentifier(table.identifier.schema).toString())
        PartitionSql.execute(conn, table.toCreateSql(PostgresqlMigrator()))
    }

    private fun upsertSql(): String = SqlText().append("insert into ").appendIdentifier(table.identifier)
        .append(" (partition_value, partition_suffix) values (?, ?) on conflict (partition_value) do update set partition_suffix = excluded.partition_suffix")
        .toString()

    /**
     * Overwrite the registry with [values] (`value → suffix`, a null suffix meaning the value): Weasel's
     * `ResetValues`. A value an attached partition still covers stays in that partition's bucket (weasel#896).
     */
    @JvmOverloads
    fun resetValues(database: PartitionedDatabase, values: Map<String, String?>, logger: Logger = LOGGER) {
        database.openConnection().use { conn ->
            migrateRegistry(conn)
            val resolved = resolveSuffixesAgainstExistingBounds(logger, database, conn, values.map { (k, v) -> k to (v ?: k) })
            PartitionSql.inTransaction(conn) {
                PartitionSql.execute(conn, SqlText().append("delete from ").appendIdentifier(table.identifier).toString())
                for ((value, suffix) in resolved) PartitionSql.execute(conn, upsertSql(), value, suffix)
            }
            publishValues(resolved)
            hasInitialized = true
        }
    }

    /**
     * Register one value in the registry and the published map, and nothing else: Weasel's
     * `AddPartitionToAllTables(conn, token, value, suffix)`. A null or blank suffix means the value lower-cased.
     */
    @JvmOverloads
    fun addPartitionToAllTables(conn: Connection, value: String, suffix: String? = null) {
        require(value.isNotEmpty()) { "A partition value is required" }
        val resolved = if (suffix.isNullOrEmpty()) value.lowercase() else suffix
        PartitionSql.execute(conn, upsertSql(), value, resolved)
        addValues(mapOf(value to resolved))
    }

    /**
     * Register [value] under [suffix] (its lower-cased self when null or blank) and create or widen its partition on
     * every managed table: Weasel's `AddPartitionToAllTables(database, value, suffix)`.
     */
    @JvmOverloads
    fun addPartitionToAllTables(database: PartitionedDatabase, value: String, suffix: String?, logger: Logger = LOGGER) {
        require(value.isNotEmpty()) { "A partition value is required" }
        database.openConnection().use { conn ->
            initialize(conn)
            migrateRegistry(conn)
            val requested = if (suffix.isNullOrEmpty()) value.lowercase() else suffix
            val resolved = resolveSuffixesAgainstExistingBounds(logger, database, conn, listOf(value to requested))
            val resolvedSuffix = resolved.getValue(value)
            addPartitionToAllTables(conn, value, resolvedSuffix)
            additivelyMigrateTablesForNewPartitions(logger, database, conn, listOf(value to resolvedSuffix))
        }
    }

    /**
     * Register [values] (`value → suffix`) in one transaction, then create or widen their partitions on every
     * managed table, purely additively: Weasel's `AddPartitionToAllTables(logger, database, values)`. A value an
     * attached partition still covers goes back into that bucket (weasel#896), decided before anything is written.
     */
    @JvmOverloads
    fun addPartitionToAllTables(database: PartitionedDatabase, values: Map<String, String>, logger: Logger = LOGGER): List<TablePartitionStatus> =
        database.openConnection().use { conn ->
            initialize(conn)
            migrateRegistry(conn)
            val resolved = resolveSuffixesAgainstExistingBounds(logger, database, conn, values.map { it.key to it.value })
            PartitionSql.inTransaction(conn) {
                for ((value, suffix) in resolved) PartitionSql.execute(conn, upsertSql(), value, suffix)
            }
            // Published after the write lands, and before the buckets are resolved against it
            addValues(resolved)
            additivelyMigrateTablesForNewPartitions(logger, database, conn, resolved.toList())
        }

    /**
     * Drop the partitions of [suffixNames] from every managed table and their values from the registry: Weasel's
     * `DropPartitionFromAllTables`. Referencing tables go first (weasel#890); a table not on this database is
     * skipped (weasel#344); a self-referencing table's partition is emptied before it is detached (weasel#895).
     *
     * Deviation: the registry rows are matched by their effective suffix lower-cased (`lower(coalesce(suffix,
     * value))`), the key the published map uses; Weasel matched the raw column, missing a row with a null or
     * mixed-case suffix.
     */
    @JvmOverloads
    fun dropPartitionFromAllTables(database: PartitionedDatabase, suffixNames: List<String>, logger: Logger = LOGGER) {
        database.openConnection().use { conn ->
            initialize(conn)

            val removed = PartitionSql.query(
                conn,
                SqlText().append("delete from ").appendIdentifier(table.identifier)
                    .append(" where lower(coalesce(partition_suffix, partition_value)) = any(?) returning partition_value").toString(),
                suffixNames.map { it.lowercase() },
            ) { it.getString(1) }

            // weasel#892: exactly the values this delete removed leave the published map
            swap { map -> removed.forEach { map.remove(it) } }
            logger.log(Level.INFO, "Removed partition suffixes {0} from partition list {1}", suffixNames.joinToString(", "), table.identifier.qualifiedName)

            for (managed in managedTablesReferencingFirst(database)) {
                if (!PartitionSql.exists(conn, managed.identifier)) {
                    logger.log(Level.INFO, "Skipped dropping partitions for table {0} because it is not physically present on this database", managed.identifier)
                    continue
                }

                val isSelfReferencing = isSelfReferencing(conn, managed)
                for (suffixName in suffixNames) {
                    // weasel#338: the name the create path used, the sanitized suffix
                    val partitionName = partitionTableName(managed, ListPartition.sanitizeSuffix(suffixName))

                    if (isSelfReferencing && fetchPartitionBound(conn, partitionName)?.isAttached == true) {
                        PartitionSql.execute(conn, SqlText().append("delete from ").appendIdentifier(partitionName).toString())
                    }

                    try {
                        PartitionSql.execute(conn, detachSql(managed, partitionName, concurrently = true))
                    } catch (_: java.sql.SQLException) {
                        PartitionSql.execute(conn, detachSql(managed, partitionName, concurrently = false))
                    }
                    PartitionSql.execute(conn, SqlText().append("drop table if exists ").appendIdentifier(partitionName).append(" cascade").toString())

                    logger.log(Level.INFO, "Dropped table partition with suffix {0} for table {1}", suffixName, managed.identifier)
                }
            }
        }
    }

    /**
     * Remove one value: Weasel's `DropPartitionFromAllTablesForValue`. When other values share its partition the
     * bucket is narrowed instead of dropped, so their rows survive (weasel#391); the partition goes with its last
     * member. Throws [IllegalArgumentException] for a value that is not registered.
     */
    @JvmOverloads
    fun dropPartitionFromAllTablesForValue(database: PartitionedDatabase, value: String, logger: Logger = LOGGER) {
        val (suffix, survivors) = database.openConnection().use { conn ->
            initialize(conn)
            val current = snapshot
            val suffix = current[value] ?: throw IllegalArgumentException("Could not find a partition with the value '$value'") // sql-gate: an exception message, not SQL
            val sanitized = ListPartition.sanitizeSuffix(suffix)
            val survivors = current.filter { (k, v) -> k != value && ListPartition.sanitizeSuffix(v) == sanitized }.keys.toList()
            if (survivors.isNotEmpty()) removeValueFromSharedPartition(logger, database, conn, value, sanitized, survivors)
            suffix to survivors
        }
        if (survivors.isEmpty()) dropPartitionFromAllTables(database, listOf(suffix), logger)
    }

    /**
     * Delete one value's rows and registry row, then re-bind each table's shared partition to the remaining members.
     * A table a foreign key references keeps its bound (weasel#891): PostgreSQL refuses to detach it while the
     * survivors' rows are referenced, and a bound covering a departed value routes nothing.
     */
    private fun removeValueFromSharedPartition(
        logger: Logger, database: PartitionedDatabase, conn: Connection, value: String, sanitizedSuffix: String, survivors: List<String>,
    ) {
        PartitionSql.execute(conn, SqlText().append("delete from ").appendIdentifier(table.identifier).append(" where partition_value = ?").toString(), value)
        swap { it.remove(value) }

        val remaining = survivors.map { PartitionValue.Text(it) }

        // Referencing tables first, so a departing value's rows go before the rows they point at (weasel#890)
        for (managed in managedTablesReferencingFirst(database)) {
            val partitionName = partitionTableName(managed, sanitizedSuffix)
            val bound = fetchPartitionBound(conn, partitionName)
            if (bound == null) {
                logger.log(Level.INFO, "Skipped narrowing partition {0} because it is not physically present on this database", partitionName)
                continue
            }

            val column = (managed.partitioning as ListPartitioning).columns[0]
            // ATTACH re-validates every remaining row against the narrower bound, so the value's rows go first
            PartitionSql.execute(
                conn,
                SqlText().append("delete from ").appendIdentifier(partitionName).append(" where ").appendIdentifier(Identifier.of(column)).append(" = ?").toString(),
                value,
            )

            if (bound.isAttached && isReferenced(conn, managed)) {
                logger.log(Level.INFO, "Removed value {0} from shared partition {1} and left its bound as it is, because {2} is referenced by a foreign key",
                    value, partitionName, managed.identifier)
                continue
            }

            rebindPartition(conn, managed, partitionName, bound.isAttached, remaining)
            logger.log(Level.INFO, "Removed value {0} from shared partition {1}; {2} value(s) remain", value, partitionName, survivors.size)
        }
    }

    /** Every table partitioned by this manager, a referencing table before the table it references. */
    private fun managedTablesReferencingFirst(database: PartitionedDatabase): List<Table> = referencingTablesFirst(managedTables(database))

    private fun managedTables(database: PartitionedDatabase): List<Table> =
        database.allObjects().filterIsInstance<Table>().filter { (it.partitioning as? ListPartitioning)?.partitionManager === this }

    /**
     * weasel#896: the suffix each requested value is really recorded and created under. A referenced table keeps a
     * departed value in its shared partition's bound (weasel#891), so the value goes back into the bucket an
     * attached partition still covers, on every table and in the registry, whatever suffix was asked for. Refused,
     * before anything is written, when that cannot be done consistently: more than one bucket covers it, or a
     * referenced table would have to widen a bucket that does not.
     */
    private fun resolveSuffixesAgainstExistingBounds(
        logger: Logger, database: PartitionedDatabase, conn: Connection, requested: List<Pair<String, String>>,
    ): LinkedHashMap<String, String> {
        val resolved = LinkedHashMap<String, String>()
        for ((value, suffix) in requested) resolved[value] = suffix

        val tables = managedTablesReferencingFirst(database)
        if (requested.isEmpty() || tables.isEmpty()) return resolved

        val bounds = fetchAttachedListBounds(conn, tables)
        if (bounds.isEmpty()) return resolved

        val referenced = HashMap<Table, Boolean>()
        val current = snapshot

        for ((value, suffix) in requested) {
            val requestedSuffix = ListPartition.sanitizeSuffix(suffix)
            val normalizedValue = PartitionValue.Text(value).normalized

            val holders = bounds.filter { normalizedValue in it.values }
            val holdingSuffixes = holders.map { it.suffix }.distinct()

            if (holdingSuffixes.isEmpty() || (holdingSuffixes.size == 1 && holdingSuffixes[0] == requestedSuffix)) continue

            if (holdingSuffixes.size > 1) {
                throw IllegalStateException(
                    "Cannot add partition value '$value' with suffix '$suffix': it is already covered by more than one existing partition (${describe(holders)}). Nothing was changed.") // sql-gate: an exception message, not SQL
            }

            val existingSuffix = holdingSuffixes[0]

            // Every table has to end up with the value in the existing bucket; widening a referenced table's is refused
            for (managed in tables) {
                val bucket = bounds.firstOrNull { it.table === managed && it.suffix == existingSuffix }
                if (bucket == null || normalizedValue in bucket.values) continue
                val isReferenced = referenced.getOrPut(managed) { isReferenced(conn, managed) }
                if (isReferenced) {
                    throw IllegalStateException(
                        "Cannot add partition value '$value' with suffix '$suffix': it is still covered by ${describe(holders)}, so it would have to go back into bucket '$existingSuffix', but ${bucket.partitionName.qualifiedName} doesn't cover it and can't be widened because ${managed.identifier.qualifiedName} is referenced by a foreign key. Nothing was changed.") // sql-gate: an exception message, not SQL
                }
            }

            // Recorded under the suffix the bucket's members are registered with
            val existingRawSuffix = (requested.filter { it.first != value && ListPartition.sanitizeSuffix(it.second) == existingSuffix }.map { it.second } +
                current.filter { ListPartition.sanitizeSuffix(it.value) == existingSuffix }.map { it.value }).firstOrNull() ?: existingSuffix

            resolved[value] = existingRawSuffix
            logger.log(Level.WARNING,
                "Partition value {0} was requested with suffix {1}, but {2} still cover it, so it was added back to the existing bucket {3} on every table instead",
                value, suffix, describe(holders), existingRawSuffix)
        }
        return resolved
    }

    private fun describe(holders: List<AttachedListBound>) = holders.joinToString(", ") { it.partitionName.qualifiedName }

    private class AttachedListBound(val table: Table, val suffix: String, val partitionName: DbObjectName, val values: Set<String>)

    /** The list bound of every partition attached to one of [tables], by suffix. DEFAULT partitions are left out. */
    private fun fetchAttachedListBounds(conn: Connection, tables: List<Table>): List<AttachedListBound> {
        val byName = tables.groupBy { it.identifier.sql }.mapValues { it.value.first() }
        val rows = PartitionSql.query(
            conn,
            "select t.qualified, c.relname, pg_get_expr(c.relpartbound, c.oid) from unnest(?::text[]) as t(qualified) " +
                "join pg_inherits i on i.inhparent = to_regclass(t.qualified) join pg_class c on c.oid = i.inhrelid",
            byName.keys.toList(),
        ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }

        return rows.mapNotNull { (qualified, partitionTableName, expression) ->
            val managed = byName.getValue(qualified)
            val prefix = managed.identifier.name.value + "_"
            if (expression == null || !expression.startsWith("FOR VALUES IN", ignoreCase = true) || !partitionTableName.startsWith(prefix, ignoreCase = true)) {
                null
            } else {
                val values = PartitionValue.parenthesizedLiterals(expression).first.map { PartitionValue.fromSqlLiteral(it).normalized }.toSet()
                AttachedListBound(managed, partitionTableName.substring(prefix.length), DbObjectName(managed.identifier.schema, Identifier.of(partitionTableName)), values)
            }
        }
    }

    /**
     * Create exactly the partitions of the values registered in this call, purely additively, on every managed table
     * (JasperFx/marten#4706, #4713): never a reconcile against the whole partition set, which under sharded tenancy
     * holds other databases' values.
     */
    private fun additivelyMigrateTablesForNewPartitions(
        logger: Logger, database: PartitionedDatabase, conn: Connection, newPartitions: List<Pair<String, String>>,
    ): List<TablePartitionStatus> {
        if (newPartitions.isEmpty()) return emptyList()
        val buckets = resolveBuckets(newPartitions)
        return managedTables(database).map { managed ->
            try {
                for ((suffix, values) in buckets) createOrWidenPartition(conn, managed, suffix, values)
                TablePartitionStatus(managed.identifier, PartitionMigrationStatus.COMPLETE)
            } catch (e: Exception) {
                logger.log(Level.ERROR, "Error trying to add table partitions to ${managed.identifier.qualifiedName}", e)
                TablePartitionStatus(managed.identifier, PartitionMigrationStatus.FAILED)
            }
        }
    }

    /**
     * weasel#391: each bucket (sanitized suffix) with its FULL membership, the members already registered and the
     * new ones, so widening a partition keeps the values already in it.
     */
    private fun resolveBuckets(newPartitions: List<Pair<String, String>>): Map<String, List<PartitionValue>> {
        val current = snapshot
        return newPartitions.groupBy { ListPartition.sanitizeSuffix(it.second) }.mapValues { (bucket, group) ->
            (current.filter { ListPartition.sanitizeSuffix(it.value) == bucket }.keys + group.map { it.first })
                .distinct().map { PartitionValue.Text(it) }
        }
    }

    private class PartitionBound(val values: List<PartitionValue>, val isAttached: Boolean)

    /** One CREATE for a new partition; otherwise widen its bound to the union, never narrowing it. */
    private fun createOrWidenPartition(conn: Connection, managed: Table, sanitizedSuffix: String, desired: List<PartitionValue>) {
        val partitionName = partitionTableName(managed, sanitizedSuffix)
        val bound = fetchPartitionBound(conn, partitionName)
        if (bound == null) {
            val sql = SqlText().also { ListPartition(sanitizedSuffix, desired).writeCreateStatement(it, managed) }.toString()
            PartitionSql.execute(conn, sql)
            return
        }

        val covered = bound.values.map { it.normalized }.toSet()
        val missing = desired.filter { it.normalized !in covered }
        if (missing.isEmpty() && bound.isAttached) return

        rebindPartition(conn, managed, partitionName, bound.isAttached, bound.values + missing)
    }

    /**
     * The bound of [partitionName], or null when no such table exists. A table that exists but is not attached comes
     * back unattached, with no values, so it is attached without a DETACH that would fail.
     */
    private fun fetchPartitionBound(conn: Connection, partitionName: DbObjectName): PartitionBound? {
        val rows = PartitionSql.query(
            conn,
            "select pg_get_expr(c.relpartbound, c.oid) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?",
            partitionName.schema.value, partitionName.name.value,
        ) { Pair(it.getString(1), Unit) }
        if (rows.isEmpty()) return null
        val expression = rows[0].first ?: return PartitionBound(emptyList(), false)
        return PartitionBound(PartitionValue.parenthesizedLiterals(expression).first.map { PartitionValue.fromSqlLiteral(it) }, true)
    }

    /**
     * Change a bucket's membership: DETACH (when attached) then ATTACH with [values], in ONE transaction, so a failure
     * between them cannot leave the partition orphaned. The values are escaped literals.
     */
    private fun rebindPartition(conn: Connection, managed: Table, partitionName: DbObjectName, isAttached: Boolean, values: List<PartitionValue>) {
        PartitionSql.inTransaction(conn) {
            if (isAttached) PartitionSql.execute(conn, detachSql(managed, partitionName, concurrently = false))
            val attach = SqlText().append("alter table ").appendIdentifier(managed.identifier).append(" attach partition ").appendIdentifier(partitionName)
                .append(" for values in (")
            values.forEachIndexed { i, v -> if (i > 0) attach.append(", "); v.write(attach) }
            attach.append(")")
            PartitionSql.execute(conn, attach.toString())
        }
    }

    private fun detachSql(managed: Table, partitionName: DbObjectName, concurrently: Boolean): String {
        val sql = SqlText().append("alter table ").appendIdentifier(managed.identifier).append(" detach partition ").appendIdentifier(partitionName)
        if (concurrently) sql.append(" concurrently")
        return sql.toString()
    }

    /** Does any foreign key, from any table (this one included), reference [managed]? Read from the catalog, as DETACH checks it. */
    private fun isReferenced(conn: Connection, managed: Table): Boolean =
        PartitionSql.bool(conn, "select exists (select 1 from pg_constraint where contype = 'f' and confrelid = to_regclass(?))", managed.identifier.sql)

    /** Does [managed] have a foreign key to itself? */
    private fun isSelfReferencing(conn: Connection, managed: Table): Boolean =
        PartitionSql.bool(conn, "select exists (select 1 from pg_constraint where contype = 'f' and conrelid = to_regclass(?) and confrelid = conrelid)", managed.identifier.sql)

    companion object {
        private val LOGGER: Logger = System.getLogger(ManagedListPartitions::class.java.name)
    }
}
