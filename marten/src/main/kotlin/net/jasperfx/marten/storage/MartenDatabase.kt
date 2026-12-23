package net.jasperfx.marten.storage

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.StartupChecks
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.schema.EventStoreFeature
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.locks.AdvisoryLocks
import net.jasperfx.weasel.migrations.AttainLockResult
import net.jasperfx.weasel.migrations.FeatureSchema
import net.jasperfx.weasel.migrations.GlobalLock
import net.jasperfx.weasel.migrations.PostgresqlDatabase
import net.jasperfx.weasel.migrations.ReconnectionOptions
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaPatchDifference
import java.sql.Connection
import java.time.Duration

/**
 * The database of one store: Marten's `MartenDatabase`, the schema half. It knows the store's features (Marten's
 * `StorageFeatures.AllActiveFeatures`), applies them under the store's advisory lock, and runs the store's
 * [StartupChecks] before it migrates anything.
 *
 * Everything here belongs to one store: the features, the migrator, the record of which features were checked. Two
 * stores in one JVM share nothing, not even when they are over one database.
 *
 * The data source is the application's: [close] leaves it open.
 */
internal class MartenDatabase(val options: StoreOptions) : PostgresqlDatabase(
    options.migrationLogger,
    options.autoCreate,
    PostgresqlMigrator().also { it.nameDataLength = options.nameDataLength },
    options.storeName,
    options.dataSource,
    false,
) {
    val systemFunctions = SystemFunctionsFeature(Identifier.of(options.databaseSchemaName), migrator)
    val deadLetterEvents = DeadLetterEventFeature(Identifier.of(options.events.databaseSchemaName), migrator)
    val eventStore = EventStoreFeature(Identifier.of(options.events.databaseSchemaName), options.events, migrator)
    private val extended = ExtendedObjectsFeature(options.extendedSchemaObjects, migrator)

    // Built once: the options never change after the store is built. Marten leaves the Extended feature out while
    // nothing is registered (marten StorageFeatures.HasRuntimeStorageFor).
    private val features: List<FeatureSchema> =
        if (options.extendedSchemaObjects.isEmpty()) listOf(systemFunctions, deadLetterEvents, eventStore)
        else listOf(systemFunctions, extended, deadLetterEvents, eventStore)

    private val applyLock = ApplyChangesLock(options.applyChangesLockId, options.applyChangesLockTimeout)

    /** True once the startup checks passed on this store. A failed check is made again on the next use. */
    @Volatile private var startupChecked = false

    override fun buildFeatureSchemas(): List<FeatureSchema> = features

    /**
     * The feature for [featureType]: a feature's own class, or [EventEnvelope] for the event store, as Marten keys it
     * by `IEvent`. A handful of fixed features, looked up once per type: [ensureStorageExists] remembers the answer.
     * Document types join this with document storage, through a `ClassLookup`.
     */
    override fun findFeature(featureType: Class<*>): FeatureSchema? =
        if (featureType == EventEnvelope::class.java) eventStore else features.firstOrNull { it.storageType == featureType }

    /**
     * Apply every configured change under the store's advisory lock ([StoreOptions.applyChangesLockId], waited for up
     * to [StoreOptions.applyChangesLockTimeout]), after the startup checks. Throws when the lock cannot be had in time.
     */
    override fun applyAllConfiguredChangesToDatabase(override: AutoCreate?, reconnectionOptions: ReconnectionOptions?): SchemaPatchDifference {
        runStartupChecks()
        return applyAllConfiguredChangesToDatabase(applyLock, override, reconnectionOptions)
    }

    override fun assertDatabaseMatchesConfiguration() {
        runStartupChecks()
        super.assertDatabaseMatchesConfiguration()
    }

    /**
     * Marten's `EnsureStorageExistsAsync`: check and migrate the storage of [featureType] the first time it is used,
     * and never under [AutoCreate.NONE]. The startup checks are made first, once per store, in every mode: they are
     * about what the store may do with the database, not about creating it.
     */
    fun ensureStorage(featureType: Class<*>) {
        if (!startupChecked) runStartupChecks()
        ensureStorageExists(featureType)
    }

    /** Make the [StartupChecks] on a connection of their own, and throw the first that fails. */
    fun runStartupChecks() {
        val findings = createConnection().use { StartupChecks.read(it, options) }
        StartupChecks.assertPassed(findings, options)
        startupChecked = true
    }
}

/**
 * The lock a full apply holds: Marten's `ApplyChangesLockId`, tried until it is had or the wait is over as
 * `MartenActivator` does it, 50 ms apart at first and doubling to 250 ms. A lock attempt that finds the session gone
 * returns at once, for the caller to reconnect.
 */
internal class ApplyChangesLock(private val lockId: Int, private val timeout: Duration) : GlobalLock {
    override fun tryAttainLock(conn: Connection): AttainLockResult {
        val deadline = System.nanoTime() + timeout.toNanos()
        var delayMs = 50L
        while (true) {
            val result = AdvisoryLocks.tryGetGlobalLock(conn, lockId)
            if (result.succeeded || result.shouldReconnect) return result
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) return result
            Thread.sleep(minOf(delayMs, remainingMs))
            delayMs = minOf(delayMs * 2, 250L)
        }
    }

    override fun releaseLock(conn: Connection) = AdvisoryLocks.releaseGlobalLock(conn, lockId)
}
