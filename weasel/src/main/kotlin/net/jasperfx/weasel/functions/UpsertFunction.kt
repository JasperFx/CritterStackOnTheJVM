package net.jasperfx.weasel.functions

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TableColumn

/**
 * Weasel's `UpsertFunction`: a plpgsql function that inserts a row of [table] or, on its primary key, updates
 * [columns]. DDL only. Arguments are the key columns then [columns], each `p_<column>`; the layout is Weasel's.
 */
class UpsertFunction(identifier: DbObjectName, private val table: Table, vararg columns: String) : Function(identifier) {
    private val columns: List<String> = columns.toList()

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        val pkColumns = table.primaryKeyColumns.map { columnFor(it) }
        val updated = columns.map { columnFor(it) }
        val all = pkColumns + updated

        writer.appendLine()
        writer.append("CREATE OR REPLACE FUNCTION ").appendIdentifier(identifier).append("(")
        all.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendFragment(c.toFunctionArgumentDeclaration()) }
        writer.append(") RETURNS void LANGUAGE plpgsql").appendLine()
        writer.append("AS \$function\$").appendLine()
        writer.append("DECLARE").appendLine()
        writer.append("  final_version uuid;").appendLine()
        writer.append("BEGIN").appendLine()
        writer.append("INSERT INTO ").appendIdentifier(table.identifier).append(" (")
        all.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(c.identifier) }
        writer.append(") VALUES (")
        all.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendFragment(c.toArgumentName()) }
        writer.append(")").appendLine()
        writer.append("  ON CONFLICT ON CONSTRAINT ").appendIdentifier(Identifier.of(table.primaryKeyName)).appendLine()
        writer.append("  DO UPDATE SET ")
        updated.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendFragment(c.toFunctionUpdate()) }
        writer.append(";").appendLine()
        writer.append("END;").appendLine()
        writer.append("\$function\$;").appendLine()
        writer.appendLine()
    }

    private fun columnFor(name: String): TableColumn =
        requireNotNull(table.columnFor(name)) { "Column $name does not exist in table ${table.identifier.qualifiedName}" }
}
