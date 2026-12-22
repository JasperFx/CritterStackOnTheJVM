package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.schema.SchemaObjectDelta
import net.jasperfx.weasel.schema.SimpleSchemaObjectDelta
import net.jasperfx.weasel.schema.findDelta
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TableDelta
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Weasel's Tables/partitioning/a_partitioning_rebuild_locks_the_table.cs (weasel#882): the rebuild takes ACCESS
 * EXCLUSIVE on the table before it copies it aside, so a row another connection is committing is not lost with the
 * dropped table. `LOCK TABLE` needs a transaction block: a migration holding a rebuild runs every command but a
 * concurrent index build in `begin;` / `commit;` ([PostgresqlMigrator.buildMigrationCommands]), and the rebuild asks
 * the writer whether it already runs in one ([PostgresqlMigrator.runsInOneTransaction], Weasel's `OneTransactionWriter`)
 * before writing its own. Schema `ip6_partition_rebuild_lock`.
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

    private fun others(withName: Boolean) = Table("ip6_partition_rebuild_lock.others").apply {
        addColumn("id", "integer").asPrimaryKey()
        if (withName) addColumn("name", "varchar")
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

    private fun partitioningMigration(conn: java.sql.Connection, vararg others: SchemaObjectDelta): SchemaMigration {
        val rebuild = partitioned().findDelta(conn)
        assertEquals(PartitionComparison.Kind.REBUILD, rebuild.partitionComparison.kind)
        return SchemaMigration(listOf(rebuild) + others)
    }

    private fun startWithOneRow() {
        PartitionTesting.create(unpartitioned())
        Db.connect().use { insert(it, 1) }
    }

    private fun selectOne(conn: java.sql.Connection): Long = conn.createStatement().use { s -> s.executeQuery("select 1").use { rs -> rs.next(); rs.getLong(1) } }

    @Test
    fun a_row_another_connection_commits_during_the_rebuild_is_not_lost() {
        startWithOneRow()

        Db.connect().use { other ->
            // Another connection is part way through writing a row
            other.autoCommit = false
            insert(other, 2)

            Db.connect().use { conn ->
                // The path every apply takes: SchemaMigration.determine, then the migrator
                val migration = SchemaMigration.determine(conn, partitioned())
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val applying = executor.submit { PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE) }

                    // Without the lock the copy aside reads a snapshot without row 2, and the drop waits only to lose it
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    while (!someoneIsWaitingForTheTable()) {
                        if (applying.isDone || System.nanoTime() > deadline) {
                            applying.get()
                            throw AssertionError("The migration never waited for the other connection's transaction")
                        }
                        Thread.sleep(25)
                    }

                    other.commit()
                    applying.get(30, TimeUnit.SECONDS)
                }
            }
        }

        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
        assertTrue(rowExists(2))
        assertFalse(tableExists("events_temp"))
    }

    @Test
    fun the_rebuild_applies_beside_other_deltas_in_one_migration() {
        startWithOneRow()

        PartitionTesting.create(others(false))
        val othersWithAColumn = others(true)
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
    fun a_failure_later_in_the_command_rolls_the_rebuild_back_too() {
        startWithOneRow()

        // Fails on create, after the rebuild, in the same command
        val broken = Table("ip6_partition_rebuild_lock.broken").apply { addColumn("id", "not_a_type").asPrimaryKey() }

        Db.connect().use { conn ->
            val migration = partitioningMigration(conn, SimpleSchemaObjectDelta(broken, SchemaPatchDifference.CREATE))

            assertThrows<Exception> { PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE) }

            // One transaction for the whole command
            assertFalse(isPartitioned())
            assertTrue(rowExists(1))
            assertFalse(tableExists("events_temp"))

            // and the failed transaction was closed, so the connection is still usable
            assertEquals(1L, selectOne(conn))
        }
    }

    @Test
    fun the_rebuild_written_on_its_own_opens_its_own_transaction_and_runs() {
        startWithOneRow()

        val delta = Db.connect().use { partitioned().findDelta(it) }
        val ddl = PartitionTesting.ddl { delta.writeUpdate(PostgresqlMigrator(), it) }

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

        // What a script exported with writeUpdate is: valid on its own
        Db.exec(ddl)

        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_migration_script_with_the_rebuild_runs(transactional: Boolean) {
        startWithOneRow()

        val migration = Db.connect().use { partitioningMigration(it) }
        val migrator = PostgresqlMigrator().also { it.isTransactional = transactional }

        // The script writeMigrationFile writes: in a DO block when transactional, which is one transaction already
        // and has no BEGIN/COMMIT of its own to offer
        val writer = SqlText()
        migrator.writeScript(writer) { m, w -> migration.writeAllUpdates(w, m, AutoCreate.ALL) }
        val script = writer.toString()

        assertTrue(script.contains("lock table ip6_partition_rebuild_lock.events in access exclusive mode;"), script)
        if (transactional) {
            assertFalse(script.contains("begin;"), script)
            assertFalse(script.contains("commit;"), script)
        }

        Db.exec(script)

        assertTrue(isPartitioned())
        assertTrue(rowExists(1))
        assertFalse(tableExists("events_temp"))
    }

    @Test
    fun every_command_of_a_migration_with_a_rebuild_is_its_own_explicit_transaction_but_a_concurrent_index_build() {
        val created = Table("ip6_partition_rebuild_lock.created").apply { addColumn("id", "integer").asPrimaryKey() }

        // An existing table gains a concurrent index: a command of its own, outside any transaction
        val withIndex = others(true).apply { indexes.add(IndexDefinition("idx_others_name").againstColumns("name").also { it.isConcurrent = true }) }
        val withoutIndex = others(true)

        val migration = SchemaMigration(listOf(
            SimpleSchemaObjectDelta(created, SchemaPatchDifference.CREATE),
            TableDelta(withIndex, withoutIndex),
            TableDelta(partitioned(), unpartitioned()),
        ))

        val commands = PostgresqlMigrator().buildMigrationCommands(migration, AutoCreate.CREATE_OR_UPDATE)

        val concurrent = commands.single { it.sql.contains("CONCURRENTLY", ignoreCase = true) }
        assertFalse(concurrent.explicitTransaction)
        assertFalse(concurrent.sql.contains("begin;"))

        val rebuild = commands.single { it.sql.contains("lock table") }
        assertTrue(rebuild.explicitTransaction)
        assertTrue(rebuild.sql.startsWith("begin;"))
        assertTrue(rebuild.sql.trimEnd().endsWith("commit;"))

        // The rebuild writes no transaction of its own into the command's, and the lock, the copy aside and the copy
        // back are all in it
        assertEquals(2, rebuild.sql.split("begin;").size)
        assertEquals(2, rebuild.sql.split("commit;").size)
        assertTrue(rebuild.sql.contains("create table ip6_partition_rebuild_lock.events_temp as select"))
        assertTrue(rebuild.sql.contains("from ip6_partition_rebuild_lock.events_temp;"))

        for (command in commands.filter { it.sql.trim().isNotEmpty() && it !== concurrent }) {
            assertTrue(command.explicitTransaction)
            assertTrue(command.sql.startsWith("begin;"))
        }
    }

    /** What Wolverine's inbox delta did to work around weasel#882 (JasperFx/wolverine#5637): its own transaction and lock around the base rebuild. */
    private class SelfLockingTableDelta(expected: Table, actual: Table?) : TableDelta(expected, actual) {
        override fun writeUpdate(migrator: Migrator, writer: SqlText) {
            writer.append("begin;").appendLine()
            writer.append("lock table ").appendIdentifier(expected.identifier).append(" in access exclusive mode;").appendLine()
            super.writeUpdate(migrator, writer)
            writer.append("commit;").appendLine()
        }
    }

    @Test
    fun a_delta_that_already_wraps_the_rebuild_in_its_own_transaction_still_applies() {
        startWithOneRow()

        Db.connect().use { conn ->
            val actual = unpartitioned().fetchExisting(conn)
            val delta = SelfLockingTableDelta(partitioned(), actual)
            assertEquals(PartitionComparison.Kind.REBUILD, delta.partitionComparison.kind)

            PostgresqlMigrator().applyAll(conn, SchemaMigration(delta), AutoCreate.CREATE_OR_UPDATE)

            assertTrue(isPartitioned())
            assertTrue(rowExists(1))
            assertEquals(1L, selectOne(conn))
        }
    }

    /**
     * weasel#888: a custom delta that needs a transaction block of its own, the way Wolverine's inbox delta does, asks
     * [PostgresqlMigrator.runsInOneTransaction] before writing its own begin and commit. It records each answer it got.
     */
    private class TransactionAwareTableDelta(expected: Table, actual: Table?) : TableDelta(expected, actual) {
        val answers = ArrayList<Boolean>()

        override fun writeUpdate(migrator: Migrator, writer: SqlText) {
            val inOneTransaction = PostgresqlMigrator.runsInOneTransaction(writer)
            answers += inOneTransaction
            if (!inOneTransaction) writer.append("begin;").appendLine()
            writer.append("lock table ").appendIdentifier(expected.identifier).append(" in access exclusive mode;").appendLine()
            super.writeUpdate(migrator, writer)
            if (!inOneTransaction) writer.append("commit;").appendLine()
        }
    }

    @Test
    fun runs_in_one_transaction_is_true_for_every_command_of_a_migration_with_a_rebuild() {
        val custom = TransactionAwareTableDelta(others(true), others(false))
        val migration = SchemaMigration(listOf(TableDelta(partitioned(), unpartitioned()), custom))

        val commands = PostgresqlMigrator().buildMigrationCommands(migration, AutoCreate.CREATE_OR_UPDATE)

        assertEquals(listOf(true), custom.answers)

        // The migrator's begin and commit are the only ones in the command
        val command = commands.single { it.sql.contains("lock table ip6_partition_rebuild_lock.others") }
        assertTrue(command.explicitTransaction)
        assertEquals(2, command.sql.split("begin;").size)
        assertEquals(2, command.sql.split("commit;").size)
    }

    @Test
    fun runs_in_one_transaction_is_false_without_a_rebuild_in_the_migration() {
        // Public, so a delta outside Weasel can ask
        assertTrue(java.lang.reflect.Modifier.isPublic(PostgresqlMigrator::class.java.getMethod("runsInOneTransaction", SqlText::class.java).modifiers))

        val custom = TransactionAwareTableDelta(others(true), others(false))
        val commands = PostgresqlMigrator().buildMigrationCommands(SchemaMigration(custom), AutoCreate.CREATE_OR_UPDATE)

        assertEquals(listOf(false), custom.answers)

        val command = commands.single { it.sql.contains("lock table ip6_partition_rebuild_lock.others") }
        assertFalse(command.explicitTransaction)
        assertTrue(command.sql.contains("begin;"))
        assertTrue(command.sql.contains("commit;"))

        // Nor for a delta written out on its own
        assertFalse(PostgresqlMigrator.runsInOneTransaction(SqlText()))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun runs_in_one_transaction_inside_a_migration_script(transactional: Boolean) {
        val custom = TransactionAwareTableDelta(others(true), others(false))
        val migrator = PostgresqlMigrator().also { it.isTransactional = transactional }

        migrator.writeScript(SqlText()) { m, w -> SchemaMigration(custom).writeAllUpdates(w, m, AutoCreate.ALL) }

        // The DO block of a transactional script is one transaction, and has no begin or commit to offer
        assertEquals(listOf(transactional), custom.answers)
    }

    @Test
    fun a_custom_delta_that_asks_stays_in_the_migrators_transaction() {
        startWithOneRow()
        PartitionTesting.create(others(false))

        Db.connect().use { conn ->
            val custom = TransactionAwareTableDelta(others(true), others(false).fetchExisting(conn))

            // Fails on create, after the rebuild and the custom delta, in the same command
            val broken = Table("ip6_partition_rebuild_lock.broken").apply { addColumn("id", "not_a_type").asPrimaryKey() }
            val migration = partitioningMigration(conn, custom, SimpleSchemaObjectDelta(broken, SchemaPatchDifference.CREATE))

            assertThrows<Exception> { PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE) }

            // A commit of its own would have ended the migrator's transaction after the custom delta, and left the
            // rebuild and the new column in place
            assertFalse(isPartitioned())
            assertTrue(others(true).findDelta(conn).difference != SchemaPatchDifference.NONE)
            assertTrue(rowExists(1))
            assertEquals(listOf(true), custom.answers)
        }
    }

    @Test
    fun a_migration_without_a_rebuild_is_unchanged() {
        val created = Table("ip6_partition_rebuild_lock.created").apply { addColumn("id", "integer").asPrimaryKey() }
        val migration = SchemaMigration(listOf(SimpleSchemaObjectDelta(created, SchemaPatchDifference.CREATE)))

        val commands = PostgresqlMigrator().buildMigrationCommands(migration, AutoCreate.CREATE_OR_UPDATE)

        assertTrue(commands.all { !it.explicitTransaction })
        assertTrue(commands.none { it.sql.contains("begin;") })
    }
}
