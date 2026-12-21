package critterstack.weasel.tables

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException

/**
 * Port of Weasel.Postgresql.Tests `Tables/concurrent_creation_of_the_same_table` (weasel#918), in the schema
 * `t6_create_table_race`: the three tests that a genuine failure still fails the migration. The two race tests
 * (`a_migration_that_loses_the_create_race_still_succeeds`, `many_sessions_creating_the_same_table_at_once_all_succeed`)
 * test the migrator's re-determine-and-retry on a lost create race, which belongs to the migrator's apply mechanics
 * (ledger).
 */
class concurrent_creation_of_the_same_table {
    companion object {
        const val SCHEMA = "t6_create_table_race"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun applyExpectingFailure(table: Table): SQLException = Db.connect().use { c ->
        val migration = SchemaMigration.determine(c, table)
        assertThrows(SQLException::class.java) { PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE) }
    }

    /** A unique violation in a user schema is data: determining the migration again would not change it. */
    @Test
    fun a_unique_violation_in_the_data_still_fails_the_migration() {
        val table = Table("$SCHEMA.duplicated")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        createInDatabase(table)

        Db.exec("insert into t6_create_table_race.duplicated (id, name) values (?, ?), (?, ?)", 1, "same", 2, "same")

        table.indexes += IndexDefinition("idx_duplicated_name").apply { columns = listOf("name"); isUnique = true }

        assertEquals("23505", applyExpectingFailure(table).sqlState)
    }

    /** A 42P07 that no other session caused is reported, not looped on. */
    @Test
    fun a_name_that_is_genuinely_taken_still_fails_the_migration() {
        val other = Table("$SCHEMA.taken")
        other.addColumn("id", "integer").asPrimaryKey()
        createInDatabase(other)

        // An index may not share a name with a table in its schema
        val table = Table("$SCHEMA.colliding")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        table.indexes += IndexDefinition("taken").apply { columns = listOf("name") }

        assertEquals("42P07", applyExpectingFailure(table).sqlState)
    }

    /** The same for a 42710: an enum holds the table's row type name. */
    @Test
    fun a_type_that_genuinely_holds_the_name_still_fails_the_migration() {
        Db.exec("create type t6_create_table_race.occupied as enum ('one')")

        val table = Table("$SCHEMA.occupied")
        table.addColumn("id", "integer").asPrimaryKey()

        assertEquals("42710", applyExpectingFailure(table).sqlState)
    }
}
