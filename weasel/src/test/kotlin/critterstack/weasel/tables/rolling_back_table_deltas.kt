package critterstack.weasel.tables

import critterstack.weasel.Identifier
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Tables/rolling_back_table_deltas` (issue #6), in the schema `t6_rollbacks`. */
class rolling_back_table_deltas {
    companion object {
        const val SCHEMA = "t6_rollbacks"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private fun people(): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("user_name", "varchar")
        addColumn("data", "jsonb")
    }

    private val initial = people()
    private val configured = people()

    private fun assertRollbackIsSuccessful(vararg otherTables: Table) {
        TestSchemas.reset(SCHEMA)
        for (table in otherTables) createInDatabase(table)
        createInDatabase(initial)

        Db.connect().use { c ->
            val migration = SchemaMigration(configured.findDelta(c))
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)

            migration.rollbackAll(c, PostgresqlMigrator())

            assertEquals(SchemaPatchDifference.NONE, initial.findDelta(c).difference)
        }
    }

    @Test
    fun columns_forward_and_backwards() {
        initial.addColumn("random", "varchar")
        configured.addColumn("other", "varchar")
        assertRollbackIsSuccessful()
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun indexes_forward_and_backwards() {
        initial.modifyColumn("user_name").addIndex()
        configured.modifyColumn("last_name").addIndex()
        assertRollbackIsSuccessful()
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun changed_index() {
        initial.modifyColumn("user_name").addIndex()
        configured.modifyColumn("user_name").addIndex { it.isUnique = true }
        assertRollbackIsSuccessful()
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun changed_ignored_index() {
        initial.modifyColumn("last_name").addIndex() // required to have a non-empty rollback
        initial.modifyColumn("user_name").addIndex { it.name = Identifier.of("ignore_me") }
        configured.ignoreIndex("ignore_me")
        assertRollbackIsSuccessful()
    }

    @Test
    fun new_fkey_should_be_dropped_on_rollback() {
        val states = Table("$SCHEMA.states").apply { addColumn("id", "integer").asPrimaryKey() }
        configured.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        assertRollbackIsSuccessful(states)
    }

    @Test
    fun if_an_fkey_is_removed_rollback_should_put_it_back() {
        val states = Table("$SCHEMA.states").apply { addColumn("id", "integer").asPrimaryKey() }
        initial.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        assertRollbackIsSuccessful(states)
    }

    @Test
    fun changed_primary_key() {
        configured.addColumn("tenant_id", "varchar").asPrimaryKey().defaultValueByString("foo")
        assertRollbackIsSuccessful()
    }
}
