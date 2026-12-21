package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.CascadeAction

/** A foreign key: Weasel's `ForeignKey`, its DDL. */
class ForeignKey(name: String) {
    /** The constraint name. A generated name is clipped like PostgreSQL clips it. */
    var name: Identifier = Identifier.ofTruncated(name)

    var columnNames: List<String> = emptyList()
    var linkedNames: List<String> = emptyList()
    var linkedTable: DbObjectName? = null
    var onDelete: CascadeAction = CascadeAction.NO_ACTION
    var onUpdate: CascadeAction = CascadeAction.NO_ACTION

    /** `ALTER TABLE … ADD CONSTRAINT … FOREIGN KEY(…) REFERENCES …(…)` with its cascade clauses. */
    fun writeAddStatement(parent: Table, writer: SqlText) {
        val linked = requireNotNull(linkedTable) { "Foreign key ${name.value} has no linked table" }
        writer.append("ALTER TABLE ").appendIdentifier(parent.identifier).appendLine()
        writer.append("ADD CONSTRAINT ").appendIdentifier(name).append(" FOREIGN KEY(")
        columnNames.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(Identifier.of(c)) }
        writer.append(")").appendLine()
        writer.append("REFERENCES ").appendIdentifier(linked).append("(")
        linkedNames.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(Identifier.of(c)) }
        writer.append(")")
        writeCascadeAction(writer, true, onDelete)
        writeCascadeAction(writer, false, onUpdate)
        writer.append(";").appendLine()
    }

    /** The add statement inside `DO $do$ … EXCEPTION WHEN duplicate_object THEN NULL; END $do$;`, as Weasel writes it. */
    fun writeGuardedAddStatement(parent: Table, writer: SqlText) {
        writer.append("DO \$do\$").appendLine()
        writer.append("BEGIN").appendLine()
        writeAddStatement(parent, writer)
        writer.append("EXCEPTION").appendLine()
        writer.append("    WHEN duplicate_object THEN NULL;").appendLine()
        writer.append("END").appendLine()
        writer.append("\$do\$;").appendLine()
    }

    /**
     * Read a `pg_get_constraintdef` definition: `FOREIGN KEY (a, b) REFERENCES t(x, y) ON DELETE … ON UPDATE …`.
     * An unqualified table is in [schema]. Weasel's `ForeignKey.Parse`, kept here because it is pure text.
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
        val tableName = definition.substring(tableStart, open2).trim().replace("\"", "")
        linkedTable = DbObjectName.parse(tableName, schema)
        onDelete = cascade(definition, "ON DELETE")
        onUpdate = cascade(definition, "ON UPDATE")
    }

    private fun names(list: String) = list.split(',').map { it.trim().trim('"') }

    private fun cascade(definition: String, prefix: String): CascadeAction = when {
        definition.contains("$prefix CASCADE", ignoreCase = true) -> CascadeAction.CASCADE
        definition.contains("$prefix RESTRICT", ignoreCase = true) -> CascadeAction.RESTRICT
        definition.contains("$prefix SET NULL", ignoreCase = true) -> CascadeAction.SET_NULL
        definition.contains("$prefix SET DEFAULT", ignoreCase = true) -> CascadeAction.SET_DEFAULT
        else -> CascadeAction.NO_ACTION
    }

    fun toDDL(parent: Table): String = SqlText().also { writeAddStatement(parent, it) }.toString()

    private fun writeCascadeAction(writer: SqlText, onDelete: Boolean, action: CascadeAction) {
        if (action == CascadeAction.NO_ACTION) return
        writer.appendLine()
        writer.append(if (onDelete) "ON DELETE" else "ON UPDATE") // sql-gate: one of two literals
        when (action) {
            CascadeAction.CASCADE -> writer.append(" CASCADE")
            CascadeAction.RESTRICT -> writer.append(" RESTRICT")
            CascadeAction.SET_DEFAULT -> writer.append(" SET DEFAULT")
            CascadeAction.SET_NULL -> writer.append(" SET NULL")
            CascadeAction.NO_ACTION -> {}
        }
    }
}
