package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach

/**
 * Weasel's Tables/Indexes/IndexDeltasDetectionContext.cs: a table with one column of most types in its own schema,
 * created and dropped per test, and the index assertions, through [IndexSeam] (the index half of the table delta).
 * Weasel's `ApplyChangesAsync` creates the table, or patches it; here the table is created from its DDL and its
 * indexes are patched through the seam.
 */
internal abstract class IndexDeltasDetectionContext(protected val schemaName: String, tableName: String = "people") {
    protected var theTable: Table = buildTable(tableName)

    protected val theOtherTable: Table = Table("$schemaName.other").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("last_name", "varchar")
    }

    private fun buildTable(tableName: String) = Table("$schemaName.$tableName").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("user_name", "varchar")
        addColumn("created_datetime", "timestamp without time zone")
        addColumn("created_datetime_offset", "timestamp with time zone")
        addColumn("data", "jsonb")
        addColumn("array_uuid", "uuid[]")
        addColumn("array_short", "smallint[]")
        addColumn("array_int", "integer[]")
        addColumn("array_long", "bigint[]")
        addColumn("array_float", "real[]")
        addColumn("array_double", "double precision[]")
        addColumn("array_string", "varchar[]")
    }

    @BeforeEach fun resetSchema() = IndexDb.runScript(IndexDb.dropSchemaSql(schemaName) + "; " + net.jasperfx.weasel.SqlText().append("create schema ").appendIdentifier(net.jasperfx.weasel.Identifier.of(schemaName)).toString())
    @AfterEach fun dropSchema() = IndexDb.runScript(IndexDb.dropSchemaSql(schemaName))

    /** Weasel's `CreateSchemaObjectInDatabase`: the table's whole DDL, concurrent builds as commands of their own. */
    protected fun createSchemaObjectInDatabase(table: Table = theTable) = IndexDb.runScript(table.toCreateSql(PostgresqlMigrator()))

    /** Create (or patch) the table, then find no index change left. */
    protected fun assertNoDeltasAfterPatching(table: Table = theTable) {
        if (IndexSeam.existingIndexes(table).isEmpty() && !tableExists(table)) createSchemaObjectInDatabase(table) else IndexSeam.apply(table)
        val changes = IndexSeam.changes(table)
        assertFalse(changes.hasChanges, changes.toString())
    }

    /** The index [indexName] is in the database and differs: an update. */
    protected fun assertIndexUpdate(indexName: String, table: Table = theTable): IndexSeam.Changes {
        val changes = IndexSeam.changes(table)
        assertTrue(changes.hasChanges)
        assertTrue(changes.different.any { (e, a) -> e.name.value == indexName && a.name.value == indexName }, changes.toString())
        return changes
    }

    /** Weasel's `AssertIndexRecreation(oldName, indexName)`: [indexName] is extra, [oldName] missing. */
    protected fun assertIndexRecreation(oldName: String, indexName: String = oldName, table: Table = theTable): IndexSeam.Changes {
        val changes = IndexSeam.changes(table)
        assertTrue(changes.hasChanges)
        assertTrue(changes.extras.any { it.name.value == indexName }, changes.toString())
        assertTrue(changes.missing.any { it.name.value == oldName }, changes.toString())
        return changes
    }

    private fun tableExists(table: Table) = net.jasperfx.weasel.testing.Db.scalarLong(
        "select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?",
        table.identifier.schema.value, table.identifier.name.value,
    ) > 0
}
