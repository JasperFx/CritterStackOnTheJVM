package critterstack.weasel.migrations

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaPatchDifference
import java.nio.file.Path
import java.util.concurrent.ThreadLocalRandom

/** A database the store migrates: Weasel's `IDatabase`. */
interface Database {
    fun describe(): DatabaseDescriptor

    val autoCreate: AutoCreate

    val migrator: Migrator

    val identifier: String

    val id: DatabaseId

    /** With multi-tenancy, the tenants this database holds. */
    val tenantIds: MutableList<String>

    fun buildFeatureSchemas(): List<FeatureSchema>

    /** Every schema the known objects live in. */
    fun allSchemaNames(): List<String>

    fun allObjects(): List<SchemaObject>

    /** The migration of one feature. */
    fun createMigration(group: FeatureSchema): SchemaMigration

    /** The creation script of the whole database. */
    fun toDatabaseScript(): String

    fun writeCreationScriptToFile(filename: Path)

    fun writeScriptsByType(directory: Path)

    /** The migration of every feature. */
    fun createMigration(): SchemaMigration

    /** Apply every configured change: Weasel's `ApplyAllConfiguredChangesToDatabaseAsync`. */
    fun applyAllConfiguredChangesToDatabase(override: AutoCreate?, reconnectionOptions: ReconnectionOptions?): SchemaPatchDifference

    /** [applyAllConfiguredChangesToDatabase] with the database's own [autoCreate] and default reconnection. */
    fun applyAllConfiguredChangesToDatabase(): SchemaPatchDifference = applyAllConfiguredChangesToDatabase(null, null)

    /** Throw [DatabaseValidationException] when the database does not match the configuration. */
    fun assertDatabaseMatchesConfiguration()

    fun assertConnectivity()

    /** Release this database's pooled connections (weasel#356). Nothing by default. */
    fun releaseConnectionPool() {}

    /** The migration as a patch file and its drop file: Weasel's `WriteMigrationFileAsync` extension. */
    fun writeMigrationFile(filename: Path) = migrator.writeMigrationFile(filename, createMigration())
}

/** Weasel's `DatabaseExtensions`. */
object Databases {
    /** The longest backoff between retries: Weasel's `MaxRetryDelayMs`. */
    const val MAX_RETRY_DELAY_MS: Int = 30_000

    /**
     * Apply every configured change, retrying an attempt the server refused a connection for
     * ([Migrator.isTransientConnectionFailure], weasel#356) with an exponential backoff, and releasing the pool before
     * each retry: Weasel's `ApplyAllConfiguredChangesWithRetriesAsync`. A failure to release the pool never replaces
     * the failure being retried.
     */
    @JvmStatic
    @JvmOverloads
    fun applyAllConfiguredChangesWithRetries(database: Database, maxAttempts: Int = 3, baseDelayMs: Int = 1000): SchemaPatchDifference {
        var attempt = 1
        while (true) {
            try {
                return database.applyAllConfiguredChangesToDatabase()
            } catch (e: Exception) {
                if (attempt >= maxAttempts || !database.migrator.isTransientConnectionFailure(e)) throw e
                try {
                    database.releaseConnectionPool()
                } catch (_: Exception) {
                    // Releasing is an optimisation; it must not turn a recoverable refusal into a hard failure.
                }
                Thread.sleep(backoffDelayMs(attempt, baseDelayMs).toLong())
                attempt++
            }
        }
    }

    /** `baseDelayMs * 2^(attempt-1)`, clamped to [MAX_RETRY_DELAY_MS] rather than overflowing, plus up to 100 ms of jitter. */
    @JvmStatic
    fun backoffDelayMs(attempt: Int, baseDelayMs: Int): Int {
        val doublings = minOf(attempt - 1, 30).coerceAtLeast(0)
        val delay = minOf(baseDelayMs.toLong() shl doublings, MAX_RETRY_DELAY_MS.toLong())
        return delay.toInt() + ThreadLocalRandom.current().nextInt(0, 100)
    }
}

/** Kotlin: `database.applyAllConfiguredChangesWithRetries()`. */
fun Database.applyAllConfiguredChangesWithRetries(maxAttempts: Int = 3, baseDelayMs: Int = 1000): SchemaPatchDifference =
    Databases.applyAllConfiguredChangesWithRetries(this, maxAttempts, baseDelayMs)
