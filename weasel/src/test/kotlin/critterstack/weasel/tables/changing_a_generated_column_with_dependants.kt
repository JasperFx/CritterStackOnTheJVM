package critterstack.weasel.tables

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.tables.Deltas.applyChanges
import critterstack.weasel.tables.Deltas.findDelta
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/changing_a_generated_column_with_dependants` (weasel#638), in the schema
 * `t6_gcdep`. A changed generation expression drops and re-adds the column, and PostgreSQL silently drops every
 * index on it; the delta has to put the matched ones back, so one apply converges.
 */
class changing_a_generated_column_with_dependants {
    companion object {
        const val SCHEMA = "t6_gcdep"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun documents(path: String): Table = Table("$SCHEMA.documents").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("data", "jsonb").notNull()
        // The path is test data, a constant: written into the generation expression as an escaped literal
        addColumn("gc_name", "varchar").generatedAs(SqlText().append("data->>").appendEscapedLiteral(path).toString())
        indexes += IndexDefinition("idx_gcdep_name").apply { columns = listOf("gc_name") }
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun the_index_survives_a_changed_generation_expression() {
        applyChanges(documents("name"))

        val retargeted = documents("full_name")
        assertTrue(findDelta(retargeted).hasChanges(), "the change should be drift")

        applyChanges(retargeted)

        assertTrue(Deltas.fetchExisting(retargeted)!!.indexes.any { it.name.value.equals("idx_gcdep_name", ignoreCase = true) },
            "PostgreSQL dropped the index with the column and nothing put it back")
    }

    /** One apply has to leave the schema matching the model. */
    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun one_apply_converges() {
        applyChanges(documents("name"))

        val retargeted = documents("full_name")
        applyChanges(retargeted)

        assertFalse(findDelta(retargeted).hasChanges(), "a single apply did not converge")
    }

    /** Control: an index that does not touch the generated column is left alone. */
    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun an_unrelated_index_is_not_disturbed() {
        fun table(path: String): Table = Table("$SCHEMA.unrelated").apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("data", "jsonb").notNull()
            addColumn("label", "varchar")
            addColumn("gc_name", "varchar").generatedAs(SqlText().append("data->>").appendEscapedLiteral(path).toString())
            indexes += IndexDefinition("idx_gcdep_label").apply { columns = listOf("label") }
        }

        applyChanges(table("name"))

        val retargeted = table("full_name")
        val sql = SqlText().also { findDelta(retargeted).writeUpdate(PostgresqlMigrator(), it) }.toString()
        assertFalse(sql.contains("idx_gcdep_label", ignoreCase = true))

        applyChanges(retargeted)
        assertFalse(findDelta(retargeted).hasChanges())
    }
}
