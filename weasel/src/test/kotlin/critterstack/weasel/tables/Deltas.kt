package critterstack.weasel.tables

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse

/**
 * The stand-in for Weasel's `IntegrationContext` in the table delta tests (issue #6): objects are created through the
 * migration path ([createInDatabase], Weasel's `CreateSchemaObjectInDatabase`, under [AutoCreate.ALL]) and changed
 * through it ([applyChanges], Weasel's `ApplyChangesAsync`, under [AutoCreate.CREATE_OR_UPDATE]). Each call opens its
 * own connection on the compose database.
 */
internal object Deltas {
    fun createInDatabase(vararg objects: SchemaObject) = apply(AutoCreate.ALL, *objects)

    fun applyChanges(vararg objects: SchemaObject) = apply(AutoCreate.CREATE_OR_UPDATE, *objects)

    fun apply(autoCreate: AutoCreate, vararg objects: SchemaObject, logger: MigrationLogger = MigrationLogger.DEFAULT) = Db.connect().use { c ->
        PostgresqlMigrator().applyAll(c, SchemaMigration.determine(c, *objects), autoCreate, logger)
    }

    fun determine(vararg objects: SchemaObject): SchemaMigration = Db.connect().use { SchemaMigration.determine(it, *objects) }

    fun findDelta(table: Table): TableDelta = Db.connect().use { table.findDelta(it) }

    fun fetchExisting(table: Table): Table? = Db.connect().use { table.fetchExisting(it) }

    /** Weasel's `AssertNoDeltasAfterPatching`: apply the changes, then nothing is left to do. */
    fun assertNoDeltasAfterPatching(table: Table) {
        applyChanges(table)
        assertFalse(findDelta(table).hasChanges(), "the table still has changes after patching")
    }

    /** The whole migration of [objects] is settled. */
    fun assertMigrationIsComplete(vararg objects: SchemaObject) =
        assertEquals(SchemaPatchDifference.NONE, determine(*objects).difference)

    fun serverVersion(): Long = Db.scalarLong("select current_setting('server_version_num')::int")
}
