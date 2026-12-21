package critterstack.weasel

import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Bug550_SchemaDiffWithPrecision` (Marten's Bug 550), in the schema `t6_bug550`: a
 * `character varying (100)` column read back from the catalog compares equal to the configuration.
 */
class Bug550_SchemaDiffWithPrecision {
    companion object {
        const val SCHEMA = "t6_bug550"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @Test
    fun no_delta_for_explicitly_precision_qualified_column() {
        TestSchemas.reset(SCHEMA)

        val table = Table(DbObjectName(SCHEMA, "doc_with_precision"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("name", "character varying (100)")
        Deltas.createInDatabase(table)

        val delta = Deltas.findDelta(table)
        assertFalse(delta.hasChanges())
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
    }
}
