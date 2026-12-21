package critterstack.weasel.tables.partitioning

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta
import critterstack.weasel.schema.findDelta
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Weasel's Tables/partitioning/a_partitioning_rebuild_locks_the_table.cs (weasel#882): the rebuild takes ACCESS
 * EXCLUSIVE on the table before it copies it aside, so a row another connection is committing is not lost with the
 * dropped table. The rebuild is [PartitionComparison.writeUpdate] (REBUILD); these two tests drive it through the
 * #6 seam. The two that apply it beside other deltas through the migrator need the table delta and are disabled
 * until it is merged. The rest of the class tests Weasel's `PostgresqlMigrator` command splitting
 * (`BuildMigrationCommands`, `RunsInOneTransaction`, `WriteScript`) and `TableDelta` subclasses: see the ledger.
 *
 * In this port the migrator's [critterstack.weasel.schema.Migrator.isTransactional] decides whether the rebuild opens
 * its own transaction: a transactional migrator already runs the migration in one. "Written on its own" is a
 * non-transactional migrator. Schema `ip6_partition_rebuild_lock`.
 */
class a_partitioning_rebuild_locks_the_table {
    private val schema = "ip6_partition_rebuild_lock"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun unpartitioned() = Table("ip6_partition_rebuild_lock.events").apply {
        addColumn("seq_id", "bigint").asPrimaryKey()
        addColumn("is_archived", "boolean").defaultValueByExpression("false")
        addColumn("data", "varchar")
    }

    private fun partitioned() = Table("ip6_partition_rebuild_lock.events").apply {
        addColumn("seq_id", "bigint").asPrimaryKey()
        addColumn("is_archived", "boolean").asPrimaryKey().defaultValueByExpression("false")
            .partitionByListValues()
            .addPartition("archived", true)
        addColumn("data", "varchar")
        // Declared concurrent: the rebuild builds it in place, the table being empty and the build in a transaction
        indexes.add(IndexDefinition("idx_events_data").againstColumns("data").also { it.isConcurrent = true })
    }

    private fun insert(conn: java.sql.Connection, id: Long) =
        Db.execOn(conn, "insert into ip6_partition_rebuild_lock.events (seq_id, is_archived, data) values (?, false, 'row')", id)

    private fun rowExists(id: Long) = Db.scalarLong("select count(*) from ip6_partition_rebuild_lock.events where seq_id = ?", id) == 1L

    private fun isPartitioned() = Db.scalarLong(
        "select count(*) from pg_partitioned_table p join pg_class c on c.oid = p.partrelid join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = 'events'",
        schema,
    ) == 1L

    private fun tableExists(name: String) = PartitionTesting.tableExists(schema, name)

    private fun someoneIsWaitingForTheTable() = Db.scalarLong(
        "select count(*) from pg_locks l join pg_class c on c.oid = l.relation join pg_namespace n on n.oid = c.relnamespace " +
            "where n.nspname = ? and c.relname = 'events' and not l.granted",
        schema,
    ) > 0

    private fun startWithOneRow() {
        PartitionTesting.create(unpartitioned())
        Db.connect().use { insert(it, 1) }
    }

    @Test
    fun a_row_another_connection_commits_during_the_rebuild_is_not_lost() {
        startWithOneRow()

        Db.connect().use { other ->
            // Another connection is part way through writing a row
            other.autoCommit = false
            insert(other, 2)

            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val applying = executor.submit<PartitionComparison> { PartitionTesting.applyPartitionDelta(partitioned()) }

                // Without the lock the copy aside reads a snapshot without row 2, and the drop waits only to lose it
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (!someoneIsWaitingForTheTable()) {
                    if (applying.isDone || System.nanoTime() > deadline) {
                        applying.get()
                        throw AssertionError("The rebuild never waited for the other connection's transaction")
                    }
                    Thread.sleep(25)
                }

                other.commit()
                assertEquals(PartitionComparison.Kind.REBUILD, applying.get(30, TimeUnit.SECONDS).kind)
            }
        }

        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
        assertTrue(rowExists(2))
        assertFalse(tableExists("events_temp"))
    }

    @Test
    @Disabled("needs the table delta port: the rebuild and the other deltas are found by Table.createDelta")
    fun the_rebuild_applies_beside_other_deltas_in_one_migration() {
        startWithOneRow()

        val others = Table("ip6_partition_rebuild_lock.others").apply { addColumn("id", "integer").asPrimaryKey() }
        PartitionTesting.create(others)

        val othersWithAColumn = Table("ip6_partition_rebuild_lock.others").apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("name", "varchar")
        }
        val created = Table("ip6_partition_rebuild_lock.created").apply { addColumn("id", "integer").asPrimaryKey() }

        Db.connect().use { conn ->
            val before = SimpleSchemaObjectDelta(created, SchemaPatchDifference.CREATE)
            val after = othersWithAColumn.findDelta(conn)
            val rebuild = partitioned().findDelta(conn)

            PostgresqlMigrator().applyAll(conn, SchemaMigration(listOf(before, rebuild, after)), AutoCreate.CREATE_OR_UPDATE)

            assertTrue(isPartitioned())
            assertTrue(rowExists(1))
            assertTrue(tableExists("created"))
            assertEquals(SchemaPatchDifference.NONE, othersWithAColumn.findDelta(conn).difference)
            assertEquals(SchemaPatchDifference.NONE, partitioned().findDelta(conn).difference)
        }
    }

    @Test
    @Disabled("needs the table delta port: the rebuild is found by Table.createDelta")
    fun a_failure_later_in_the_command_rolls_the_rebuild_back_too() {
        startWithOneRow()

        // Fails on create, after the rebuild, in the same migration
        val broken = Table("ip6_partition_rebuild_lock.broken").apply { addColumn("id", "not_a_type").asPrimaryKey() }

        Db.connect().use { conn ->
            val migration = SchemaMigration(listOf(partitioned().findDelta(conn), SimpleSchemaObjectDelta(broken, SchemaPatchDifference.CREATE)))

            assertThrows<Exception> { PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE) }

            // One transaction for the whole migration
            assertFalse(isPartitioned())
            assertTrue(rowExists(1))
            assertFalse(tableExists("events_temp"))

            // and the connection is still usable
            assertEquals(1L, conn.createStatement().use { s -> s.executeQuery("select 1").use { rs -> rs.next(); rs.getLong(1) } })
        }
    }

    @Test
    fun the_rebuild_written_on_its_own_opens_its_own_transaction_and_runs() {
        startWithOneRow()

        val expected = partitioned()
        val delta = PartitionTesting.compare(expected)
        assertEquals(PartitionComparison.Kind.REBUILD, delta.kind)

        val ddl = PartitionTesting.ddl { delta.writeUpdate(PostgresqlMigrator().also { m -> m.isTransactional = false }, it, expected) }

        val begin = ddl.indexOf("begin;")
        val lockAt = ddl.indexOf("lock table ip6_partition_rebuild_lock.events in access exclusive mode;")
        val copyAside = ddl.indexOf("create table ip6_partition_rebuild_lock.events_temp as select")
        val copyBack = ddl.indexOf("from ip6_partition_rebuild_lock.events_temp;")
        val commit = ddl.lastIndexOf("commit;")

        assertEquals(0, begin)
        assertTrue(lockAt > begin)
        assertTrue(copyAside > lockAt)
        assertTrue(copyBack > copyAside)
        assertTrue(commit > copyBack)
        assertFalse(ddl.contains(IndexDefinition.INDEX_CREATION_BEGIN_COMMENT))
        assertFalse(ddl.contains("concurrently", ignoreCase = true))

        // A script exported this way is valid on its own
        Db.exec(ddl)

        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
    }

    /** Under a transactional migrator, which runs the migration in one transaction, the rebuild opens none. */
    @Test
    fun a_transactional_migrator_gets_a_rebuild_without_its_own_transaction() {
        startWithOneRow()

        val expected = partitioned()
        val ddl = PartitionTesting.ddl { PartitionTesting.compare(expected).writeUpdate(PostgresqlMigrator(), it, expected) }

        assertFalse(ddl.contains("begin;"), ddl)
        assertFalse(ddl.contains("commit;"), ddl)
        assertTrue(ddl.startsWith("lock table ip6_partition_rebuild_lock.events in access exclusive mode;"), ddl)

        // In one JDBC transaction, as Migrator.applyAll runs it
        Db.connect().use { conn ->
            conn.autoCommit = false
            Db.execOn(conn, ddl)
            conn.commit()
        }
        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
    }
}
