package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.schema.ScriptStep
import net.jasperfx.weasel.schema.SimpleSchemaObjectDelta
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Weasel.Core.Tests `Migrations/schema_script_hooks`: the PostgreSQL rows (the other providers are not ported). */
class schema_script_hooks {
    @Test
    fun the_fingerprint_table_is_named_by_the_migrator() {
        assertEquals("public.weasel_schema_fingerprints", PostgresqlMigrator().fingerprintTableName("weasel_schema_fingerprints").qualifiedName)
    }

    @Test
    fun rollbacks_are_written_in_the_order_the_migrator_asks_for() {
        val migration = SchemaMigration(listOf(
            SimpleSchemaObjectDelta(Dropped("first"), SchemaPatchDifference.CREATE),
            SimpleSchemaObjectDelta(Dropped("second"), SchemaPatchDifference.CREATE),
        ))
        val writer = SqlText()
        migration.writeAllRollbacks(writer, PostgresqlMigrator())
        assertEquals("DROP first;DROP second;", writer.toString())

        val reversing = object : PostgresqlMigrator() {
            override fun orderRollbacks(deltas: List<net.jasperfx.weasel.schema.SchemaObjectDelta>) = deltas.asReversed()
        }
        val reversed = SqlText()
        migration.writeAllRollbacks(reversed, reversing)
        assertEquals("DROP second;DROP first;", reversed.toString())
    }

    @Test
    fun a_database_script_is_written_through_the_writer_the_migrator_hands_the_step() {
        val script = ScriptedDatabase(BracketingMigrator()).toDatabaseScript()
        assertTrue(script.startsWith("<<"))
        assertTrue(script.trimEnd().endsWith(">>"))
        assertTrue(script.contains("CREATE TABLE"))
        assertTrue(script.indexOf("CREATE TABLE") > script.indexOf("<<"))
    }

    private class Dropped(private val name: String) : SchemaObject {
        override val identifier = DbObjectName("public", name)
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) { writer.append("CREATE ").appendIdentifier(identifier.name).append(";") }
        override fun writeDropStatement(migrator: Migrator, writer: SqlText) { writer.append("DROP ").appendIdentifier(identifier.name).append(";") }
    }

    private class BracketingMigrator : PostgresqlMigrator() {
        override fun writeScript(writer: SqlText, writeStep: ScriptStep) {
            val inner = SqlText()
            writeStep.write(this, inner)
            writer.append("<<").appendLine().appendFragment(inner.toString()).append(">>").appendLine()
        }
    }
}

/** A database with one feature holding one table, on a data source that is never opened: Weasel's `ScriptedDatabase`. */
internal class ScriptedDatabase(migrator: Migrator = PostgresqlMigrator()) :
    DatabaseBase(MigrationLogger.DEFAULT, AutoCreate.NONE, migrator, "scripted", ConnectionSource { throw UnsupportedOperationException() }) {
    override fun buildFeatureSchemas(): List<FeatureSchema> =
        listOf(object : FeatureSchemaBase("things", migrator) {
            override fun schemaObjects() = listOf(table("public", "things", "id" to "integer"))
        })

    override fun describe() = DatabaseDescriptor(engine = "test", databaseName = "scripted")
}
