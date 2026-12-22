package net.jasperfx.interop

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.tables.Table
import java.sql.Connection

/**
 * Every table, function and sequence of one schema, read back through weasel's own introspection
 * (`Table.fetchExisting`, `Function.fetchExisting`): the schema as weasel's model holds it.
 *
 * It is what the parity checks compare with, and, until the JVM store has schema objects of its own
 * ([JvmStoreSchema]), a stand-in for them: the model of a schema .NET Marten created is written back out as weasel's
 * DDL into a second schema, and .NET Marten is asked whether it would change anything there.
 */
class SchemaSnapshot private constructor(
    val schema: String,
    val tables: List<Table>,
    val functions: List<Function>,
    val sequences: List<Sequence>,
) {
    val objects: List<SchemaObject> get() = tables + functions + sequences

    /** `table mt_events`, `function mt_quick_append_events`, `sequence mt_events_sequence`: schema-free, to compare two schemas. */
    val names: Set<String>
        get() = tables.mapTo(LinkedHashSet()) { "table " + it.identifier.name.value } +
            functions.map { "function " + it.identifier.name.value } +
            sequences.map { "sequence " + it.identifier.name.value }

    /**
     * The same objects addressed in [target]: tables and the foreign keys between them move, a function's source has
     * the schema name replaced where it stands as a whole word (Marten's function bodies qualify every table), and a
     * sequence is renamed. Mutates the tables: read the snapshot again to keep one in the old schema.
     */
    fun movedTo(target: String): SchemaSnapshot {
        val oldName = Regex("\\b" + Regex.escape(schema) + "\\b")
        for (table in tables) table.moveToSchema(target)
        val movedFunctions = functions.map { fn -> Function(fn.identifier.inSchema(target), oldName.replace(fn.body(), target)) }
        val movedSequences = sequences.map { Sequence(it.identifier.inSchema(target)) }
        return SchemaSnapshot(target, tables, movedFunctions, movedSequences)
    }

    companion object {
        fun read(conn: Connection, schema: String): SchemaSnapshot {
            val tables = SchemaObjects.existingTables(conn, null, listOf(schema)).sortedBy { it.name.value }
                .map { name -> checkNotNull(Table(name).fetchExisting(conn)) { "table ${name.qualifiedName} disappeared" } }
            val functions = SchemaObjects.existingFunctions(conn, null, listOf(schema)).distinctBy { it.name.value }.sortedBy { it.name.value }
                .map { name -> checkNotNull(Function(name, null).fetchExisting(conn)) { "function ${name.qualifiedName} disappeared" } }
            val sequences = conn.prepareStatement("select sequence_name from information_schema.sequences where sequence_schema = ? order by 1").use { ps ->
                ps.setString(1, schema)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(Sequence(DbObjectName(schema, rs.getString(1)))) } }
            }
            return SchemaSnapshot(schema, tables, functions, sequences)
        }
    }
}

/** What weasel's diff says about [expected] against the database: one line per object that is not the same. */
class SchemaDiff(val migration: SchemaMigration) {
    val differences: List<String> = migration.deltas
        .filter { it.difference != SchemaPatchDifference.NONE }
        .map { it.schemaObject.identifier.name.value + ": " + it.difference }

    val isEmpty: Boolean get() = differences.isEmpty()

    /** The DDL weasel would run to close the difference, for a failure message or a findings file. */
    fun updateSql(): String = runCatching {
        SqlText().also { migration.writeAllUpdates(it, PostgresqlMigrator(), AutoCreate.ALL) }.toString()
    }.getOrElse { "(could not write the update: $it)" }

    override fun toString(): String = if (isEmpty) "no difference" else differences.joinToString("; ")

    companion object {
        fun of(conn: Connection, expected: List<SchemaObject>): SchemaDiff = SchemaDiff(SchemaMigration.determine(conn, expected))
    }
}
