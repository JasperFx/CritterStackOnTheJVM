package net.jasperfx.marten.events

import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.ColumnValue
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.DuplicatedColumnType
import net.jasperfx.marten.storage.IdColumnType
import net.jasperfx.marten.storage.StoredMembers
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.flattened.ColumnMap
import net.jasperfx.projections.flattened.FlatTable
import net.jasperfx.projections.flattened.FlatTableColumn
import net.jasperfx.projections.flattened.FlatTableProjection
import net.jasperfx.projections.flattened.FlatTableStatement
import net.jasperfx.projections.flattened.StatementMap
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TableColumn
import java.util.IdentityHashMap

/**
 * What a [FlatTableProjection] implements to change the table the store builds from its declaration: an index, a
 * column's own type, a default, a check. Marten's `FlatTableProjection.Table` is the database's table itself, so its
 * projections do this in their constructor; here the projection's table is a declaration with no database in it.
 *
 * ```java
 * final class TestRecords extends FlatTableProjection implements ConfiguresFlatTable {
 *     @Override public void configureTable(Table table) {
 *         table.addIndex("ix_test_records", "year", "month");
 *     }
 * }
 * ```
 */
fun interface ConfiguresFlatTable {
    /**
     * Called once, when a store is built, with the columns of the declaration in place. What is added here is SQL
     * and names written in code: never a value from outside.
     */
    fun configureTable(table: Table)
}

/**
 * The flat table projections of one store as its database knows them (#50): for each, the table, one function per
 * projected event type, and how each value goes into its column. Compiled when the store is built, so a declaration
 * this store cannot carry out is refused there, and written once: a session only reads it.
 *
 * The names and the text of a function are Marten 10.7.0's (`FlatTableUpsertFunction`), so both runtimes migrate one
 * schema without seeing a change in it, with one difference: the text of a `setValue` is written as an escaped
 * literal, where Marten writes it between quotes as it is (JasperFx/marten#6466). For a text with no quote and no
 * backslash the two are the same.
 */
internal class FlatTables(private val options: StoreOptions, private val serializer: StoreSerializer) {
    private val members = StoredMembers(serializer, options.databaseSchemaName, options.duplicatedFieldEnumStorage)

    // By the declaration's own identity: a projection is one instance of its class
    private val tables = IdentityHashMap<FlatTable, CompiledFlatTable>()

    init {
        for (source in options.projections.all()) {
            if (source !is FlatTableProjection) continue
            source.configureForStore(options.databaseSchemaName, options.events.databaseSchemaName, options.events.streamIdentity)
            tables[source.table()] = CompiledFlatTable(source)
        }
        assertOneFunctionPerEventType()
    }

    /**
     * A function is named after its table and the event type's simple name, as Marten names it, so two event types can
     * have one name. Marten 10.7.0 then replaces the first function with the second and writes the first event type
     * with the second one's mapping, with no error (JasperFx/marten#6468); this store refuses the pair, by the owner's decision.
     */
    private fun assertOneFunctionPerEventType() {
        val taken = HashMap<String, Class<*>>()
        for (compiled in tables.values) for ((name, eventType) in compiled.functionNames) {
            val other = taken.put(name.qualifiedName, eventType) ?: continue
            throw InvalidProjectionException("The event types ${other.name} and ${eventType.name} are both written to ${compiled.table.identifier.qualifiedName} by a function " +
                "named ${name.qualifiedName}, which is the table's name and the event type's simple name. Give one of the classes another name, or a table of its own")
        }
    }

    /** Marten's `CreateSchemaObjects`: the table, then a function for each projected event type. */
    fun schemaObjects(projection: FlatTableProjection): List<SchemaObject> {
        val compiled = tables.getValue(projection.table())
        return listOf<SchemaObject>(compiled.table) + compiled.functions
    }

    /** The operation of the unit of work [statement] is: Marten's `SqlOperation`. */
    fun operationFor(table: FlatTable, eventType: Class<*>, statement: FlatTableStatement): StorageOperation {
        val compiled = tables[table] ?: throw IllegalStateException(
            "The table ${table.qualifiedName()} is not one of this store's flat tables: register its projection with the store")
        return when (statement) {
            is FlatTableStatement.Upsert -> FlatTableOperation(compiled.upserts.getValue(eventType), statement.parameterValues())
            is FlatTableStatement.Delete -> FlatTableOperation(compiled.delete, listOf(statement.primaryKeyValue()))
        }
    }

    private inner class CompiledFlatTable(projection: FlatTableProjection) {
        private val declared: FlatTable = projection.table()
        val table = Table(DbObjectName(Identifier.of(declared.schema()), Identifier.of(declared.name())))
        private val values = HashMap<TableColumn, ColumnWriter>()

        init {
            for (column in declared.columns()) {
                val expression = table.addColumn(column.name(), columnTypeOf(projection, column))
                if (column.isPrimaryKey) expression.asPrimaryKey()
                else if (!column.allowsNulls()) expression.notNull()
            }
            (projection as? ConfiguresFlatTable)?.configureTable(table)
            if (table.primaryKeyColumns.size != 1) throw InvalidProjectionException(
                "${projection.name()}: the table ${declared.qualifiedName()} has a primary key of ${table.primaryKeyColumns.size} columns once " +
                    "configureTable has run, and a flat table projection requires a single column primary key")
        }

        private val key: TableColumn = columnFor(table.primaryKeyColumns.single())

        /** The projected event types in the order they were declared. */
        private val maps: List<StatementMap<*>> = projection.handlers().filterIsInstance<StatementMap<*>>()

        val functionNames: List<Pair<DbObjectName, Class<*>>> = maps.map { functionNameOf(it) to it.eventType() }

        val functions: List<Function> = maps.map { map ->
            FlatTableUpsertFunction(functionNameOf(map), table, key, map.columnMaps().map { it to columnFor(it.columnName()) })
        }

        val upserts: Map<Class<*>, FlatTableSql> = maps.associate { map ->
            val writers = listOf(writerFor(key)) + map.columnMaps().filter { it.requiresInput() }.map { writerFor(columnFor(it.columnName())) }
            val sql = SqlText().append("select ").appendIdentifier(functionNameOf(map)).append("(")
            writers.forEachIndexed { i, writer -> if (i > 0) sql.append(", "); sql.appendFragment(writer.placeholder) }
            map.eventType() to FlatTableSql(sql.append(")").toString(), writers, returnsRows = true)
        }

        val delete: FlatTableSql = writerFor(key).let { writer ->
            val sql = SqlText().append("delete from ").appendIdentifier(table.identifier).append(" where ").appendIdentifier(key.identifier)
                .append(" = ").appendFragment(writer.placeholder)
            FlatTableSql(sql.toString(), listOf(writer), returnsRows = false)
        }

        // A nested event class gives a long name. PostgreSQL cuts a name over 63 bytes, and so finds Marten's
        // function by the whole name; this is the name the catalog holds
        private fun functionNameOf(map: StatementMap<*>) = DbObjectName(table.identifier.schema, Identifier.ofTruncated(map.functionName()))

        private fun columnFor(name: String): TableColumn = table.columnFor(name)
            ?: throw InvalidProjectionException("The table ${declared.qualifiedName()} has no column '$name' once configureTable has run, and an event type writes it") // sql-gate: an exception's message, not SQL

        /** One writer a column: every event type puts a value into it the same way. */
        private fun writerFor(column: TableColumn): ColumnWriter = values.getOrPut(column) {
            val valueType = declared.columnFor(column.name)?.valueType() ?: Any::class.java
            ColumnWriter("${declared.qualifiedName()}.${column.name}", column.type, valueType)
        }
    }

    /** How the values of one column are bound. */
    private inner class ColumnWriter(described: String, pgType: String, valueType: Class<*>) {
        private val held: ColumnValue

        init {
            val normalized = DuplicatedColumnType.normalize(pgType)
            val written = serializer.written(serializer.typeOf(valueType))
            val element = if (written.isArrayType || written.isCollectionLikeType) members.elementOf(written).rawClass else written.rawClass
            val isJson = (normalized == "jsonb" || normalized == "json") && written.rawClass != String::class.java
            held = ColumnValue("$described is", pgType, normalized, isJson, serializer, options.duplicatedFieldEnumStorage, element)
        }

        private val unwrap: ((Any) -> Any?)? = wrapperOf(valueType)?.second

        val placeholder: String get() = held.placeholder

        fun bind(builder: CommandBuilder, value: Any?) {
            val inner = if (value != null && unwrap != null) unwrap.invoke(value) else value
            held.bind(builder, serializer.unwrapped(inner))
        }
    }

    /**
     * The type of a column the declaration gives a JVM type: Weasel's `GetDatabaseType` for the .NET twin, an enum as
     * the store holds a duplicated enum, a wrapped id as what it wraps.
     */
    private fun columnTypeOf(projection: FlatTableProjection, column: FlatTableColumn): String {
        val type = column.valueType()
        wrapperOf(type)?.let { return it.first.sqlType }
        return members.columnTypeOf(serializer.typeOf(type), options.duplicatedFieldEnumStorage) ?: throw InvalidProjectionException(
            "${projection.name()}: the column ${column.name()} of ${projection.table().qualifiedName()} holds a ${type.name}, which has no " +
                "column type. Map a value of another type: map(columnName, valueType, function)")
    }

    /** The document id rule for a type around one value; the JDK's and Kotlin's own types wrap nothing. */
    private fun wrapperOf(type: Class<*>): Pair<IdColumnType, (Any) -> Any?>? =
        if (type.isPrimitive || type.isArray || type.name.startsWith("java.") || type.name.startsWith("kotlin.")) null else DocumentIdentity.wrapperOf(type)

    /** One statement of a flat table, with how each of its values is bound. */
    private class FlatTableSql(val text: String, val writers: List<ColumnWriter>, val returnsRows: Boolean)

    private class FlatTableOperation(private val sql: FlatTableSql, private val values: List<Any?>) : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append(sql.text) // sql-gate: written by CompiledFlatTable from identifiers and placeholders; the values are bound below
            for (i in values.indices) sql.writers[i].bind(builder, values[i])
        }

        override val returnsRows: Boolean get() = sql.returnsRows

        override fun toString(): String = sql.text
    }
}

/**
 * Marten 10.7.0's `FlatTableUpsertFunction`: the function that writes the values of one event type. An event type
 * that maps every column but the key makes its row or updates it; one that maps only some of them only updates a row
 * that is there, so it cannot make a row that breaks a not-null column it does not write (marten#4255).
 */
internal class FlatTableUpsertFunction(
    identifier: DbObjectName,
    private val table: Table,
    private val key: TableColumn,
    private val maps: List<Pair<ColumnMap, TableColumn>>,
) : Function(identifier) {
    /** Marten's `IsPartialMapping`, over the table as it is created: a column added in `configureTable` counts. */
    val isPartialMapping: Boolean = table.columns.any { column -> column !== key && maps.none { it.second === column } }

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        val body = body()
        val quote = dollarQuote(body)
        writer.appendLine()
        writer.append("CREATE OR REPLACE FUNCTION ").appendIdentifier(identifier).append("(").appendFragment(key.toFunctionArgumentDeclaration())
        for ((map, column) in maps) if (map.requiresInput()) writer.append(", ").appendFragment(column.toFunctionArgumentDeclaration())
        writer.append(") RETURNS void LANGUAGE plpgsql").appendLine()
        writer.append("AS ").appendFragment(quote).appendLine()
        writer.appendFragment(body)
        writer.appendFragment(quote).append(";").appendLine()
        writer.appendLine()
    }

    private fun body(): String {
        val writer = SqlText().append("BEGIN").appendLine()
        if (isPartialMapping) {
            writer.append("UPDATE ").appendIdentifier(table.identifier).append(" SET ")
            writeUpdates(writer)
            writer.appendLine()
            writer.append("  WHERE ").appendIdentifier(key.identifier).append(" = ").appendFragment(key.toArgumentName()).append(";").appendLine()
        } else {
            writer.append("INSERT INTO ").appendIdentifier(table.identifier).append(" (").appendIdentifier(key.identifier)
            for ((_, column) in maps) writer.append(", ").appendIdentifier(column.identifier)
            writer.append(") VALUES (").appendFragment(key.toArgumentName())
            for ((map, column) in maps) { writer.append(", "); writeInserted(writer, map, column) }
            writer.append(")").appendLine()
            writer.append("  ON CONFLICT ON CONSTRAINT ").appendIdentifier(Identifier.of(table.primaryKeyName)).appendLine()
            writer.append("  DO UPDATE SET ")
            writeUpdates(writer)
            writer.append(";").appendLine()
        }
        return writer.append("END;").appendLine().toString()
    }

    /**
     * `$function$`, or a longer tag when [body] holds that one: a `setValue` text may. The rule is
     * `pg_get_functiondef`'s own, so the definition read back from the catalog is the text written here.
     */
    private fun dollarQuote(body: String): String {
        var tag = "\$function"
        while (tag in body) tag += "x"
        return tag + "\$"
    }

    /** Marten's `ToInsertExpression`. A column that counts down starts at 0, not at -1, as in Marten. */
    private fun writeInserted(sql: SqlText, map: ColumnMap, column: TableColumn) {
        when (map) {
            is ColumnMap.Member -> {
                if (map.kind() == ColumnMap.Kind.DECREMENT) sql.append("-")
                sql.appendFragment(column.toArgumentName())
            }
            is ColumnMap.Increment -> sql.append("1")
            is ColumnMap.Decrement -> sql.append("0")
            is ColumnMap.SetString -> sql.appendEscapedLiteral(map.value())
            is ColumnMap.SetInt -> sql.appendNumber(map.value().toLong())
        }
    }

    /** Marten's `UpdateFieldSql` of each map. */
    private fun writeUpdates(sql: SqlText) {
        maps.forEachIndexed { i, (map, column) ->
            if (i > 0) sql.append(", ")
            sql.appendIdentifier(column.identifier).append(" = ")
            when (map) {
                is ColumnMap.Member -> {
                    when (map.kind()) {
                        ColumnMap.Kind.VALUE -> {}
                        ColumnMap.Kind.INCREMENT -> { writeCurrent(sql, column); sql.append(" + ") }
                        ColumnMap.Kind.DECREMENT -> { writeCurrent(sql, column); sql.append(" - ") }
                    }
                    sql.appendFragment(column.toArgumentName())
                }
                is ColumnMap.Increment -> { writeCurrent(sql, column); sql.append(" + 1") }
                is ColumnMap.Decrement -> { writeCurrent(sql, column); sql.append(" - 1") }
                is ColumnMap.SetString -> sql.appendEscapedLiteral(map.value())
                is ColumnMap.SetInt -> sql.appendNumber(map.value().toLong())
            }
        }
    }

    private fun writeCurrent(sql: SqlText, column: TableColumn) {
        sql.appendIdentifier(table.identifier.name).append(".").appendIdentifier(column.identifier)
    }
}
