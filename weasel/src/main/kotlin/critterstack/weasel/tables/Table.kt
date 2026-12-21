package critterstack.weasel.tables

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlLiterals
import critterstack.weasel.SqlText
import critterstack.weasel.schema.CascadeAction
import critterstack.weasel.schema.CreationStyle
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaUtils
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SqlFormatting
import critterstack.weasel.tables.partitioning.HashPartitioning
import critterstack.weasel.tables.partitioning.PartitionIntrospection
import critterstack.weasel.tables.partitioning.ListPartitioning
import critterstack.weasel.tables.partitioning.RangePartitioning
import critterstack.weasel.tables.partitioning.TablePartitioning
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration

/**
 * A PostgreSQL table and its DDL: Weasel's `Table` (with `TableBase`), for issue #5. Columns, primary key, check
 * constraints, foreign keys, indexes, partitioning and storage parameters. Every name goes through [Identifier];
 * column types and expressions are SQL the developer writes. Introspection ([configureQueryCommand], [fetchExisting])
 * and the delta ([createDelta], [findDelta], [TableDelta]) are issue #6.
 */
open class Table(identifier: DbObjectName) : SchemaObject {
    /** `schema.name`, or `name` in `public`; a part the caller delimited (`"Mixed".things`) is unquoted. */
    constructor(name: String) : this(SchemaUtils.parseObjectName(name))

    /** Delimiters a caller put on either part are stripped: the model holds what the catalog reports (weasel#499). */
    final override var identifier: DbObjectName = SchemaUtils.normalize(identifier)
        private set

    private val columnList = ArrayList<TableColumn>()
    private val primaryKeyColumnList = ArrayList<String>()
    private var primaryKeyNameOverride: String? = null
    private var primaryKeyOrder: List<String>? = null

    val columns: List<TableColumn> get() = columnList
    val foreignKeys: MutableList<ForeignKey> = ArrayList()
    val indexes: MutableList<TableIndex> = ArrayList()
    val checkConstraints: MutableList<CheckConstraint> = ArrayList()
    val ignoredIndexes: MutableSet<String> = HashSet()
    /** `WITH (…)` storage parameters: see [StorageParameters] and the fluent `with…` methods below. */
    val storageParameters: StorageParameters = StorageParameters()

    var partitioning: TablePartitioning? = null

    /** Keep column names' case instead of lower-casing them. */
    var preserveIdentifierCase: Boolean = false

    /** Weasel's `IgnorePartitionsInMigration`: something else (pg_partman) owns the partitions. */
    var ignorePartitionsInMigration: Boolean = false

    /** Weasel's `AddOnlyMigrations`, read by the migration (issue #6). */
    var addOnlyMigrations: Boolean = false

    /** Weasel's `DetectColumnDrift`, read by the migration (issue #6). */
    var detectColumnDrift: Boolean = false

    /** Weasel's `MaxIdentifierLength`: PostgreSQL's NAMEDATALEN - 1. */
    var maxIdentifierLength: Int = Identifier.MAX_BYTES

    /**
     * Read back from the database: each partition's storage parameters (`pg_class.reloptions`), since PostgreSQL
     * keeps them on the partitions of a partitioned table. Empty on a table built in code.
     */
    val partitionStorageParameters: MutableMap<DbObjectName, StorageParameters> = LinkedHashMap()

    /** Read back from the database: the indexes PostgreSQL holds as invalid (a failed concurrent build, weasel#503). */
    val invalidIndexNames: MutableSet<String> = HashSet()

    /** The key's columns: in the order they were flagged, unless pinned with [setPrimaryKeyOrder]. */
    val primaryKeyColumns: List<String> get() = applyPrimaryKeyOrder(primaryKeyColumnList)

    /**
     * `pkey_<table>_<columns>` unless set, clipped as PostgreSQL clips it (Weasel reports the unclipped name; the
     * catalog holds the clipped one). Empty without a key (wolverine#4989). A name the caller delimited is unquoted.
     */
    var primaryKeyName: String
        get() = primaryKeyNameOverride?.takeIf { it.isNotEmpty() }
            ?: if (primaryKeyColumnList.isEmpty()) "" else Identifier.ofTruncated("pkey_" + identifier.name.value + "_" + primaryKeyColumns.joinToString("_")).value
        set(value) { primaryKeyNameOverride = SchemaUtils.unquote(value) }

    /** Whether the key's column order was pinned with [setPrimaryKeyOrder]. */
    val hasExplicitPrimaryKeyOrder: Boolean get() = primaryKeyOrder != null

    /**
     * Pin the primary key's column order, rather than the order the columns were flagged in: Weasel's
     * `SetPrimaryKeyOrder`. An empty list clears the pin. The pin orders the key's columns rather than replacing
     * them, so a column removed later leaves the key. Refuses a repeated column, a column outside the key, and a
     * partial order.
     */
    fun setPrimaryKeyOrder(columnNames: Iterable<String>) {
        val ordered = columnNames.toList()
        if (ordered.isEmpty()) { primaryKeyOrder = null; return }

        val duplicates = ordered.groupBy { it.lowercase() }.filter { it.value.size > 1 }.map { it.value.first() }
        require(duplicates.isEmpty()) { "Primary key order for $identifier repeats ${duplicates.joinToString(", ")}." }

        val keyColumns = primaryKeyColumns
        val unknown = ordered.filter { o -> keyColumns.none { it.equals(o, ignoreCase = true) } }
        require(unknown.isEmpty()) {
            "Primary key order for $identifier names ${unknown.joinToString(", ")}, which is not part of the key. The key is: " +
                (if (keyColumns.isEmpty()) "(no columns flagged as primary key)" else keyColumns.joinToString(", ")) + "."
        }
        require(ordered.size == keyColumns.size) {
            "Primary key order for $identifier lists ${ordered.size} of ${keyColumns.size} key columns. Name every column of the key, in order. The key is: ${keyColumns.joinToString(", ")}."
        }
        primaryKeyOrder = ordered
    }

    fun setPrimaryKeyOrder(vararg columnNames: String) = setPrimaryKeyOrder(columnNames.asList())

    private fun applyPrimaryKeyOrder(declared: List<String>): List<String> {
        val pinned = primaryKeyOrder ?: return declared.toList()
        return declared.sortedBy { name -> pinned.indexOfFirst { it.equals(name, ignoreCase = true) }.let { if (it < 0) Int.MAX_VALUE else it } }
    }

    // ------------------------------------------------------------------ columns

    fun addColumn(column: TableColumn): ColumnExpression {
        columnList.add(column)
        column.parent = this
        return ColumnExpression(this, column)
    }

    fun addColumn(name: String, type: String): ColumnExpression = addColumn(TableColumn(name, type, preserveIdentifierCase))

    /** The column named [name], case-insensitively (PostgreSQL folds unquoted names). Open for tests' instrumentation. */
    open fun columnFor(name: String): TableColumn? = columnList.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun hasColumn(name: String): Boolean = columnFor(name) != null

    open fun removeColumn(name: String) {
        columnList.removeAll { it.name.equals(name, ignoreCase = true) }
        primaryKeyColumnList.removeAll { it.equals(name, ignoreCase = true) }
    }

    fun modifyColumn(name: String): ColumnExpression =
        ColumnExpression(this, columnFor(name) ?: throw IllegalArgumentException("Column $name does not exist in table ${identifier.qualifiedName}"))

    fun indexFor(name: String): TableIndex? = indexes.firstOrNull { it.name.value.equals(name, ignoreCase = true) }

    fun hasIndex(name: String): Boolean = indexFor(name) != null

    fun hasIgnoredIndex(name: String): Boolean = name in ignoredIndexes

    /** An index named [name] over [columnNames]: `ITable.AddIndex`. */
    fun addIndex(name: String, vararg columnNames: String): IndexDefinition {
        val index = IndexDefinition(name)
        index.columns = columnNames.toList()
        indexes.add(index)
        return index
    }

    /** A named table-level CHECK constraint: `ITable.AddCheckConstraint`. [expression] is SQL written in code. */
    fun addCheckConstraint(name: String, expression: String): CheckConstraint =
        CheckConstraint(name, expression).also { checkConstraints.add(it) }

    /** A foreign key named [name]: `ITable.AddForeignKey`. */
    fun addForeignKey(name: String, linkedTable: DbObjectName, columnNames: List<String>, linkedColumnNames: List<String>): ForeignKey {
        val fk = ForeignKey(name)
        fk.linkedTable = linkedTable
        fk.columnNames = columnNames
        fk.linkedNames = linkedColumnNames
        foreignKeys.add(fk)
        return fk
    }

    fun ignoreIndex(name: String) {
        require(!hasIndex(name)) { "Cannot ignore defined index $name on table ${identifier.qualifiedName}" }
        ignoredIndexes.add(name)
    }

    /** Weasel's `ToIndexName`: `<prefix>_<table>_<columns>`, clipped as PostgreSQL clips it. */
    fun indexName(prefix: String, vararg columnNames: String): String =
        Identifier.ofTruncated("${prefix}_${identifier.name.value}_${columnNames.joinToString("_")}").value

    /** The key's columns as the catalog lists them, for a table read back from the database: Weasel's `ReadPrimaryKeyColumns`. */
    internal fun readPrimaryKeyColumns(pks: List<String>) {
        primaryKeyColumnList.clear()
        primaryKeyColumnList.addAll(pks)
    }

    internal fun markPrimaryKey(column: TableColumn) {
        column.isPrimaryKey = true
        column.allowNulls = false
        if (primaryKeyColumnList.none { it.equals(column.name, ignoreCase = true) }) primaryKeyColumnList.add(column.name)
    }

    // ------------------------------------------------------------------ storage parameters

    /** Shorthand for the `fillfactor` storage parameter; null removes it. */
    var fillFactor: Int?
        get() = when (val value = storageParameters[StorageParameterNames.FILL_FACTOR]) {
            null -> null
            is Number -> value.toInt()
            else -> value.toString().trim().toInt()
        }
        set(value) { storageParameters[StorageParameterNames.FILL_FACTOR] = value }

    /** Declare a storage parameter, its name lower-cased; null removes the declaration (it does not reset it). */
    fun withStorageParameter(name: String, value: Any?): Table {
        require(name.isNotBlank()) { "A storage parameter needs a name" }
        storageParameters[name.trim().lowercase()] = value
        return this
    }

    /** The fill factor (10-100). Null removes the declaration. */
    fun withFillFactor(fillFactor: Int?): Table = withStorageParameter(StorageParameterNames.FILL_FACTOR, fillFactor)

    /** Autovacuum thresholds: only the arguments supplied are declared, so calls build the set up. */
    @JvmOverloads
    fun withAutovacuum(
        enabled: Boolean? = null,
        vacuumThreshold: Int? = null,
        vacuumScaleFactor: Double? = null,
        analyzeThreshold: Int? = null,
        analyzeScaleFactor: Double? = null,
        insertThreshold: Int? = null,
        insertScaleFactor: Double? = null,
    ): Table {
        enabled?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_ENABLED, it) }
        vacuumThreshold?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_VACUUM_THRESHOLD, it) }
        vacuumScaleFactor?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_VACUUM_SCALE_FACTOR, it) }
        analyzeThreshold?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_ANALYZE_THRESHOLD, it) }
        analyzeScaleFactor?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_ANALYZE_SCALE_FACTOR, it) }
        insertThreshold?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_VACUUM_INSERT_THRESHOLD, it) }
        insertScaleFactor?.let { withStorageParameter(StorageParameterNames.AUTOVACUUM_VACUUM_INSERT_SCALE_FACTOR, it) }
        return this
    }

    /** Parallel workers for a parallel scan of this table. Null removes the declaration. */
    fun withParallelWorkers(workers: Int?): Table = withStorageParameter(StorageParameterNames.PARALLEL_WORKERS, workers)

    /**
     * Log autovacuums of this table longer than [duration], in milliseconds. Zero logs every one; a negative duration
     * is PostgreSQL's -1, never (Weasel's `Timeout.InfiniteTimeSpan`); null removes the declaration.
     */
    fun withAutovacuumLogging(duration: Duration?): Table = withStorageParameter(
        StorageParameterNames.LOG_AUTOVACUUM_MIN_DURATION,
        when {
            duration == null -> null
            duration.isNegative -> -1
            else -> duration.toMillis().toInt()
        },
    )

    // ------------------------------------------------------------------ partitioning

    fun partitionByRange(vararg columnNames: String): RangePartitioning = RangePartitioning(columnNames.toList()).also { partitioning = it }

    fun partitionByList(vararg columnNames: String): ListPartitioning = ListPartitioning(columnNames.toList()).also { partitioning = it }

    fun partitionByHash(partitioning: HashPartitioning): HashPartitioning = partitioning.also { this.partitioning = it }

    fun partitionTableNames(): List<String> = partitioning?.partitionTableNames(this) ?: emptyList()

    /** Weasel's `ReadOtherTables`: drop foreign keys that point at a partition of a partitioned table in [tables]. */
    fun readOtherTables(tables: List<Table>) {
        for (fk in foreignKeys.toList()) {
            val other = tables.firstOrNull { it.identifier == fk.linkedTable }
            if (other?.partitioning != null) {
                val partitionNames = other.partitionTableNames()
                foreignKeys.removeAll { it.linkedTable?.name?.value in partitionNames }
            }
        }
    }

    /**
     * Weasel's `PostProcess`: widen each foreign key to the primary key of its linked table when that table is in
     * [allObjects] (Marten's conjoined tenancy keys).
     */
    fun postProcess(allObjects: List<SchemaObject>) {
        for (fk in foreignKeys) {
            val matching = allObjects.filterIsInstance<Table>().firstOrNull { it.identifier == fk.linkedTable }
            if (matching != null) fk.tryToCorrectForLink(this, matching)
        }
    }

    /** Move the table, and foreign keys that point at its old schema, to [schemaName]. */
    fun moveToSchema(schemaName: String) {
        val oldSchema = identifier.schema
        identifier = identifier.inSchema(schemaName)
        for (fk in foreignKeys) {
            val linked = fk.linkedTable ?: continue
            if (linked.schema.value.equals(oldSchema.value, ignoreCase = true)) fk.linkedTable = linked.inSchema(schemaName)
        }
    }

    // ------------------------------------------------------------------ DDL

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) = writeCreateStatement(migrator, writer, null, true)

    /**
     * The table's DDL: the CREATE TABLE (dropping first under [CreationStyle.DROP_THEN_CREATE]), its foreign keys as
     * guarded adds (except [deferredForeignKeys]), its partitions, then its indexes.
     */
    fun writeCreateStatement(migrator: Migrator, writer: SqlText, deferredForeignKeys: Set<String>?, allowConcurrentIndexes: Boolean) {
        if (migrator.tableCreation == CreationStyle.DROP_THEN_CREATE) writeDropTable(writer)
        if (migrator.tableCreation == CreationStyle.DROP_THEN_CREATE) writer.append("CREATE TABLE ")
        else writer.append("CREATE TABLE IF NOT EXISTS ")
        writer.appendIdentifier(identifier).append(" (").appendLine()

        val lines = ArrayList<String>()
        if (migrator.formatting == SqlFormatting.PRETTY && columnList.isNotEmpty()) {
            val columnLength = columnList.maxOf { it.quotedName.length } + 4
            val typeLength = columnList.maxOf { it.type.length } + 4
            for (c in columnList) lines += "    " + c.quotedName.padEnd(columnLength) + c.type.padEnd(typeLength) + c.declaration()
        } else {
            for (c in columnList) lines += c.toDeclaration()
        }
        if (primaryKeyColumnList.isNotEmpty()) lines += primaryKeyDeclaration()
        checkConstraints.forEach { lines += it.declaration() }
        lines.forEachIndexed { i, line -> writer.appendFragment(line); if (i < lines.size - 1) writer.append(","); writer.appendLine() }

        val partitioned = partitioning
        if (partitioned != null) partitioned.writePartitionBy(writer)
        else {
            // A partitioned parent rejects storage parameters; the partitions carry them instead
            writer.append(")")
            storageParameters.writeClause(writer, identifier.toString())
            writer.append(";").appendLine()
        }

        for (fk in foreignKeys) {
            if (deferredForeignKeys?.contains(fk.name.value) == true) continue
            writer.appendLine()
            fk.writeGuardedAddStatement(this, writer)
        }
        if (partitioned != null) {
            writer.appendLine()
            partitioned.writeCreateStatement(writer, this)
        }
        // After the partitions: a concurrent index on a partitioned table is built per partition (weasel#494)
        for (index in indexes) {
            writer.appendLine()
            writer.appendFragment(index.toCreateSql(this, allowConcurrentIndexes)).appendLine()
        }
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) = writeDropTable(writer)

    private fun writeDropTable(writer: SqlText) {
        writer.append("DROP TABLE IF EXISTS ").appendIdentifier(identifier).append(" CASCADE;").appendLine()
    }

    /** `CONSTRAINT pkey PRIMARY KEY (columns)`. */
    fun primaryKeyDeclaration(): String {
        val sql = SqlText().append("CONSTRAINT ").appendIdentifier(Identifier.of(primaryKeyName)).append(" PRIMARY KEY (")
        primaryKeyColumns.forEachIndexed { i, c -> if (i > 0) sql.append(", "); sql.appendIdentifier(Identifier.of(c)) }
        return sql.append(")").toString()
    }

    /** Weasel's `ToBasicCreateTableSql`: concise formatting, created if not exists. */
    fun toBasicCreateTableSql(): String =
        SqlText().also { writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), it) }.toString()

    override fun allNames(): List<DbObjectName> = buildList {
        add(identifier)
        indexes.forEach { add(DbObjectName(identifier.schema, it.name)) }
        foreignKeys.forEach { add(DbObjectName(identifier.schema, it.name)) }
    }

    /**
     * The names this table writes that are not objects of their own: every column, the primary key constraint (only
     * when there is a key) and every check constraint. Weasel's `LocalIdentifiers`.
     */
    fun localIdentifiers(): List<String> = buildList {
        columnList.forEach { add(it.name) }
        if (primaryKeyColumnList.isNotEmpty()) add(primaryKeyName)
        checkConstraints.forEach { add(it.name.value) }
    }

    override fun toString(): String = "Table: " + identifier.sql

    // ------------------------------------------------------------------ introspection and delta (issue #6)

    /**
     * The catalog queries that read this table back, values bound as parameters: Weasel's
     * `Table.ConfigureQueryCommand`. Seven statements: columns, primary key columns, indexes, check and foreign key
     * constraints, the table's reloptions, each partition's reloptions, and the partitioning
     * ([PartitionIntrospection]). A table that does not exist, or a schema that does not, reads as no rows.
     */
    override fun configureQueryCommand(builder: CommandBuilder) {
        val schema = identifier.schema.value
        val name = identifier.name.value

        builder.append("select column_name, data_type, character_maximum_length, udt_name, column_default, is_nullable, is_generated, generation_expression ")
            .append("from information_schema.columns where table_schema = ").appendParameter(schema)
            .append(" and table_name = ").appendParameter(name).append(" order by ordinal_position")
        builder.startNewCommand()

        builder.append("select kcu.column_name from information_schema.table_constraints tco ")
            .append("join information_schema.key_column_usage kcu on kcu.constraint_name = tco.constraint_name and kcu.constraint_schema = tco.constraint_schema ")
            .append("where tco.constraint_type = 'PRIMARY KEY' and kcu.table_schema = ").appendParameter(schema)
            .append(" and kcu.table_name = ").appendParameter(name).append(" order by kcu.ordinal_position")
        builder.startNewCommand()

        // The bare relname: a rendered regclass quotes mixed-case and keyword names (weasel#224). Only the one schema,
        // with no pg% exclusion that would hide a user schema such as pgdata (weasel#504).
        builder.append("select i.relname, pg_get_indexdef(i.oid), idx.indisprimary, idx.indisvalid from pg_index idx ")
            .append("join pg_class i on i.oid = idx.indexrelid join pg_class t on t.oid = idx.indrelid ")
            .append("join pg_namespace ns on ns.oid = t.relnamespace where ns.nspname = ").appendParameter(schema)
            .append(" and t.relname = ").appendParameter(name).append(" order by i.relname")
        builder.startNewCommand()

        // Constraints PostgreSQL clones onto partitions (conparentid <> 0) are not part of any configuration and
        // cannot be dropped on their own (42P16). The referenced table and columns come from the catalog rather than
        // from parsing the definition, which omits a schema on the search path.
        builder.append("select c.conname, c.contype, pg_get_constraintdef(c.oid), rsch.nspname, rtbl.relname, ")
            .append("array(select a.attname from unnest(c.conkey) with ordinality u(attnum, ord) join pg_attribute a on a.attrelid = c.conrelid and a.attnum = u.attnum order by u.ord), ")
            .append("array(select a.attname from unnest(c.confkey) with ordinality u(attnum, ord) join pg_attribute a on a.attrelid = c.confrelid and a.attnum = u.attnum order by u.ord) ")
            .append("from pg_constraint c join pg_class tbl on tbl.oid = c.conrelid join pg_namespace sch on sch.oid = tbl.relnamespace ")
            .append("left join pg_class rtbl on rtbl.oid = c.confrelid left join pg_namespace rsch on rsch.oid = rtbl.relnamespace ")
            .append("where c.contype in ('f', 'c') and c.conparentid = 0 and sch.nspname = ").appendParameter(schema)
            .append(" and tbl.relname = ").appendParameter(name).append(" order by c.conname")
        builder.startNewCommand()

        builder.append("select c.reloptions from pg_class c join pg_namespace n on n.oid = c.relnamespace ")
            .append("where c.relkind in ('r', 'p') and n.nspname = ").appendParameter(schema)
            .append(" and c.relname = ").appendParameter(name)
        builder.startNewCommand()

        builder.append("select pn.nspname, pt.relname, pt.reloptions from pg_class base_tb ")
            .append("join pg_namespace ns on ns.oid = base_tb.relnamespace join pg_inherits i on i.inhparent = base_tb.oid ")
            .append("join pg_class pt on pt.oid = i.inhrelid join pg_namespace pn on pn.oid = pt.relnamespace ")
            .append("where base_tb.relkind = 'p' and ns.nspname = ").appendParameter(schema)
            .append(" and base_tb.relname = ").appendParameter(name).append(" order by pt.relname")
        builder.startNewCommand()

        PartitionIntrospection.configureQueryCommand(builder, this)
    }

    /** Read this table's result sets and compare: Weasel's `Table.CreateDeltaAsync`. */
    override fun createDelta(results: IntrospectionResults): TableDelta = TableDelta(this, readExisting(results))

    /** The table as the database holds it, or null when it does not exist: Weasel's `FetchExistingAsync`. One round trip. */
    fun fetchExisting(conn: Connection): Table? {
        val builder = CommandBuilder()
        configureQueryCommand(builder)
        builder.startNewCommand()
        return conn.prepareStatement(builder.compose(null)).use { ps ->
            builder.bind(ps)
            readExisting(IntrospectionResults(ps))
        }
    }

    /** This table's delta against the database: Weasel's `FindDeltaAsync`. One round trip, no post-processing. */
    fun findDelta(conn: Connection): TableDelta {
        val builder = CommandBuilder()
        configureQueryCommand(builder)
        builder.startNewCommand()
        return conn.prepareStatement(builder.compose(null)).use { ps ->
            builder.bind(ps)
            createDelta(IntrospectionResults(ps))
        }
    }

    /** Weasel's `readExistingAsync`: every result set [configureQueryCommand] appended, in order. */
    internal fun readExisting(results: IntrospectionResults): Table? {
        val existing = Table(identifier)

        results.next().use { rs -> while (rs.next()) existing.addColumn(readColumn(rs)) }

        val pks = ArrayList<String>()
        results.next().use { rs -> while (rs.next()) pks += rs.getString(1) }
        existing.readPrimaryKeyColumns(pks)

        results.next().use { rs ->
            while (rs.next()) {
                val indexName = rs.getString(1)
                if (rs.getBoolean(3)) {
                    existing.primaryKeyName = indexName
                    continue
                }
                val index = IndexDefinition.parse(rs.getString(2))
                existing.indexes += index
                index.isValidInDatabase = rs.getBoolean(4)
                if (!rs.getBoolean(4)) existing.invalidIndexNames += index.name.value
            }
        }

        results.next().use { rs ->
            while (rs.next()) {
                val constraintName = rs.getString(1)
                val definition = rs.getString(3)
                if (rs.getString(2) == "c") {
                    // pg_get_constraintdef renders CHECK ((expr)); the raw expression is kept, canonicalized to compare
                    var expression = definition.trim()
                    if (expression.startsWith("CHECK", ignoreCase = true)) expression = expression.substring(5).trim()
                    existing.checkConstraints += CheckConstraint(constraintName, expression)
                    continue
                }
                val fk = ForeignKey(constraintName)
                fk.parse(definition, identifier.schema.value)
                val linkedSchema = rs.getString(4)
                val linkedName = rs.getString(5)
                if (linkedSchema != null && linkedName != null) fk.linkedTable = DbObjectName(Identifier.of(linkedSchema), Identifier.of(linkedName))
                textArray(rs, 6)?.let { fk.columnNames = it }
                textArray(rs, 7)?.let { fk.linkedNames = it }
                existing.foreignKeys += fk
            }
        }

        results.next().use { rs ->
            while (rs.next()) {
                for ((key, value) in StorageParameters.parseReloptions(textArray(rs, 1))) existing.storageParameters[key] = value
            }
        }

        results.next().use { rs ->
            while (rs.next()) {
                existing.partitionStorageParameters[DbObjectName(Identifier.of(rs.getString(1)), Identifier.of(rs.getString(2)))] =
                    StorageParameters.parseReloptions(textArray(rs, 3))
            }
        }

        markPrimaryKeyColumns(existing, pks)

        existing.partitioning = PartitionIntrospection.read(results, this)

        return if (existing.columns.isEmpty()) null else existing
    }

    companion object {
        /**
         * Mark the primary key columns of a table read back from the catalog, skipping a name with no matching
         * column: a torn read under concurrent DDL (weasel#307). For the introspection of issue #6.
         */
        @JvmStatic
        internal fun markPrimaryKeyColumns(existing: Table, pks: Iterable<String>) {
            for (pk in pks) existing.columnFor(pk)?.isPrimaryKey = true
        }

        /**
         * One `information_schema.columns` row as a column. The name keeps the catalog's spelling (preserveCase):
         * an extra column is dropped by the name read here, and a folded `total_amount` would miss the catalog's
         * `"Total_Amount"`, or hit a lower-case twin (weasel#627). Pairing with the model is case-insensitive anyway.
         */
        private fun readColumn(rs: ResultSet): TableColumn {
            val column = TableColumn(rs.getString(1), rs.getString(2), preserveCase = true)
            when (column.type) {
                "user-defined" -> column.type = rs.getString(4)
                "array" -> column.type = TableColumn.normalizeArrayType(rs.getString(4))
            }
            val length = rs.getInt(3)
            if (!rs.wasNull()) column.type = column.type + "(" + length + ")"
            rs.getString(5)?.let { column.defaultExpression = it }
            column.allowNulls = rs.getString(6) == "YES"
            // is_generated is ALWAYS for a generated column; the expression is kept raw and canonicalized to compare
            if (rs.getString(7) == "ALWAYS") column.computedExpression = rs.getString(8)
            return column
        }

        private fun textArray(rs: ResultSet, index: Int): List<String>? {
            val array = rs.getArray(index) ?: return null
            return try {
                (array.array as Array<*>).map { it.toString() }
            } finally {
                array.free()
            }
        }
    }

    /** The fluent column API: Weasel's `Table.ColumnExpression`. */
    class ColumnExpression internal constructor(private val parent: Table, val column: TableColumn) {
        fun asPrimaryKey(): ColumnExpression { parent.markPrimaryKey(column); return this }
        fun allowNulls(): ColumnExpression { column.allowNulls = true; return this }
        fun notNull(): ColumnExpression { column.allowNulls = false; return this }

        /** A stored generated column. [expression] is SQL written in code. */
        fun generatedAs(expression: String): ColumnExpression { column.computedExpression = expression; column.computedColumnIsStored = true; return this }

        @JvmOverloads
        fun foreignKeyTo(
            referencedTable: DbObjectName, referencedColumnName: String, fkName: String? = null,
            onDelete: CascadeAction = CascadeAction.NO_ACTION, onUpdate: CascadeAction = CascadeAction.NO_ACTION,
        ): ColumnExpression {
            val fk = ForeignKey(fkName ?: parent.indexName("fkey", column.name))
            fk.linkedTable = referencedTable
            fk.columnNames = listOf(column.name)
            fk.linkedNames = listOf(referencedColumnName)
            fk.onDelete = onDelete
            fk.onUpdate = onUpdate
            parent.foreignKeys.add(fk)
            return this
        }

        @JvmOverloads
        fun foreignKeyTo(
            referencedTableName: String, referencedColumnName: String, fkName: String? = null,
            onDelete: CascadeAction = CascadeAction.NO_ACTION, onUpdate: CascadeAction = CascadeAction.NO_ACTION,
        ): ColumnExpression = foreignKeyTo(DbObjectName.parse(referencedTableName), referencedColumnName, fkName, onDelete, onUpdate)

        @JvmOverloads
        fun foreignKeyTo(
            referencedTable: Table, referencedColumnName: String, fkName: String? = null,
            onDelete: CascadeAction = CascadeAction.NO_ACTION, onUpdate: CascadeAction = CascadeAction.NO_ACTION,
        ): ColumnExpression = foreignKeyTo(referencedTable.identifier, referencedColumnName, fkName, onDelete, onUpdate)

        /** An index on this column, named `idx_<table>_<column>`. */
        @JvmOverloads
        fun addIndex(configure: ((IndexDefinition) -> Unit)? = null): ColumnExpression {
            val index = IndexDefinition(parent.indexName("idx", column.name))
            index.columns = listOf(column.name)
            require(!parent.hasIgnoredIndex(index.name.value)) { "Cannot add ignored index ${index.name.value} on table ${parent.identifier.qualifiedName}" }
            parent.indexes.add(index)
            configure?.invoke(index)
            return this
        }

        /** A full-text index over this column (or [documentConfig]): Weasel's `AddFullTextIndex`. */
        @JvmOverloads
        fun addFullTextIndex(regConfig: String? = null, documentConfig: String? = null, indexName: String? = null, indexPrefix: String? = null): ColumnExpression {
            val index = critterstack.weasel.tables.indexes.FullTextIndexDefinition(parent.identifier, documentConfig ?: column.name, regConfig, indexName, indexPrefix)
            require(!parent.hasIgnoredIndex(index.name.value)) { "Cannot add ignored index ${index.name.value} on table ${parent.identifier.qualifiedName}" }
            parent.indexes.add(index)
            return this
        }

        /** `SERIAL`, upper case as Weasel writes it. */
        fun autoIncrement(): ColumnExpression { column.type = "SERIAL"; return this }
        fun bigAutoIncrement(): ColumnExpression { column.type = "BIGSERIAL"; return this }
        fun smallAutoIncrement(): ColumnExpression { column.type = "SMALLSERIAL"; return this }

        /** Weasel's obsolete spellings of [autoIncrement], [bigAutoIncrement] and [smallAutoIncrement]. */
        fun serial(): ColumnExpression = autoIncrement()
        fun bigSerial(): ColumnExpression = bigAutoIncrement()
        fun smallSerial(): ColumnExpression = smallAutoIncrement()

        /** A text default, escaped like `quote_literal` (Weasel spliced it between quotes; issue #1). */
        fun defaultValueByString(value: String): ColumnExpression = defaultValueByExpression(SqlLiterals.quoteLiteral(value))
        fun defaultValue(value: Int): ColumnExpression = defaultValueByExpression(value.toString())
        fun defaultValue(value: Long): ColumnExpression = defaultValueByExpression(value.toString())
        fun defaultValue(value: Double): ColumnExpression {
            require(value.isFinite()) { "A default value must be finite, not $value" }
            return defaultValueByExpression(java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString())
        }

        /** `DEFAULT nextval('<sequence>')`, the name escaped as a literal. */
        fun defaultValueFromSequence(sequenceName: DbObjectName): ColumnExpression =
            defaultValueByExpression(SqlText().append("nextval(").appendEscapedLiteral(sequenceName.sql).append(")").toString())

        fun defaultValueFromSequence(sequence: critterstack.weasel.Sequence): ColumnExpression = defaultValueFromSequence(sequence.identifier)

        /** A default written as SQL in code. */
        fun defaultValueByExpression(expression: String): ColumnExpression { column.defaultExpression = expression; return this }

        fun partitionByRange(): RangePartitioning { parent.markPrimaryKey(column); return parent.partitionByRange(column.name) }
        fun partitionByListValues(): ListPartitioning { parent.markPrimaryKey(column); return parent.partitionByList(column.name) }
        fun partitionByHash(vararg suffixNames: String): ColumnExpression {
            parent.markPrimaryKey(column)
            parent.partitionByHash(HashPartitioning(listOf(column.name), suffixNames.toList()))
            return this
        }
    }
}
