package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.CascadeAction
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.ForeignKey
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/foreign_keys_to_partitioned_tables.cs (marten#5044): PostgreSQL clones a foreign key
 * that references a partitioned table once per partition, and those rows are no configuration of anyone's. Reading
 * foreign keys back is the table delta's (`conparentid = 0`), so both tests need it; the partitioned side of them is
 * ported and runs then. Schema `ip6_cloned_fks`.
 */
class foreign_keys_to_partitioned_tables {
    private val schema = "ip6_cloned_fks"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun buildStreams(vararg tenants: String) = Table(DbObjectName(schema, "streams")).apply {
        addColumn("id", "uuid").asPrimaryKey()
        val list = addColumn("tenant_id", "varchar").asPrimaryKey().notNull().partitionByListValues()
        for (tenant in tenants) list.addPartition(tenant, tenant)
    }

    private fun buildLookup(streams: Table) = Table(DbObjectName(schema, "lookup")).apply {
        addColumn("natural_key", "varchar").asPrimaryKey().notNull()
        addColumn("stream_id", "uuid").notNull()
        addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
        foreignKeys.add(ForeignKey("fk_lookup_streams").apply {
            columnNames = listOf("stream_id", "tenant_id")
            linkedNames = listOf("id", "tenant_id")
            linkedTable = streams.identifier
            onDelete = CascadeAction.CASCADE
        })
    }

    private fun determine(vararg tables: Table) = Db.connect().use { SchemaMigration.determine(it, tables.toList()) }
    private fun applyAll(migration: SchemaMigration) = Db.connect().use { PostgresqlMigrator().applyAll(it, migration, AutoCreate.CREATE_OR_UPDATE) }

    private fun configuredForeignKeys(): Long =
        Db.scalarLong("select count(*) from pg_constraint where contype = 'f' and connamespace = to_regnamespace(?) and conparentid = 0", schema)

    @Test
    @Disabled("needs the table delta port: the foreign keys are read back by Table.createDelta")
    fun cloned_foreign_key_rows_are_not_read_back_as_configuration() {
        val streams = buildStreams("one")
        val lookup = buildLookup(streams)

        applyAll(determine(streams, lookup))
        assertEquals(1L, configuredForeignKeys())

        // The schema reads as up to date rather than as drift, and re-applying drops no inherited constraint
        val second = determine(streams, lookup)
        assertEquals(SchemaPatchDifference.NONE, second.difference)
        assertDoesNotThrow { applyAll(second) }
    }

    @Test
    @Disabled("needs the table delta port: the foreign keys are read back by Table.createDelta")
    fun adding_a_partition_to_the_referenced_table_does_not_become_drift() {
        val streams = buildStreams("one")
        applyAll(determine(streams, buildLookup(streams)))

        // A second partition clones another set of foreign key rows onto lookup
        val streamsV2 = buildStreams("one", "two")
        val lookupV2 = buildLookup(streamsV2)

        applyAll(determine(streamsV2, lookupV2))
        assertEquals(1L, configuredForeignKeys())

        assertEquals(SchemaPatchDifference.NONE, determine(streamsV2, lookupV2).difference)
    }
}
