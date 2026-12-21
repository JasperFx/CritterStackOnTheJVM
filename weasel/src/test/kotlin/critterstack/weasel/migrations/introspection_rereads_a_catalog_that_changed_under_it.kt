package critterstack.weasel.migrations

import critterstack.weasel.schema.ExceptionChain
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Weasel.Core.Tests `introspection_rereads_a_catalog_that_changed_under_it` (weasel#723), on PostgreSQL. */
class introspection_rereads_a_catalog_that_changed_under_it {
    private class RacedException : RuntimeException("the catalog changed under the read")

    private class RetryingMigrator : PostgresqlMigrator() {
        override fun isConcurrentIntrospectionFailure(exception: Throwable): Boolean =
            ExceptionChain.flatten(exception).any { it is RacedException }
    }

    private class RacingSchemaObject(name: String, private val failures: Int) : CountingSchemaObject(name) {
        override fun onRead() {
            if (attempts <= failures) throw RacedException()
        }
    }

    @Test
    fun a_read_that_raced_an_applier_is_read_again() {
        val thing = RacingSchemaObject("m6_thing", failures = 1)
        val migration = Db.connect().use { SchemaMigration.determine(it, RetryingMigrator(), thing) }
        assertEquals(1, migration.deltas.size)
        assertEquals(2, thing.attempts, "the raced read should have been made a second time")
    }

    @Test
    fun a_read_that_keeps_racing_gives_up_and_reports_the_failure() {
        val thing = RacingSchemaObject("m6_thing", failures = Int.MAX_VALUE)
        Db.connect().use { conn -> assertThrows<RacedException> { SchemaMigration.determine(conn, RetryingMigrator(), thing) } }
        assertEquals(3, thing.attempts, "three attempts including the first, then the failure surfaces")
    }

    @Test
    fun a_migrator_that_has_not_opted_in_reads_once_and_reports() {
        val thing = RacingSchemaObject("m6_thing", failures = 1)
        Db.connect().use { conn -> assertThrows<RacedException> { SchemaMigration.determine(conn, PostgresqlMigrator(), thing) } }
        assertEquals(1, thing.attempts)
    }

    /** Only PostgreSQL is ported: it, and the base, answer false. */
    @Test
    fun only_firebird_and_sql_server_treat_an_introspection_failure_as_transient() {
        val boom = RacedException()
        assertFalse(PostgresqlMigrator().isConcurrentIntrospectionFailure(boom))
        assertFalse(Migrator().isConcurrentIntrospectionFailure(boom))
    }
}
