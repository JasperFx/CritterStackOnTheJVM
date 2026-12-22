package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Weasel.Postgresql.Tests `PostgresqlMigratorConcurrencyRetryTests`: the pure classifiers of weasel#293 and #918. */
class PostgresqlMigratorConcurrencyRetryTests {
    @Test
    fun serialization_failure_is_transient() = assertTrue(PostgresqlMigrator.isTransientCatalogConcurrency("40001", "could not serialize access"))

    @Test
    fun deadlock_detected_is_transient() = assertTrue(PostgresqlMigrator.isTransientCatalogConcurrency("40P01", "deadlock detected"))

    @Test
    fun internal_error_with_tuple_concurrently_updated_is_transient() =
        assertTrue(PostgresqlMigrator.isTransientCatalogConcurrency("XX000", "tuple concurrently updated"))

    @Test
    fun internal_error_matches_message_case_insensitively() =
        assertTrue(PostgresqlMigrator.isTransientCatalogConcurrency("XX000", "Tuple Concurrently Updated"))

    @Test
    fun internal_error_can_appear_inside_a_larger_message() =
        assertTrue(PostgresqlMigrator.isTransientCatalogConcurrency("XX000", "XX000: tuple concurrently updated while creating function"))

    @Test
    fun internal_error_with_an_unrelated_message_is_not_transient() =
        assertFalse(PostgresqlMigrator.isTransientCatalogConcurrency("XX000", "some other internal error"))

    @Test
    fun internal_error_with_null_message_is_not_transient() = assertFalse(PostgresqlMigrator.isTransientCatalogConcurrency("XX000", null))

    @ParameterizedTest
    @CsvSource("42P06", "23505", "42P01", "23503", "''")
    fun unrelated_sqlstates_are_not_transient(sqlState: String?) {
        assertFalse(PostgresqlMigrator.isTransientCatalogConcurrency(sqlState?.ifEmpty { null }, "tuple concurrently updated"))
    }

    @ParameterizedTest
    @CsvSource("23505,pg_catalog", "42P07,", "42P07,create_table_race", "42710,")
    fun a_lost_create_race_is_recognised(sqlState: String, schemaName: String?) {
        assertTrue(PostgresqlMigrator.isLostCreateRace(sqlState, schemaName))
    }

    @ParameterizedTest
    @CsvSource("23505,public", "23505,", "42P06,pg_catalog", "40P01,pg_catalog", ",")
    fun anything_else_is_not_a_lost_create_race(sqlState: String?, schemaName: String?) {
        assertFalse(PostgresqlMigrator.isLostCreateRace(sqlState, schemaName))
    }
}
