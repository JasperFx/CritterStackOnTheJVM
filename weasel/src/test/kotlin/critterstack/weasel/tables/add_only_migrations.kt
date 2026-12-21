package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.AddOnlyMigration
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.tables.Deltas.fetchExisting
import critterstack.weasel.tables.Deltas.findDelta
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/add_only_migrations` (weasel#629), in the schema `t6_add_only`. An add-only
 * table never drops what the model does not declare: an undeclared object is "not understood", not "removed".
 */
class add_only_migrations {
    companion object {
        const val SCHEMA = "t6_add_only"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private class RecordingMigrationLogger : MigrationLogger {
        val withheldDrops = ArrayList<String>()
        override fun withheldDrop(description: String) { withheldDrops += description }
    }

    private fun table(addOnly: Boolean, vararg extraColumns: String): Table {
        val table = Table(DbObjectName(SCHEMA, "orders"))
        table.addOnlyMigrations = addOnly
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("customer", "varchar")
        for (column in extraColumns) table.addColumn(column, "varchar")
        return table
    }

    @Test
    fun an_undeclared_column_is_left_alone() {
        createInDatabase(table(false, "total_amount"))

        val delta = findDelta(table(true))

        // Not "an UPDATE that writes nothing": nothing downstream has to cope with an empty change set
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
        assertTrue(delta.columns.extras.isEmpty())
        assertFalse(delta.hasChanges())
    }

    /** Adapted: the description names the table's `addOnlyMigrations` flag (Weasel: `AddOnlyMigrations`). */
    @Test
    fun the_withheld_drop_is_named() {
        createInDatabase(table(false, "total_amount", "total_currency"))

        val delta = findDelta(table(true))
        assertEquals(setOf("column total_amount", "column total_currency"), delta.withheldDrops.toSet())

        val description = AddOnlyMigration.describe(delta.expected.identifier, delta.withheldDrops)
        assertTrue(description.contains("total_amount"))
        assertTrue(description.contains("addOnlyMigrations"))
    }

    @Test
    fun the_column_survives_an_applied_migration() {
        createInDatabase(table(false, "total_amount"))

        val expected = table(true)
        createInDatabase(expected)

        assertTrue(fetchExisting(expected)!!.hasColumn("total_amount"))
    }

    @Test
    fun additive_changes_still_apply() {
        createInDatabase(table(false))

        // add-only means "never remove", not "never change"
        val expected = table(true, "shipped_on")
        val delta = findDelta(expected)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)
        assertEquals("shipped_on", delta.columns.missing.single().name)

        createInDatabase(expected)
        assertTrue(fetchExisting(expected)!!.hasColumn("shipped_on"))
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun a_changed_index_is_still_recreated() {
        val before = table(false)
        before.indexes += IndexDefinition("idx_orders_customer").apply { columns = listOf("customer") }
        createInDatabase(before)

        // The SAME index, now unique: a declared object that changed, not an undeclared one
        val expected = table(true)
        expected.indexes += IndexDefinition("idx_orders_customer").apply { columns = listOf("customer"); isUnique = true }

        val delta = findDelta(expected)
        assertTrue(delta.indexes.different.isNotEmpty())
        assertTrue(delta.withheldDrops.isEmpty())

        createInDatabase(expected)
        assertTrue((fetchExisting(expected)!!.indexFor("idx_orders_customer") as IndexDefinition).isUnique)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun an_undeclared_index_is_left_alone() {
        val before = table(false)
        before.indexes += IndexDefinition("idx_orders_customer").apply { columns = listOf("customer") }
        createInDatabase(before)

        val expected = table(true)
        val delta = findDelta(expected)
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
        assertEquals(listOf("index idx_orders_customer"), delta.withheldDrops)

        createInDatabase(expected)
        assertNotNull(fetchExisting(expected)!!.indexFor("idx_orders_customer"))
    }

    @Test
    fun without_the_flag_the_drop_is_unchanged() {
        createInDatabase(table(false, "total_amount"))

        val expected = table(false)
        val delta = findDelta(expected)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)
        assertEquals("total_amount", delta.columns.extras.single().name)
        assertTrue(delta.withheldDrops.isEmpty())

        createInDatabase(expected)
        assertFalse(fetchExisting(expected)!!.hasColumn("total_amount"))
    }

    @Test
    fun the_apply_path_logs_the_withheld_drop() {
        createInDatabase(table(false, "total_amount"))

        // A real migration: one column to add, one undeclared column to leave alone
        val logger = applyAsync(table(true, "shipped_on"))
        assertTrue(logger.withheldDrops.single().contains("column total_amount"))
    }

    /** A schema whose only difference is a withheld drop has nothing to migrate, and says nothing. */
    @Test
    fun a_migration_with_nothing_to_do_says_nothing() {
        createInDatabase(table(false, "total_amount"))
        assertTrue(applyAsync(table(true)).withheldDrops.isEmpty())
    }

    private fun applyAsync(expected: Table): RecordingMigrationLogger = Db.connect().use { c ->
        val logger = RecordingMigrationLogger()
        PostgresqlMigrator().applyAll(c, SchemaMigration(expected.findDelta(c)), AutoCreate.CREATE_OR_UPDATE, logger)
        logger
    }
}
