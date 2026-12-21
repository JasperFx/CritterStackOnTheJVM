package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlLiterals
import critterstack.weasel.SqlText
import critterstack.weasel.schema.CascadeAction
import critterstack.weasel.schema.CreationStyle
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SqlFormatting
import critterstack.weasel.tables.partitioning.HashPartitioning
import critterstack.weasel.tables.partitioning.ListPartitioning
import critterstack.weasel.tables.partitioning.RangePartitioning
import critterstack.weasel.tables.partitioning.TablePartitioning

/**
 * A PostgreSQL table and its DDL: Weasel's `Table` (with `TableBase`), for issue #5. Columns, primary key, check
 * constraints, foreign keys, indexes, partitioning and storage parameters. Every name goes through [Identifier];
 * column types and expressions are SQL the developer writes. Introspection and deltas are issue #6.
 */
open class Table(identifier: DbObjectName) : SchemaObject {
    /** `schema.name`, or `name` in `public`. */
    constructor(name: String) : this(DbObjectName.parse(name))

    final override var identifier: DbObjectName = identifier
        private set

    private val columnList = ArrayList<TableColumn>()
    private val primaryKeyColumnList = ArrayList<String>()
    private var primaryKeyNameOverride: String? = null

    val columns: List<TableColumn> get() = columnList
    val foreignKeys: MutableList<ForeignKey> = ArrayList()
    val indexes: MutableList<TableIndex> = ArrayList()
    val checkConstraints: MutableList<CheckConstraint> = ArrayList()
    val ignoredIndexes: MutableSet<String> = HashSet()
    val storageParameters: StorageParameters = StorageParameters()

    var partitioning: TablePartitioning? = null

    /** Keep column names' case instead of lower-casing them. */
    var preserveIdentifierCase: Boolean = false

    /** Weasel's `MaxIdentifierLength`: PostgreSQL's NAMEDATALEN - 1. */
    var maxIdentifierLength: Int = Identifier.MAX_BYTES

    val primaryKeyColumns: List<String> get() = primaryKeyColumnList

    /** `pkey_<table>_<columns>` unless set, clipped as PostgreSQL clips it. Empty without a key. */
    var primaryKeyName: String
        get() = primaryKeyNameOverride
            ?: if (primaryKeyColumnList.isEmpty()) "" else Identifier.ofTruncated("pkey_${identifier.name.value}_${primaryKeyColumnList.joinToString("_")}").value
        set(value) { primaryKeyNameOverride = value }

    // ------------------------------------------------------------------ columns

    fun addColumn(column: TableColumn): ColumnExpression {
        columnList.add(column)
        column.parent = this
        return ColumnExpression(this, column)
    }

    fun addColumn(name: String, type: String): ColumnExpression = addColumn(TableColumn(name, type, preserveIdentifierCase))

    fun columnFor(name: String): TableColumn? = columnList.firstOrNull { it.name.equals(name, ignoreCase = true) }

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

    fun ignoreIndex(name: String) {
        require(!hasIndex(name)) { "Cannot ignore defined index $name on table ${identifier.qualifiedName}" }
        ignoredIndexes.add(name)
    }

    /** Weasel's `ToIndexName`: `<prefix>_<table>_<columns>`, clipped as PostgreSQL clips it. */
    fun indexName(prefix: String, vararg columnNames: String): String =
        Identifier.ofTruncated("${prefix}_${identifier.name.value}_${columnNames.joinToString("_")}").value

    internal fun markPrimaryKey(column: TableColumn) {
        column.isPrimaryKey = true
        column.allowNulls = false
        if (primaryKeyColumnList.none { it.equals(column.name, ignoreCase = true) }) primaryKeyColumnList.add(column.name)
    }

    // ------------------------------------------------------------------ partitioning

    fun partitionByRange(vararg columnNames: String): RangePartitioning = RangePartitioning(columnNames.toList()).also { partitioning = it }

    fun partitionByList(vararg columnNames: String): ListPartitioning = ListPartitioning(columnNames.toList()).also { partitioning = it }

    fun partitionByHash(partitioning: HashPartitioning): HashPartitioning = partitioning.also { this.partitioning = it }

    fun partitionTableNames(): List<String> = partitioning?.partitionTableNames(this) ?: emptyList()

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
        if (migrator.tableCreation == CreationStyle.DROP_THEN_CREATE) writer.append("CREATE TABLE ") else writer.append("CREATE TABLE IF NOT EXISTS ")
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
        else writer.append(")").appendFragment(storageParameters.clause()).append(";").appendLine()

        for (fk in foreignKeys) {
            if (deferredForeignKeys?.contains(fk.name.value) == true) continue
            writer.appendLine()
            fk.writeGuardedAddStatement(this, writer)
        }
        if (partitioned != null) {
            writer.appendLine()
            partitioned.writeCreateStatement(writer, this)
        }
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
        primaryKeyColumnList.forEachIndexed { i, c -> if (i > 0) sql.append(", "); sql.appendIdentifier(Identifier.of(c)) }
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

    override fun toString(): String = "Table: ${identifier.qualifiedName}"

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

        fun autoIncrement(): ColumnExpression { column.type = "serial"; return this }
        fun bigAutoIncrement(): ColumnExpression { column.type = "bigserial"; return this }
        fun smallAutoIncrement(): ColumnExpression { column.type = "smallserial"; return this }

        /** A text default, escaped like `quote_literal` (Weasel spliced it between quotes; issue #1). */
        fun defaultValueByString(value: String): ColumnExpression = defaultValueByExpression(SqlLiterals.quoteLiteral(value))
        fun defaultValue(value: Int): ColumnExpression = defaultValueByExpression(value.toString())
        fun defaultValue(value: Long): ColumnExpression = defaultValueByExpression(value.toString())
        fun defaultValue(value: Double): ColumnExpression = defaultValueByExpression(value.toString())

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
