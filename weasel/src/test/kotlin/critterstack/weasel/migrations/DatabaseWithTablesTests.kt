package critterstack.weasel.migrations

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/** Weasel.Postgresql.Tests `DatabaseWithTablesTests`. Applying a `Table` waits for the table delta. */
class DatabaseWithTablesTests {
    private val theDataSource = M6.dataSource()

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema("m6_integration")
    }

    @Test
    fun migrator_creates_database_from_data_source() {
        val db = PostgresqlMigrator().createDatabase(theDataSource)
        assertTrue(db is DatabaseWithTables)
        assertEquals(M6.url().substringAfterLast('/').substringBefore('?'), db.identifier)
    }

    @Test
    fun create_table_returns_configurable_table() {
        val db = DatabaseWithTables("test", theDataSource, ownsDataSource = false)
        val table = db.addTable(DbObjectName("m6_integration", "dwt_people"))
        assertNotNull(table)
        assertEquals(1, db.tables.size)
        assertSame(table, db.tables[0])
    }

    @Disabled("needs the table delta port")
    @Test
    fun apply_migration_creates_tables() {
        M6.resetSchema("m6_integration")
        val db = DatabaseWithTables("test", theDataSource, ownsDataSource = false)
        val table = db.addTable(DbObjectName("m6_integration", "dwt_users"))
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        db.applyAllConfiguredChangesToDatabase()
        db.assertDatabaseMatchesConfiguration()
    }

    @Disabled("needs the table delta port")
    @Test
    fun detect_and_apply_schema_changes() {
        M6.resetSchema("m6_integration")
        val db = DatabaseWithTables("test", theDataSource, ownsDataSource = false)
        val table = db.addTable(DbObjectName("m6_integration", "dwt_contacts"))
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        db.applyAllConfiguredChangesToDatabase()
        table.addColumn("email", "varchar")
        db.applyAllConfiguredChangesToDatabase()
        db.assertDatabaseMatchesConfiguration()
    }
}
