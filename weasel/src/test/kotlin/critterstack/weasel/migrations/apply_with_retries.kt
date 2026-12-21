package critterstack.weasel.migrations

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.util.concurrent.TimeoutException

/** Weasel.Core.Tests `Migrations/apply_with_retries` (weasel#356). */
class apply_with_retries {
    private fun apply(database: FakeDatabase) = Databases.applyAllConfiguredChangesWithRetries(database, baseDelayMs = 1)

    @Test
    fun no_retry_when_the_first_attempt_succeeds() {
        val database = FakeDatabase()
        assertEquals(SchemaPatchDifference.UPDATE, apply(database))
        assertEquals(1, database.attempts)
        assertEquals(0, database.poolReleases)
    }

    @Test
    fun retries_a_transient_connection_failure_until_it_succeeds() {
        val database = FakeDatabase(failuresBeforeSuccess = 2, failureIsTransient = true)
        assertEquals(SchemaPatchDifference.UPDATE, apply(database))
        assertEquals(3, database.attempts)
    }

    @Test
    fun releases_the_pool_before_each_retry() {
        val database = FakeDatabase(failuresBeforeSuccess = 2, failureIsTransient = true)
        apply(database)
        assertEquals(2, database.poolReleases)
    }

    @Test
    fun gives_up_after_the_maximum_number_of_attempts() {
        val database = FakeDatabase(failuresBeforeSuccess = 99, failureIsTransient = true)
        assertThrows<TimeoutException> { Databases.applyAllConfiguredChangesWithRetries(database, maxAttempts = 4, baseDelayMs = 1) }
        assertEquals(4, database.attempts)
    }

    @Test
    fun does_not_retry_a_failure_that_is_not_a_transient_connection_failure() {
        val database = FakeDatabase(failuresBeforeSuccess = 1, failureIsTransient = false)
        assertThrows<TimeoutException> { apply(database) }
        assertEquals(1, database.attempts)
        assertEquals(0, database.poolReleases)
    }

    @Test
    fun a_failure_to_release_the_pool_does_not_defeat_the_retry() {
        val database = FakeDatabase(failuresBeforeSuccess = 1, failureIsTransient = true, releaseThrows = true)
        assertEquals(SchemaPatchDifference.UPDATE, apply(database))
        assertEquals(2, database.attempts)
    }

    @Test
    fun the_backoff_doubles_per_attempt() {
        assertTrue(Databases.backoffDelayMs(1, 1000) in 1000..1100)
        assertTrue(Databases.backoffDelayMs(2, 1000) in 2000..2100)
        assertTrue(Databases.backoffDelayMs(3, 1000) in 4000..4100)
    }

    @Test
    fun the_backoff_is_clamped_rather_than_overflowing() {
        for (attempt in listOf(20, 32, 40, 1000, Int.MAX_VALUE)) {
            assertTrue(Databases.backoffDelayMs(attempt, 1000) in 0..Databases.MAX_RETRY_DELAY_MS + 100)
        }
    }

    class FakeDatabase(
        private val failuresBeforeSuccess: Int = 0,
        private val failureIsTransient: Boolean = false,
        private val releaseThrows: Boolean = false,
    ) : Database {
        var attempts = 0
        var poolReleases = 0

        override fun applyAllConfiguredChangesToDatabase(override: AutoCreate?, reconnectionOptions: ReconnectionOptions?): SchemaPatchDifference {
            attempts++
            // The exception type is irrelevant: the migrator decides what is transient
            if (attempts <= failuresBeforeSuccess) throw TimeoutException("refused")
            return SchemaPatchDifference.UPDATE
        }

        override fun releaseConnectionPool() {
            poolReleases++
            if (releaseThrows) throw IllegalStateException("the pool could not be cleared")
        }

        override val migrator: Migrator get() = FakeMigrator(failureIsTransient)
        override fun describe() = DatabaseDescriptor()
        override val autoCreate = AutoCreate.CREATE_OR_UPDATE
        override val identifier = "fake"
        override val id = DatabaseId("server", "database")
        override val tenantIds = ArrayList<String>()
        override fun buildFeatureSchemas(): List<FeatureSchema> = throw UnsupportedOperationException()
        override fun allSchemaNames(): List<String> = throw UnsupportedOperationException()
        override fun allObjects(): List<SchemaObject> = throw UnsupportedOperationException()
        override fun createMigration(group: FeatureSchema): SchemaMigration = throw UnsupportedOperationException()
        override fun toDatabaseScript(): String = throw UnsupportedOperationException()
        override fun writeCreationScriptToFile(filename: Path) = throw UnsupportedOperationException()
        override fun writeScriptsByType(directory: Path) = throw UnsupportedOperationException()
        override fun createMigration(): SchemaMigration = throw UnsupportedOperationException()
        override fun assertDatabaseMatchesConfiguration() = throw UnsupportedOperationException()
        override fun assertConnectivity() = throw UnsupportedOperationException()
    }

    class FakeMigrator(private val isTransient: Boolean) : Migrator() {
        override fun isTransientConnectionFailure(exception: Throwable): Boolean = isTransient
    }
}
