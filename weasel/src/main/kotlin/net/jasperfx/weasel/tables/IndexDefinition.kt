package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.indexes.IndexDefinitionParser
import java.util.Locale

/**
 * A PostgreSQL index and its DDL: Weasel's `IndexDefinition`, for issue #5. Method, uniqueness, `NULLS NOT DISTINCT`,
 * sort and nulls order, collation, a mask around the columns (an operator class), `INCLUDE` columns, storage
 * parameters, tablespace and a partial-index predicate, and the three-step concurrent build on a partitioned table.
 *
 * What is SQL and what is a name (issue #1):
 *  - the index, table, schema, `INCLUDE` columns, collation, tablespace, custom access method and storage parameter
 *    names are names, written through [Identifier];
 *  - an entry of [columns] that the parent table declares, or that is a plain name, is a column name; anything else
 *    (`lower(name)`, `data ->> 'Name'`, `(data -> 'RoleIds')`) is an expression the developer wrote, as are [mask]
 *    and [predicate]: SQL by contract, written with [SqlText.appendFragment];
 *  - a storage parameter value is a literal, escaped like `quote_literal`.
 *
 * Issue #6 adds the read-back half: [parse] reads `pg_get_indexdef`, [canonicizeDdl] normalizes DDL, [matches]
 * compares an expected index with an actual one (an invalid index never matches, [isValidInDatabase]) and
 * [writeDropStatement] removes one.
 */
open class IndexDefinition : TableIndex {
    private var declaredName: Identifier? = null
    private var customIndexMethod: String? = null

    /** An index with a name the developer chose (surrounding double quotes are removed, as Weasel's `Unquote`). */
    constructor(name: String) {
        declaredName = Identifier.of(unquote(name))
    }

    /** For an index whose name is derived ([deriveIndexName]), such as a full-text index. */
    protected constructor()

    /** The declared name, or the derived one, clipped as PostgreSQL clips it. */
    override var name: Identifier
        get() = declaredName ?: Identifier.ofTruncated(deriveIndexName())
        set(value) { declaredName = value }

    /** Forget a name that was set, so [name] is the derived one again: Weasel's `Name = null`. */
    protected fun resetName() { declaredName = null }

    /** The name of an index constructed without one. */
    protected open fun deriveIndexName(): String =
        throw UnsupportedOperationException("This index has no name: construct it with one")

    /** The access method. */
    var method: IndexMethod = IndexMethod.BTREE

    /** An access method [IndexMethod] does not list (setting it sets [method] to [IndexMethod.CUSTOM]). */
    var customMethod: String?
        get() = if (method == IndexMethod.CUSTOM) customIndexMethod ?: IndexMethod.CUSTOM.sql else null
        set(value) {
            method = IndexMethod.CUSTOM
            customIndexMethod = value
        }

    /** The sort order of a btree index's columns or expression. Ignored by other methods. */
    var sortOrder: SortOrder = SortOrder.ASC

    /** The nulls order of a btree index's columns or expression. Ignored by other methods. */
    var nullsSortOrder: NullsSortOrder = NullsSortOrder.NONE

    /** `CREATE UNIQUE INDEX`. Turning it off turns [nullsNotDistinct] off too. */
    var isUnique: Boolean = false
        set(value) {
            field = value
            if (!value) nullsNotDistinct = false
        }

    /** `NULLS NOT DISTINCT` on a unique index (PostgreSQL 15+). */
    var nullsNotDistinct: Boolean = false

    /**
     * Build without blocking writes (`CREATE INDEX CONCURRENTLY`). Such a statement cannot run inside a transaction
     * block, so the DDL is wrapped in [INDEX_CREATION_BEGIN_COMMENT] / [INDEX_CREATION_END_COMMENT] for the migrator
     * to run it as a command of its own.
     */
    var isConcurrent: Boolean = false

    /** The columns, or expressions, indexed. */
    open var columns: List<String> = emptyList()

    /** `INCLUDE (…)` columns. */
    var includeColumns: List<String> = emptyList()

    /** SQL around the columns, `?` standing for them: `? jsonb_path_ops`. */
    var mask: String? = null

    /** The tablespace (a name). */
    var tableSpace: String? = null

    /** The predicate of a partial index: SQL, written as `WHERE (predicate)`. */
    var predicate: String? = null

    /** The collation of the columns or expression (a name). */
    var collation: String? = null

    /** `WITH (name = 'value', …)`, in insertion order. Names are lower-cased, as PostgreSQL folds an unquoted name. */
    val storageParameters: MutableMap<String, Any> = LinkedHashMap()

    /** The `fillfactor` storage parameter. */
    var fillFactor: Int?
        get() = storageParameters["fillfactor"] as? Int
        set(value) {
            if (value == null) storageParameters.remove("fillfactor") else storageParameters["fillfactor"] = value
        }

    /** Index these columns (or expressions). */
    fun againstColumns(vararg columns: String): IndexDefinition {
        this.columns = columns.toList()
        return this
    }

    /** A gin index with the `jsonb_path_ops` operator class. */
    fun toGinWithJsonbPathOps() {
        method = IndexMethod.GIN
        mask = "? jsonb_path_ops"
    }

    /**
     * Weasel's `ToDDL`: the single statement, concurrent when [isConcurrent] (then wrapped in the creation markers).
     * Statement order follows PostgreSQL's grammar: `INCLUDE`, `NULLS NOT DISTINCT`, `WITH`, `TABLESPACE`, `WHERE`.
     */
    fun toDDL(parent: Table): String = writeOneStatement(parent, isConcurrent)

    /** Weasel's `ToCreateSql(Table)`: as [buildCreateSql] with [isConcurrent]. */
    fun toCreateSql(parent: Table): String = buildCreateSql(parent, isConcurrent)

    /**
     * The [TableIndex] contract, as [Table] uses it: [concurrently] *allows* a concurrent build (Weasel's
     * `allowConcurrentIndexes`), and the index builds concurrently only when it [isConcurrent] too. Creating a table
     * passes `true` (an index marked concurrent stays so); a caller that must build in place passes `false`.
     */
    override fun toCreateSql(parent: Table, concurrently: Boolean): String = buildCreateSql(parent, concurrently && isConcurrent)

    /**
     * Weasel's `ToCreateSql(Table, bool)`: the DDL that builds this index, concurrently or not as the caller decides
     * whatever [isConcurrent] says. Usually one statement, identical to [toDDL]. A concurrent build on a partitioned
     * table is three steps (PostgreSQL refuses `CREATE INDEX CONCURRENTLY` on a partitioned parent): the parent index
     * `ON ONLY` the parent, then per partition a guarded drop of any leftover child, a concurrent build of the child
     * and `ALTER INDEX … ATTACH PARTITION` (weasel#494).
     */
    fun buildCreateSql(parent: Table, concurrently: Boolean): String = when {
        !concurrently -> writeOneStatement(parent, false)
        parent.partitioning != null -> partitionedConcurrentDdl(parent)
        else -> writeOneStatement(parent, true)
    }

    private fun writeOneStatement(parent: Table, concurrently: Boolean): String {
        val sql = SqlText()
        if (concurrently) sql.append("--WEASEL_INDEX_CREATION_BEGIN").appendLine()
        writeCreateStatement(sql, parent, name, parent.identifier, concurrently, onlyParent = false)
        if (concurrently) sql.appendLine().append("--WEASEL_INDEX_CREATION_END")
        return sql.toString()
    }

    private fun partitionedConcurrentDdl(parent: Table): String {
        val sql = SqlText()
        val schema = parent.identifier.schema

        // Metadata only, and deliberately not concurrent: nothing is scanned, so nothing is blocked
        writeCreateStatement(sql, parent, name, parent.identifier, concurrently = false, onlyParent = true)
        sql.appendLine()

        for (partition in parent.partitioning!!.partitionTableNames(parent)) {
            val child = DbObjectName(schema, Identifier.ofTruncated(childIndexName(parent, partition)))

            // A run that stopped partway leaves this partition's index behind, unattached; rebuilt, not adopted
            sql.append("--WEASEL_INDEX_CREATION_BEGIN").appendLine()
            sql.append("DROP INDEX CONCURRENTLY IF EXISTS ").appendIdentifier(child).append(";").appendLine()
            sql.append("--WEASEL_INDEX_CREATION_END").appendLine()

            // The markers put the concurrent build in a command of its own: it cannot run in a transaction block
            sql.append("--WEASEL_INDEX_CREATION_BEGIN").appendLine()
            writeCreateStatement(sql, parent, child.name, DbObjectName(schema, Identifier.of(partition)), concurrently = true, onlyParent = false)
            sql.appendLine()
            sql.append("--WEASEL_INDEX_CREATION_END").appendLine()

            sql.append("ALTER INDEX ").appendIdentifier(DbObjectName(schema, name)).append(" ATTACH PARTITION ")
                .appendIdentifier(child).append(";").appendLine()
        }
        return sql.toString()
    }

    /**
     * One `CREATE INDEX` statement, with the name, the target table, the concurrency and the `ONLY` qualifier given
     * rather than taken from this definition (they vary for the partitions of a concurrent partitioned build).
     */
    private fun writeCreateStatement(sql: SqlText, parent: Table, indexName: Identifier, table: DbObjectName, concurrently: Boolean, onlyParent: Boolean) {
        sql.append("CREATE ")
        if (isUnique) sql.append("UNIQUE ")
        sql.append("INDEX ")
        if (concurrently) sql.append("CONCURRENTLY ")
        sql.appendIdentifier(indexName).append(" ON ")
        if (onlyParent) sql.append("ONLY ")
        sql.appendIdentifier(table).append(" USING ")
        if (method == IndexMethod.CUSTOM) sql.appendIdentifier(Identifier.of(customMethod!!)) else sql.appendFragment(method.sql)
        sql.append(" ")
        writeCorrectedExpression(sql, parent)

        if (includeColumns.isNotEmpty()) {
            sql.append(" INCLUDE (")
            includeColumns.forEachIndexed { i, c ->
                if (i > 0) sql.append(", ")
                sql.appendIdentifier(parent.columnFor(c)?.identifier ?: Identifier.of(c))
            }
            sql.append(")")
        }

        if (nullsNotDistinct) {
            if (!isUnique) throw UnsupportedOperationException("Cannot use NullsNotDistinct with non unique index")
            sql.append(" NULLS NOT DISTINCT")
        }

        if (storageParameters.isNotEmpty()) {
            sql.append(" WITH (")
            var first = true
            for ((key, value) in storageParameters) {
                if (!first) sql.append(", ")
                first = false
                sql.appendIdentifier(Identifier.of(key.lowercase(Locale.ROOT))).append("=").appendEscapedLiteral(value.toString())
            }
            sql.append(")")
        }

        val space = tableSpace
        if (!space.isNullOrEmpty()) sql.append(" TABLESPACE ").appendIdentifier(Identifier.of(space))

        val where = predicate
        if (!where.isNullOrEmpty()) sql.append(" WHERE (").appendFragment(where).append(")")

        sql.append(";")
    }

    /** `(columns [COLLATE c] [DESC] [NULLS …])`: Weasel's `correctedExpression`. */
    private fun writeCorrectedExpression(sql: SqlText, parent: Table) {
        check(columns.isNotEmpty()) { "IndexDefinition requires at least one field" }

        val list = SqlText()
        columns.forEachIndexed { i, c ->
            if (i > 0) list.append(", ")
            writeColumn(list, c, parent)
        }

        val expression = SqlText()
        val around = mask
        if (!around.isNullOrEmpty()) {
            around.split('?').forEachIndexed { i, part ->
                if (i > 0) expression.appendFragment(list.toString())
                expression.appendFragment(part)
            }
        } else {
            expression.appendFragment(list.toString())
        }

        val collate = collation
        if (!collate.isNullOrEmpty()) expression.append(" COLLATE ").appendIdentifier(Identifier.of(collate))

        if (method == IndexMethod.BTREE) {
            // ASC is the default, NULLS LAST the default for ASC, NULLS FIRST the default for DESC: none is written
            when {
                sortOrder == SortOrder.ASC && nullsSortOrder == NullsSortOrder.FIRST -> expression.append(" NULLS FIRST")
                sortOrder == SortOrder.DESC && nullsSortOrder != NullsSortOrder.LAST -> expression.append(" DESC")
                sortOrder == SortOrder.DESC && nullsSortOrder == NullsSortOrder.LAST -> expression.append(" DESC NULLS LAST")
                else -> {}
            }
        }

        // PostgreSQL requires a unique index on a partitioned table to include every partitioning column
        val partitioning = parent.partitioning
        if (isUnique && partitioning != null) {
            for (partitionColumn in partitioning.columns) {
                if (columns.none { it.equals(partitionColumn, ignoreCase = true) }) {
                    expression.append(", ")
                    writeColumn(expression, partitionColumn, parent)
                }
            }
        }

        sql.append("(").appendFragment(expression.toString()).append(")")
    }

    /**
     * A column the parent declares is written as that column's name (whatever case it was given in). Otherwise a
     * plain name is a column name: kept as given on a table that preserves identifier case, and folded to lower case
     * on one that does not, as PostgreSQL folds the unquoted name Weasel writes (weasel#382). Anything else is an
     * expression the developer wrote.
     */
    private fun writeColumn(sql: SqlText, column: String, parent: Table) {
        val declared = parent.columnFor(column)
        when {
            declared != null -> sql.appendIdentifier(declared.identifier)
            PLAIN_NAME.matches(column) ->
                sql.appendIdentifier(Identifier.of(if (parent.preserveIdentifierCase) column else column.lowercase(Locale.ROOT)))
            else -> sql.appendFragment(column)
        }
    }

    /**
     * The name of the index built on one partition before it is attached: `{index}_{suffix}`, the suffix being the
     * partition's name without the parent's `{table}_` prefix. Deterministic, so a rerun finds what a failed run left.
     * Kept within 63 characters by shortening the index name (ending it in a hash), never the suffix that tells
     * partitions apart.
     */
    internal fun childIndexName(parent: Table, partitionTableName: String): String {
        val prefix = parent.identifier.name.value.lowercase(Locale.ROOT) + "_"
        val suffix = if (partitionTableName.startsWith(prefix, ignoreCase = true)) partitionTableName.substring(prefix.length) else partitionTableName

        val indexName = name.value
        val childName = indexName + "_" + suffix
        if (childName.length <= Identifier.MAX_BYTES) return childName

        // Room for at least one character of the index name ahead of its hash
        val room = Identifier.MAX_BYTES - suffix.length - 1
        return if (room > 5) shorten(indexName, room) + "_" + suffix else shorten(childName)
    }

    override fun toString(): String = "IndexDefinition: " + name.value

    // ------------------------------------------------------------------ issue #6: introspection and deltas

    /**
     * False when the database holds this index but has marked it invalid (`pg_index.indisvalid`): Weasel's
     * `IsValidInDatabase`. Only ever set on an index read back from the database; an index in a model is valid by
     * construction. PostgreSQL leaves an index invalid when `CREATE INDEX CONCURRENTLY` fails partway, and a
     * partitioned parent index built in three steps is invalid until its last partition's index is attached
     * (weasel#494, weasel#503). The planner ignores an invalid index, so [matches] reports it as drift.
     */
    var isValidInDatabase: Boolean = true

    /** The `(columns …)` part of the DDL, as [writeCorrectedExpression] writes it: Weasel's `correctedExpression`. */
    private fun correctedExpression(parent: Table): String = SqlText().also { writeCorrectedExpression(it, parent) }.toString()

    /**
     * Whether [actual], read back from the database, is this index: Weasel's `IndexDefinition.Matches`. Both are
     * written as DDL against [parent] and compared through [canonicizeDdl]. An index the database holds but has
     * marked invalid never matches ([isValidInDatabase]): the delta drops and recreates it (weasel#503).
     */
    open fun matches(actual: IndexDefinition, parent: Table): Boolean {
        if (!actual.isValidInDatabase) return false
        alignMask(actual, parent)
        return canonicizeDdl(this, parent) == canonicizeDdl(actual, parent)
    }

    /** As [matches], throwing with both canonical forms when they differ: Weasel's `AssertMatches`. */
    fun assertMatches(actual: IndexDefinition, parent: Table) {
        alignMask(actual, parent)
        val expectedSql = canonicizeDdl(this, parent)
        val actualSql = canonicizeDdl(actual, parent)
        if (expectedSql != actualSql) {
            throw AssertionError("Index did not match, expected\n$expectedSql\nbut got:\n$actualSql")
        }
    }

    /** Weasel's legacy step in `Matches`: an actual mask equal to the expected expression loses its sort order. */
    private fun alignMask(actual: IndexDefinition, parent: Table) {
        val expectedExpression = correctedExpression(parent)
        if (actual.mask == expectedExpression) actual.mask = IndexDefinitionParser.removeSortOrder(expectedExpression).expression
    }

    /**
     * `drop index [concurrently] if exists schema.name;`: Weasel's `WriteDropIndex`, what the table delta writes to
     * remove or replace this index. Concurrent when [isConcurrent], as Weasel does; a concurrent drop cannot run in a
     * transaction block, so it is wrapped in [INDEX_CREATION_BEGIN_COMMENT] / [INDEX_CREATION_END_COMMENT] for the
     * migrator to run it as a command of its own (Weasel wrote it bare). PostgreSQL cannot drop the index of a
     * partitioned table concurrently, so on one the drop is a plain one.
     */
    open fun writeDropStatement(parent: Table, writer: SqlText) {
        val concurrently = isConcurrent && parent.partitioning == null
        if (concurrently) writer.append("--WEASEL_INDEX_CREATION_BEGIN").appendLine()
        writer.append("drop index ")
        if (concurrently) writer.append("concurrently ")
        writer.append("if exists ").appendIdentifier(DbObjectName(parent.identifier.schema, name)).append(";").appendLine()
        if (concurrently) writer.append("--WEASEL_INDEX_CREATION_END").appendLine()
    }

    companion object {
        /**
         * An index read back from `pg_get_indexdef` (`CREATE [UNIQUE] INDEX name ON [ONLY] schema.table [USING method]
         * (…) [INCLUDE (…)] [NULLS [NOT] DISTINCT] [WITH (…)] [TABLESPACE …] [WHERE …]`): Weasel's
         * `IndexDefinition.Parse`. The result is meant for [matches]: its columns are the catalog's expressions,
         * canonicalized, and are written back as SQL fragments.
         */
        @JvmStatic
        fun parse(definition: String): IndexDefinition = IndexDefinitionParser.parse(definition)

        /**
         * Weasel's `CanonicizeDdl(index, parent)`: the index's DDL against [parent], normalized for comparison
         * (schema prefixes, whitespace, parentheses, the casts PostgreSQL adds, case).
         */
        @JvmStatic
        fun canonicizeDdl(index: IndexDefinition, parent: Table): String =
            canonicizeDdl(index.toDDL(parent), parent.identifier.schema.value)

        /** Weasel's `CanonicizeDdl(sql, schema)`. */
        @JvmStatic
        fun canonicizeDdl(sql: String, schema: String): String = IndexDefinitionParser.canonicizeDdl(sql, schema)

        /** Weasel's `CanonicizeCast`: `expr::type` as `CAST(expr as type)`, anything else unchanged. */
        @JvmStatic
        fun canonicizeCast(column: String): String = IndexDefinitionParser.canonicizeCast(column)

        /** Opens a concurrent build's command in a migration script. */
        const val INDEX_CREATION_BEGIN_COMMENT: String = "--WEASEL_INDEX_CREATION_BEGIN"

        /** Closes a concurrent build's command in a migration script. */
        const val INDEX_CREATION_END_COMMENT: String = "--WEASEL_INDEX_CREATION_END"

        private val PLAIN_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** Weasel's `SchemaUtils.Unquote`: `"name"` → `name`, an embedded `""` → `"`. */
        @JvmStatic
        fun unquote(name: String): String =
            if (name.length >= 2 && name.startsWith('"') && name.endsWith('"')) name.substring(1, name.length - 1).replace("\"\"", "\"")
            else name

        /**
         * Weasel's `PostgresqlIdentifier.Shorten`: a name over [maxLength] characters is cut to `maxLength - 5` and
         * ended in `_` and a 4-hex-digit FNV-1a hash of the whole name, so it stays distinct and deterministic.
         */
        @JvmStatic
        @JvmOverloads
        fun shorten(name: String, maxLength: Int = Identifier.MAX_BYTES): String {
            if (name.length <= maxLength) return name
            var hash = 2166136261u
            for (c in name) {
                hash = hash xor c.code.toUInt()
                hash *= 16777619u
            }
            return name.substring(0, maxLength - 5) + "_" + String.format(Locale.ROOT, "%04x", (hash and 0xFFFFu).toInt())
        }
    }
}
