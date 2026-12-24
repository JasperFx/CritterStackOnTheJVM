package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.CascadeAction
import net.jasperfx.weasel.schema.SchemaUtils

/** A foreign key that cannot be widened to match its linked table's primary key: Weasel's `InvalidForeignKeyException`. */
class InvalidForeignKeyException(message: String) : RuntimeException(message)

/**
 * A foreign key: Weasel's `ForeignKey` (with `ForeignKeyBase`), its DDL and the pure-text parse of a definition. Open,
 * as Weasel's is: Marten subclasses it, and a subclass still compares equal to a plain key read from the catalog.
 */
open class ForeignKey(name: String) {
    /** The constraint name, unquoted if the caller delimited it. A generated name is clipped like PostgreSQL clips it. */
    var name: Identifier = Identifier.ofTruncated(SchemaUtils.unquote(name))

    var columnNames: List<String> = emptyList()
    var linkedNames: List<String> = emptyList()
    var linkedTable: DbObjectName? = null
    var onDelete: CascadeAction = CascadeAction.NO_ACTION
    var onUpdate: CascadeAction = CascadeAction.NO_ACTION

    /** Give the constraint this name: Weasel's `Name` setter, for a name the application chose. Never clipped. */
    fun named(name: String): ForeignKey {
        this.name = Identifier.of(SchemaUtils.unquote(name))
        return this
    }

    /** Weasel's `LinkColumns`: one more column pair. */
    fun linkColumns(columnName: String, referencedName: String) {
        columnNames = columnNames + columnName
        linkedNames = linkedNames + referencedName
    }

    /**
     * `ALTER TABLE … ADD CONSTRAINT … FOREIGN KEY(…) REFERENCES …(…)` with its cascade clauses, laid out exactly as
     * Weasel writes it: each cascade clause follows the closing parenthesis directly and ends its own line, and the
     * `;` closes the statement on the next.
     */
    fun writeAddStatement(parent: Table, writer: SqlText) {
        val linked = requireNotNull(linkedTable) { "Foreign key ${name.value} has no linked table" }
        writer.append("ALTER TABLE ").appendIdentifier(parent.identifier).appendLine()
        writer.append("ADD CONSTRAINT ").appendIdentifier(name).append(" FOREIGN KEY(")
        writeNames(writer, columnNames)
        writer.append(")").appendLine()
        writer.append("REFERENCES ").appendIdentifier(linked).append("(")
        writeNames(writer, linkedNames)
        writer.append(")")
        writeCascadeAction(writer, true, onDelete)
        writeCascadeAction(writer, false, onUpdate)
        writer.append(";").appendLine()
    }

    /**
     * The add statement inside `DO $do$ … EXCEPTION WHEN duplicate_object THEN NULL; END $do$;` (weasel#681), so a
     * re-run creation script passes a constraint that already exists. The migration path uses the unguarded form.
     */
    fun writeGuardedAddStatement(parent: Table, writer: SqlText) {
        writer.append("DO \$do\$").appendLine()
        writer.append("BEGIN").appendLine()
        writeAddStatement(parent, writer)
        writer.append("EXCEPTION").appendLine()
        writer.append("    WHEN duplicate_object THEN NULL;").appendLine()
        writer.append("END").appendLine()
        writer.append("\$do\$;").appendLine()
    }

    /** `ALTER TABLE … DROP CONSTRAINT IF EXISTS …;` */
    fun writeDropStatement(parent: Table, writer: SqlText) {
        writer.append("ALTER TABLE ").appendIdentifier(parent.identifier).append(" DROP CONSTRAINT IF EXISTS ")
            .appendIdentifier(name).append(";").appendLine()
    }

    fun toDDL(parent: Table): String = SqlText().also { writeAddStatement(parent, it) }.toString()

    /**
     * Read a `pg_get_constraintdef` definition: `FOREIGN KEY (a, b) REFERENCES t(x, y) ON DELETE … ON UPDATE …`.
     * Quotes are stripped from every name; an unqualified table is in [schema]. Weasel's `ForeignKey.Parse`.
     */
    @JvmOverloads
    fun parse(definition: String, schema: String = "public") {
        val open1 = definition.indexOf('(')
        val closed1 = definition.indexOf(')')
        columnNames = names(definition.substring(open1 + 1, closed1))
        val open2 = definition.indexOf('(', closed1)
        val closed2 = definition.indexOf(')', open2)
        linkedNames = names(definition.substring(open2 + 1, closed2))
        val tableStart = definition.indexOf("REFERENCES", ignoreCase = true) + "REFERENCES".length
        var tableName = definition.substring(tableStart, open2).trim().replace("\"", "")
        if (!tableName.contains('.')) tableName = schema + "." + tableName
        linkedTable = SchemaUtils.parseObjectName(tableName)
        onDelete = cascade(definition, "ON DELETE")
        onUpdate = cascade(definition, "ON UPDATE")
    }

    /**
     * Weasel's `TryToCorrectForLink`: widen this key to the linked table's whole primary key (Marten's conjoined
     * tenancy adds `tenant_id`), keeping the first column where it is. Each list is read once and published in one
     * assignment, so parallel migrations over the same model cannot double a column.
     */
    fun tryToCorrectForLink(parentTable: Table, linkedTable: Table) {
        var linked = linkedNames
        if (linked.size != linkedTable.primaryKeyColumns.size) {
            linked = (linked + linkedTable.primaryKeyColumns).distinct()
            linkedNames = linked
        }

        var columns = columnNames
        if (columns.size != linked.size) {
            for (i in 1 until linked.size) {
                val columnName = linked[i]
                if (parentTable.columnFor(columnName) != null) {
                    columns = columns + columnName
                } else {
                    throw InvalidForeignKeyException(
                        "Cannot make a foreign key relationship from ${parentTable.identifier}(${columns.joinToString(", ")}) to ${linkedTable.identifier}(${linked.joinToString(", ")}) ")
                }
            }
            columnNames = columns
        }
    }

    /**
     * Structural equality, Weasel's `ForeignKeyBase.Equals`: name, columns and linked columns (ordinal), linked table
     * and both cascade actions. Any two [ForeignKey]s compare, subclasses included.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ForeignKey) return false
        return name.value == other.name.value && columnNames == other.columnNames && linkedNames == other.linkedNames &&
            linkedTable == other.linkedTable && onDelete == other.onDelete && onUpdate == other.onUpdate
    }

    /** Name, linked table and cascades; the column lists are left out, as Weasel leaves them out. */
    override fun hashCode(): Int {
        var hash = name.value.hashCode()
        hash = 31 * hash + (linkedTable?.hashCode() ?: 0)
        hash = 31 * hash + onDelete.hashCode()
        return 31 * hash + onUpdate.hashCode()
    }

    override fun toString(): String = "ForeignKey: " + name.value

    private fun writeNames(writer: SqlText, names: List<String>) {
        names.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(Identifier.of(c)) }
    }

    private fun names(list: String) = list.split(',').map { it.trim().trim('"') }

    private fun cascade(definition: String, prefix: String): CascadeAction = when {
        definition.contains("$prefix CASCADE", ignoreCase = true) -> CascadeAction.CASCADE
        definition.contains("$prefix RESTRICT", ignoreCase = true) -> CascadeAction.RESTRICT
        definition.contains("$prefix SET NULL", ignoreCase = true) -> CascadeAction.SET_NULL
        definition.contains("$prefix SET DEFAULT", ignoreCase = true) -> CascadeAction.SET_DEFAULT
        else -> CascadeAction.NO_ACTION
    }

    private fun writeCascadeAction(writer: SqlText, onDelete: Boolean, action: CascadeAction) {
        if (action == CascadeAction.NO_ACTION) return
        if (onDelete) writer.append("ON DELETE") else writer.append("ON UPDATE")
        when (action) {
            CascadeAction.CASCADE -> writer.append(" CASCADE")
            CascadeAction.RESTRICT -> writer.append(" RESTRICT")
            CascadeAction.SET_DEFAULT -> writer.append(" SET DEFAULT")
            CascadeAction.SET_NULL -> writer.append(" SET NULL")
            CascadeAction.NO_ACTION -> {}
        }
        writer.appendLine()
    }
}
