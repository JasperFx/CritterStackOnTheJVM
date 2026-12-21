package critterstack.weasel.migrations

import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Weasel.Core.Tests `introspection_renders_once` (weasel#557), on PostgreSQL rather than SQLite. */
class introspection_renders_once {
    private fun objects(count: Int) = (0 until count).map { CountingSchemaObject("m6_thing$it") }

    @Test
    fun a_set_within_the_budget_configures_every_object_exactly_once() {
        val all = objects(10)
        val migration = Db.connect().use { SchemaMigration.determine(it, 2000, all) }
        assertEquals(10, migration.deltas.size)
        assertTrue(all.all { it.configureCount == 1 })
    }

    @Test
    fun a_set_over_the_budget_still_batches_and_configures_at_most_twice() {
        val all = objects(10)
        val migration = Db.connect().use { SchemaMigration.determine(it, 3, all) }
        assertEquals(10, migration.deltas.size)
        assertTrue(all.all { it.configureCount == 2 })
    }

    @Test
    fun deltas_come_back_in_order_whichever_path_runs() {
        Db.connect().use { conn ->
            for (budget in listOf(2000, 3)) {
                val all = objects(7)
                assertEquals(all.toList<Any>(), SchemaMigration.determine(conn, budget, all).deltas.map { it.schemaObject as Any })
            }
        }
    }

    @Test
    fun recorded_costs_batch_identically_to_the_priced_func() {
        val all: List<SchemaObject> = objects(9)
        val costs = intArrayOf(2, 2, 2, 5, 1, 1, 1, 1, 4)
        val byArray = SchemaMigration.batchByParameterBudget(all, costs, 6).map { it.size }
        val byFunc = SchemaMigration.batchByParameterBudget(all, { costs[all.indexOf(it)] }, 6).map { it.size }
        assertEquals(byFunc, byArray)
        assertEquals(listOf(3, 2, 3, 1), byArray)
    }
}
