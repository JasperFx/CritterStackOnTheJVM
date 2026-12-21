package critterstack.weasel.tables

import critterstack.weasel.CommandBuilder
import critterstack.weasel.schema.CascadeAction
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Port of Weasel.Postgresql.Tests `Tables/reading_existing_table_from_database` (issue #6), in the schema `t6_tables`
 * (Weasel's `tables`).
 */
class reading_existing_table_from_database {
    companion object {
        const val SCHEMA = "t6_tables"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun people(): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
    }

    @Test
    fun read_columns() {
        val table = people()
        createInDatabase(table)

        val existing = Deltas.fetchExisting(table)!!
        assertEquals(table.identifier, existing.identifier)
        assertEquals(table.columns.size, existing.columns.size)
        for (i in table.columns.indices) {
            assertEquals(table.columns[i].name, existing.columns[i].name)
            assertEquals(TableColumn.convertSynonyms(table.columns[i].type), TableColumn.convertSynonyms(existing.columns[i].type))
        }
    }

    @Test
    fun read_single_pk_field() {
        val table = people()
        createInDatabase(table)
        assertEquals("id", Deltas.fetchExisting(table)!!.primaryKeyColumns.single())
    }

    @Test
    fun read_multi_pk_fields() {
        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")
        createInDatabase(table)

        assertEquals(listOf("id", "tenant_id"), Deltas.fetchExisting(table)!!.primaryKeyColumns.sorted())
    }

    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun read_indexes_with_concurrent_index() = readIndexes(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun read_indexes_without_concurrent_index() = readIndexes(false)

    private fun states(vararg tenant: Boolean): Table = Table("$SCHEMA.states").apply {
        addColumn("id", "integer").asPrimaryKey()
        if (tenant.isNotEmpty() && tenant[0]) addColumn("tenant_id", "varchar").asPrimaryKey()
    }

    private fun indexedPeople(withConcurrentIndex: Boolean): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar").addIndex()
        addColumn("last_name", "varchar").addIndex { it.isConcurrent = withConcurrentIndex; it.method = IndexMethod.HASH }
    }

    private fun readIndexes(withConcurrentIndex: Boolean) {
        val states = states()
        createInDatabase(states)

        val table = indexedPeople(withConcurrentIndex)
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        createInDatabase(table)

        assertEquals(2, Deltas.fetchExisting(table)!!.indexes.size)
    }

    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun read_fk_with_concurrent_index() = readFk(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun read_fk_without_concurrent_index() = readFk(false)

    private fun readFk(withConcurrentIndex: Boolean) {
        val states = states()
        createInDatabase(states)

        val table = indexedPeople(withConcurrentIndex)
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id", onDelete = CascadeAction.CASCADE, onUpdate = CascadeAction.RESTRICT)
        createInDatabase(table)

        val fk = Deltas.fetchExisting(table)!!.foreignKeys.single()
        assertEquals("fkey_people_state_id", fk.name.value)
        assertEquals("state_id", fk.columnNames.single())
        assertEquals("id", fk.linkedNames.single())
        assertEquals("states", fk.linkedTable!!.name.value)
        assertEquals(CascadeAction.CASCADE, fk.onDelete)
        assertEquals(CascadeAction.RESTRICT, fk.onUpdate)
    }

    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun read_fk_with_multiple_columns_with_concurrent_index() = readFkWithMultipleColumns(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun read_fk_with_multiple_columns_without_concurrent_index() = readFkWithMultipleColumns(false)

    private fun readFkWithMultipleColumns(withConcurrentIndex: Boolean) {
        val states = states(true)
        createInDatabase(states)

        val table = indexedPeople(withConcurrentIndex)
        table.addColumn("tenant_id", "varchar")
        table.addColumn("state_id", "integer")
        table.foreignKeys += ForeignKey("fkey_people_state_id_tenant_id").apply {
            linkedTable = states.identifier
            columnNames = listOf("state_id", "tenant_id")
            linkedNames = listOf("id", "tenant_id")
            onDelete = CascadeAction.CASCADE
            onUpdate = CascadeAction.RESTRICT
        }
        createInDatabase(table)

        val fk = Deltas.fetchExisting(table)!!.foreignKeys.single()
        assertEquals("fkey_people_state_id_tenant_id", fk.name.value)
        assertEquals(listOf("state_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("id", "tenant_id"), fk.linkedNames)
        assertEquals("states", fk.linkedTable!!.name.value)
    }

    /**
     * Existing schema, missing schema, existing schema, in one batch: the missing schema's queries must not corrupt
     * the result sets that follow (Marten's event store tables around a custom schema that does not exist yet).
     */
    @Test
    fun batched_queries_with_mixed_existing_and_nonexistent_schemas_should_not_corrupt_reader() {
        val suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val existing1 = "t6_existing1_$suffix"
        val missing = "t6_nonexist_$suffix"
        val existing2 = "t6_existing2_$suffix"
        try {
            TestSchemas.reset(existing1)
            val table1 = Table("$existing1.orders").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("customer", "varchar") }
            createInDatabase(table1)

            val nonExistent = Table("$missing.invoices").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("amount", "varchar") }

            TestSchemas.reset(existing2)
            val table2 = Table("$existing2.products").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("name", "varchar") }
            createInDatabase(table2)

            val builder = CommandBuilder()
            for (t in listOf(table1, nonExistent, table2)) {
                t.configureQueryCommand(builder)
                builder.startNewCommand()
            }
            Db.connect().use { c ->
                c.prepareStatement(builder.compose(null)).use { ps ->
                    builder.bind(ps)
                    val results = IntrospectionResults(ps)
                    assertEquals(SchemaPatchDifference.NONE, table1.createDelta(results).difference)
                    assertEquals(SchemaPatchDifference.CREATE, nonExistent.createDelta(results).difference)
                    assertEquals(SchemaPatchDifference.NONE, table2.createDelta(results).difference)
                }
            }
        } finally {
            TestSchemas.drop(existing1)
            TestSchemas.drop(existing2)
        }
    }
}
