package critterstack.weasel.tables

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Port of Weasel.Postgresql.Tests `Tables/concurrent_creation_of_the_same_table` (weasel#918), in the schema
 * `t6_create_table_race`. `CREATE TABLE IF NOT EXISTS` is not atomic against a concurrent creator: a session that
 * passes the catalog check while another's create is uncommitted waits on it and then fails with 23505 on
 * `pg_type_typname_nsp_index` (or 42P07 / 42710). The migrator determines the migration again and applies what is
 * still missing ([PostgresqlMigrator.isLostCreateRace]); a genuine failure still fails.
 */
class concurrent_creation_of_the_same_table {
    companion object {
        const val SCHEMA = "t6_create_table_race"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun buildTable(name: String): Table {
        val table = Table("$SCHEMA.$name")
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("name", "varchar").notNull()
        table.addColumn("version", "integer")
        table.indexes += IndexDefinition("idx_${name}_name").apply { columns = listOf("name") }
        return table
    }

    /** The deterministic race: another session holds an uncommitted create of the table while the migrator runs its own. */
    @Test
    fun a_migration_that_loses_the_create_race_still_succeeds() {
        val table = buildTable("things")

        Db.connect().use { migrating ->
            val migration = SchemaMigration.determine(migrating, table)
            assertEquals(SchemaPatchDifference.CREATE, migration.difference)
            val pid = migrating.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { rs -> rs.next(); rs.getInt(1) } }

            // The other node, part way through creating the same table
            Db.connect().use { winner ->
                winner.autoCommit = false
                Db.execOn(winner, table.toCreateSql(PostgresqlMigrator()))

                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val applying = executor.submit { PostgresqlMigrator().applyAll(migrating, migration, AutoCreate.CREATE_OR_UPDATE) }
                    waitUntilBlocked(pid, applying)
                    winner.commit()

                    // Before weasel#918: 23505 on pg_type_typname_nsp_index
                    applying.get(30, TimeUnit.SECONDS)
                }
            }
        }

        assertEquals(SchemaPatchDifference.NONE, Db.connect().use { SchemaMigration.determine(it, table) }.difference)
    }

    /** The race as it happens in the wild: several sessions, each having found the table missing, all applying at once. */
    @Test
    fun many_sessions_creating_the_same_table_at_once_all_succeed() {
        val sessions = 8
        val rounds = 8
        for (round in 0 until rounds) {
            val name = "round_$round"
            val connections = (0 until sessions).map { Db.connect() }
            try {
                val migrations = connections.map { SchemaMigration.determine(it, buildTable(name)) }
                val go = CountDownLatch(1)
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val applying = connections.mapIndexed { i, conn ->
                        executor.submit {
                            go.await()
                            PostgresqlMigrator().applyAll(conn, migrations[i], AutoCreate.CREATE_OR_UPDATE)
                        }
                    }
                    go.countDown()
                    // Before weasel#918 some of these failed with 23505 (pg_type_typname_nsp_index), 42P07 or 42710
                    for (future in applying) future.get(60, TimeUnit.SECONDS)
                }
            } finally {
                connections.forEach { it.close() }
            }

            assertEquals(SchemaPatchDifference.NONE, Db.connect().use { SchemaMigration.determine(it, buildTable(name)) }.difference)
        }
    }

    private fun waitUntilBlocked(pid: Int, applying: Future<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (applying.isDone) {
                // Surfaces whatever it failed with instead of a misleading timeout
                applying.get()
                throw IllegalStateException("The migration finished without waiting on the other session")
            }
            if (Db.scalarLong("select count(*) from pg_locks where pid = ? and not granted", pid) > 0) return
            Thread.sleep(25)
        }
        throw AssertionError("The migration never blocked on the uncommitted create")
    }

    private fun applyExpectingFailure(table: Table): SQLException = Db.connect().use { c ->
        val migration = SchemaMigration.determine(c, table)
        assertThrows(SQLException::class.java) { PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE) }
    }

    /** A unique violation in a user schema is data: determining the migration again would not change it. */
    @Test
    fun a_unique_violation_in_the_data_still_fails_the_migration() {
        val table = Table("$SCHEMA.duplicated")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        createInDatabase(table)

        Db.exec("insert into t6_create_table_race.duplicated (id, name) values (?, ?), (?, ?)", 1, "same", 2, "same")

        table.indexes += IndexDefinition("idx_duplicated_name").apply { columns = listOf("name"); isUnique = true }

        assertEquals("23505", applyExpectingFailure(table).sqlState)
    }

    /** A 42P07 that no other session caused is reported, not looped on. */
    @Test
    fun a_name_that_is_genuinely_taken_still_fails_the_migration() {
        val other = Table("$SCHEMA.taken")
        other.addColumn("id", "integer").asPrimaryKey()
        createInDatabase(other)

        // An index may not share a name with a table in its schema
        val table = Table("$SCHEMA.colliding")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        table.indexes += IndexDefinition("taken").apply { columns = listOf("name") }

        assertEquals("42P07", applyExpectingFailure(table).sqlState)
    }

    /** The same for a 42710: an enum holds the table's row type name. */
    @Test
    fun a_type_that_genuinely_holds_the_name_still_fails_the_migration() {
        Db.exec("create type t6_create_table_race.occupied as enum ('one')")

        val table = Table("$SCHEMA.occupied")
        table.addColumn("id", "integer").asPrimaryKey()

        assertEquals("42710", applyExpectingFailure(table).sqlState)
    }
}
