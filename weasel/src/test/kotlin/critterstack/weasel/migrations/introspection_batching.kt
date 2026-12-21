package critterstack.weasel.migrations

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Weasel.Core.Tests `introspection_batching`: [SchemaMigration.batchByParameterBudget]. */
class introspection_batching {
    private class FakeSchemaObject(index: Int) : SchemaObject {
        override val identifier = DbObjectName("dbo", "thing$index")
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) = throw UnsupportedOperationException()
        override fun writeDropStatement(migrator: Migrator, writer: SqlText) = throw UnsupportedOperationException()
    }

    private fun objects(count: Int): List<SchemaObject> = (0 until count).map { FakeSchemaObject(it) }

    private fun batch(count: Int, costEach: Int, budget: Int) = SchemaMigration.batchByParameterBudget(objects(count), { costEach }, budget)

    @Test
    fun no_batch_exceeds_the_budget() = assertTrue(batch(1100, 2, 2000).all { it.size * 2 <= 2000 })

    @Test
    fun every_object_lands_in_exactly_one_batch_in_order() {
        val all = objects(1100)
        assertEquals(all, SchemaMigration.batchByParameterBudget(all, { 2 }, 2000).flatten())
    }

    @Test
    fun a_set_that_fits_is_left_as_one_batch() = assertEquals(1, batch(500, 2, 2000).size)

    @Test
    fun an_object_costing_more_than_the_whole_budget_gets_its_own_batch() =
        assertEquals(listOf(1, 1, 1), SchemaMigration.batchByParameterBudget(objects(3), { 5000 }, 2000).map { it.size })

    @Test
    fun an_object_that_binds_nothing_never_forces_a_split() = assertEquals(1, batch(10_000, 0, 2000).size)

    @Test
    fun a_dialect_that_does_not_answer_falls_back_to_the_default_budget() = assertEquals(1, batch(500, 2, 0).size)

    @Test
    fun no_objects_is_no_batches() = assertTrue(SchemaMigration.batchByParameterBudget(emptyList(), { 2 }, 2000).isEmpty())
}
