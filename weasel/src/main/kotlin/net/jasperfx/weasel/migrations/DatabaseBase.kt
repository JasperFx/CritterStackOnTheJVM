package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaMigrationException
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.tables.Table
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import net.jasperfx.internal.ClassLookup

/** Where a database's connections come from. A plain interface, so Java can pass `dataSource::getConnection`. */
fun interface ConnectionSource {
    fun open(): Connection
}

/**
 * The migration machinery of a database: Weasel's `DatabaseBase<TConnection>`. Blocking, on JDBC; one class instead of
 * Weasel's async and sync pairs.
 */
abstract class DatabaseBase(
    logger: MigrationLogger,
    override var autoCreate: AutoCreate,
    final override val migrator: Migrator,
    identifier: String,
    private val connectionSource: ConnectionSource,
) : Database {
    // Asked on every operation, written once per feature, emptied as a whole (#27)
    private val checks = ClassLookup<Boolean>()
    private val migrateLocker = TimedLock()
    private val initializers = ArrayList<DatabaseInitializer>()

    /** Where migration DDL is reported. Swappable, as Weasel's `IDatabaseWithMigrationLogger`. */
    var migrationLogger: MigrationLogger = logger

    final override var identifier: String = identifier
        protected set

    override var id: DatabaseId = DatabaseId.tryParse(identifier) ?: DatabaseId("", identifier)
        protected set

    /** What a full apply does when it cannot attain the global lock (#308). */
    var resourceMigrationFailureMode: ResourceMigrationFailureMode = ResourceMigrationFailureMode.FAIL_FAST

    override val tenantIds: MutableList<String> = ArrayList()

    fun addInitializer(initializer: DatabaseInitializer) {
        initializers += initializer
    }

    override fun allSchemaNames(): List<String> = allObjects().map { it.identifier.schema.value }.distinct()

    override fun allObjects(): List<SchemaObject> = buildFeatureSchemas().flatMap { it.objects }

    /** A new connection, not yet used. */
    open fun createConnection(): Connection = connectionSource.open()

    override fun assertConnectivity() {
        createConnection().use { it.isValid(5) }
    }

    private fun initializeSchema(conn: Connection) {
        for (initializer in initializers) initializer.initialize(conn)
    }

    override fun createMigration(group: FeatureSchema): SchemaMigration = createConnection().use { conn ->
        initializeSchema(conn)
        SchemaMigration.determine(conn, migrator, group.objects)
    }

    /** The migration of the feature registered under [featureType]: Weasel's `CreateMigrationAsync(Type)`. */
    fun createMigration(featureType: Class<*>): SchemaMigration {
        val feature = buildFeatureSchemas().firstOrNull { it.storageType == featureType }
            ?: throw IllegalArgumentException("Type '${featureType.name}' is an unknown storage type") // sql-gate: an exception message, not SQL
        return createMigration(feature)
    }

    override fun toDatabaseScript(): String {
        val schemaNames = allObjects().flatMap { it.allNames() }.map { it.schema.value }.distinct()
        applyPostProcessingIfAny()
        val writer = SqlText()
        migrator.writeScript(writer) { m, w ->
            m.writeSchemaCreationSql(schemaNames, w)
            // In dependency order, not buildFeatureSchemas order: a table's referenced table may belong to another
            // feature, and sorting inside a feature cannot reach that (weasel#677)
            for (group in FeatureSchemaOrdering.inDependencyOrder(buildFeatureSchemas())) group.writeFeatureCreation(m, w)
        }
        return writer.toString()
    }

    private fun applyPostProcessingIfAny() {
        val objects = allObjects()
        for (o in objects) if (o is Table) o.postProcess(objects)
    }

    override fun writeCreationScriptToFile(filename: Path) {
        filename.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        initializeSchemaWithNewConnection()
        Files.writeString(filename, toDatabaseScript())
    }

    private fun initializeSchemaWithNewConnection() {
        if (initializers.isEmpty()) return
        createConnection().use { initializeSchema(it) }
    }

    /**
     * One script per feature, a `schemas.sql` for the non-default schemas, and an `all.sql` that runs them in order:
     * Weasel's `WriteScriptsByTypeAsync`. The features are written in dependency order ([FeatureSchemaOrdering]). The
     * directory is cleaned first, and created when it is not there.
     */
    override fun writeScriptsByType(directory: Path) {
        applyPostProcessingIfAny()
        if (Files.exists(directory)) {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).filter { it != directory }.forEach { Files.delete(it) } }
        }
        Files.createDirectories(directory)
        initializeSchemaWithNewConnection()

        val scriptNames = ArrayList<String>()
        val schemaNames = allObjects().flatMap { it.allNames() }.map { it.schema.value }.distinct().filter { it != migrator.defaultSchemaName }
        if (schemaNames.isNotEmpty()) {
            scriptNames += "schemas.sql"
            migrator.writeTemplatedFile(directory.resolve("schemas.sql")) { m, w -> m.writeSchemaCreationSql(schemaNames, w) }
        }

        // all.sql runs these in the order they are written here, and each feature is its own file: only this orders
        // across them
        for (feature in FeatureSchemaOrdering.inDependencyOrder(buildFeatureSchemas())) {
            val scriptName = feature.identifier + ".sql"
            scriptNames += scriptName
            migrator.writeTemplatedFile(directory.resolve(scriptName)) { m, w -> feature.writeFeatureCreation(m, w) }
        }

        Files.writeString(directory.resolve("all.sql"), scriptNames.joinToString("") { migrator.toExecuteScriptLine(it) + System.lineSeparator() })
    }

    override fun createMigration(): SchemaMigration {
        applyPostProcessingIfAny()
        val objects = possiblyCheckForSchemas(allObjects())
        return createConnection().use { conn ->
            initializeSchema(conn)
            SchemaMigration.determine(conn, migrator, objects)
        }
    }

    /** A hook to put a schema check in front of the objects: [PostgresqlDatabase] adds one. */
    protected open fun possiblyCheckForSchemas(objects: List<SchemaObject>): List<SchemaObject> = objects

    override fun applyAllConfiguredChangesToDatabase(override: AutoCreate?, reconnectionOptions: ReconnectionOptions?): SchemaPatchDifference =
        applyAllConfiguredChangesToDatabase(NulloGlobalLock, override, reconnectionOptions)

    /**
     * Throw [DatabaseValidationException] with the DDL that would make the database match: Weasel's
     * `AssertDatabaseMatchesConfigurationAsync`. Drift no incremental migration can express is still reported as a
     * validation failure, with the refusal as its cause (weasel#601); every configured object missing gets a note about
     * privilege-filtered catalogs (weasel#598).
     */
    override fun assertDatabaseMatchesConfiguration() {
        val patch = createMigration()
        if (patch.difference == SchemaPatchDifference.NONE) return

        val writer = SqlText()
        try {
            patch.writeAllUpdates(writer, migrator, AutoCreate.CREATE_OR_UPDATE)
        } catch (e: SchemaMigrationException) {
            throw DatabaseValidationException(identifier, describeUnappliableDrift(patch, e), e)
        }

        throw DatabaseValidationException(identifier, writer.toString() + describeTotalAbsence(patch))
    }

    private fun describeUnappliableDrift(patch: SchemaMigration, refusal: SchemaMigrationException): String {
        val body = "Database has changes that cannot be applied incrementally: ${refusal.message}${System.lineSeparator()}"
        return try {
            val all = SqlText()
            patch.writeAllUpdates(all, migrator, AutoCreate.ALL)
            body + System.lineSeparator() + all
        } catch (_: Exception) {
            body
        }
    }

    /** Release the pool behind a connection through the migrator: Weasel's `ReleaseConnectionPoolAsync`. */
    override fun releaseConnectionPool() {
        migrator.releaseConnectionPool(null)
    }

    /**
     * Apply every configured change under [globalLock]: Weasel's `ApplyAllConfiguredChangesToDatabaseAsync`.
     * [AutoCreate.NONE] is overridden to CREATE_OR_UPDATE: an explicit apply always applies. With fingerprinting on, a
     * matching stamp returns NONE without the lock or any introspection. A lock attempt that reports the database
     * unavailable reconnects (the abandoned connection closed first, weasel#664). The lock is released on failure too
     * (weasel#659), and a failure to release never replaces the migration's own failure.
     */
    @JvmOverloads
    fun applyAllConfiguredChangesToDatabase(
        globalLock: GlobalLock,
        override: AutoCreate? = null,
        reconnectionOptions: ReconnectionOptions? = null,
    ): SchemaPatchDifference {
        var autoCreate = override ?: this.autoCreate
        if (autoCreate == AutoCreate.NONE) autoCreate = AutoCreate.CREATE_OR_UPDATE

        val objects = allObjects()
        assertValidIdentifiers(objects)
        for (o in objects) if (o is Table) o.postProcess(objects)

        val fingerprint = if (migrator.useSchemaFingerprinting) SchemaFingerprint.computeFingerprint(migrator, objects) else null

        var conn: Connection? = null
        var holdsGlobalLock = false
        try {
            conn = createConnection()

            if (fingerprint != null && SchemaFingerprint.hasStamp(conn, migrator, fingerprint)) {
                markAllFeaturesAsChecked()
                return SchemaPatchDifference.NONE
            }

            val (maxReconnectionCount, delayInMs) = reconnectionOptions ?: ReconnectionOptions.DEFAULT
            var reconnectionCount = 0
            var result: AttainLockResult
            while (true) {
                result = globalLock.tryAttainLock(conn!!)
                if (!result.shouldReconnect || ++reconnectionCount >= maxReconnectionCount) break

                closeQuietly(conn)
                conn = null
                Thread.sleep(reconnectionCount.toLong() * delayInMs)
                conn = createConnection()
            }

            if (result.succeeded) {
                holdsGlobalLock = true

                // Another replica may have applied and stamped while this one waited for the lock
                if (fingerprint != null && SchemaFingerprint.hasStamp(conn!!, migrator, fingerprint)) {
                    markAllFeaturesAsChecked()
                    globalLock.releaseLock(conn)
                    holdsGlobalLock = false
                    return SchemaPatchDifference.NONE
                }

                initializeSchema(conn!!)
                val patch = SchemaMigration.determine(conn, migrator, objects)
                if (patch.difference != SchemaPatchDifference.NONE) {
                    migrator.applyAll(conn, patch, autoCreate, migrationLogger)
                    migrationApplied(patch)
                }

                if (fingerprint != null) SchemaFingerprint.record(conn, migrator, fingerprint)

                markAllFeaturesAsChecked()
                globalLock.releaseLock(conn)
                holdsGlobalLock = false
                return patch.difference
            }

            if (resourceMigrationFailureMode == ResourceMigrationFailureMode.CONTINUE_ON_FAILURES) return SchemaPatchDifference.NONE

            throw GlobalLockUnavailableException(
                "Unable to attain the global lock in time to apply database changes. Another replica is usually " +
                    "applying them; set ResourceMigrationFailureMode.ContinueOnFailures to let a replica that loses " +
                    "this race start against the schema the winner is applying.",
            )
        } catch (e: Throwable) {
            val c = conn
            if (holdsGlobalLock && c != null) {
                try {
                    globalLock.releaseLock(c)
                } catch (_: Exception) {
                    // The migration failure is the one to report.
                }
            }
            throw e
        } finally {
            conn?.let { closeQuietly(it) }
        }
    }

    private fun closeQuietly(conn: Connection) {
        try {
            conn.close()
        } catch (_: Exception) {
            // Being discarded either way.
        }
    }

    open fun resetSchemaExistenceChecks() = checks.clear()

    /**
     * Create or update the storage of [featureType] and what it depends on, once per process: Weasel's
     * `EnsureStorageExistsAsync`. Nothing happens under [AutoCreate.NONE].
     */
    fun ensureStorageExists(featureType: Class<*>) {
        if (autoCreate == AutoCreate.NONE) return
        ensureStorageExists(ArrayList(), featureType)
    }

    /** The feature for [featureType]: Weasel's `FindFeature`. None by default. */
    open fun findFeature(featureType: Class<*>): FeatureSchema? = null

    fun markAllFeaturesAsChecked() {
        for (feature in buildFeatureSchemas()) checks.put(feature.storageType, true)
    }

    private fun ensureStorageExists(types: MutableList<Class<*>>, featureType: Class<*>) {
        if (checks.containsKey(featureType)) return
        val feature = findFeature(featureType) ?: throw IllegalArgumentException("Unknown feature type ${featureType.name}")
        if (checks.containsKey(feature.storageType)) {
            checks.put(featureType, true)
            return
        }
        if (featureType in types) return
        types += featureType

        initializeSchemaWithNewConnection()
        for (dependentType in feature.dependentTypes()) ensureStorageExists(types, dependentType)
        generateOrUpdateFeature(featureType, feature, false)
    }

    /**
     * The names the objects would write into DDL, through [Migrator.assertValidIdentifier] (and, for a table, its
     * column and constraint names through [Migrator.assertValidLocalIdentifier]): weasel#448.
     */
    private fun assertValidIdentifiers(objects: List<SchemaObject>) {
        for (o in objects) {
            for (name in o.allNames()) migrator.assertValidIdentifier(name.name.value)
            if (o is Table) for (name in o.localIdentifiers()) migrator.assertValidLocalIdentifier(name)
        }
    }

    protected fun generateOrUpdateFeature(featureType: Class<*>, feature: FeatureSchema, skipPostProcessing: Boolean) {
        if (checks.containsKey(featureType)) {
            registerCheck(featureType, feature)
            return
        }

        val schemaObjects = feature.objects
        assertValidIdentifiers(schemaObjects)

        if (!skipPostProcessing) {
            val all = allObjects()
            for (o in schemaObjects) if (o is Table) o.postProcess(all)
        }

        migrateLocker.lock(Duration.ofSeconds(5), "applying the schema for ${featureType.simpleName}").use {
            if (checks.containsKey(featureType)) {
                registerCheck(featureType, feature)
                return
            }
            executeMigration(schemaObjects)
            registerCheck(featureType, feature)
        }
    }

    private fun executeMigration(schemaObjects: List<SchemaObject>) {
        connectionSource.open().use { conn ->
            initializeSchema(conn)
            val migration = SchemaMigration.determine(conn, migrator, schemaObjects)
            if (migration.difference == SchemaPatchDifference.NONE) return
            migration.assertPatchingIsValid(autoCreate)
            migrator.applyAll(conn, migration, autoCreate, migrationLogger)
            migrationApplied(migration)
        }
    }

    /**
     * A migration was applied, by an apply of every configured change or at a feature's first use: [migration] holds
     * the deltas it was computed from, so each object as the database held it before. For a database that has
     * something to say about what it replaced; the statements themselves go to the [migrationLogger]. Nothing by
     * default. Called on the migrating thread, before the migration's connection is closed and, for an apply, while
     * the global lock is held: it must not use the database.
     */
    protected open fun migrationApplied(migration: SchemaMigration) {}

    private fun registerCheck(featureType: Class<*>, feature: FeatureSchema) {
        checks.put(featureType, true)
        if (feature.storageType != featureType) checks.put(feature.storageType, true)
    }

    private companion object {
        /**
         * Every configured object missing, and more than one of them, is the shape a privilege-filtered catalog read
         * produces (weasel#598): say so. One missing object is an ordinary migration.
         */
        fun describeTotalAbsence(patch: SchemaMigration): String {
            var absent = 0
            for (delta in patch.deltas) {
                when (delta.difference) {
                    SchemaPatchDifference.NONE -> continue
                    SchemaPatchDifference.CREATE -> absent++
                    else -> return ""
                }
            }
            if (absent < 2) return ""
            val nl = System.lineSeparator()
            return "$nl${nl}Note: all $absent of the configured objects are reported as missing. If this database is not " +
                "actually empty, the connection's role may not have privileges on the objects that are already there -- " +
                "catalog introspection is filtered by privilege, so an object the role cannot see reads back exactly like " +
                "one that does not exist. Check the role's grants before treating this as schema drift."
        }
    }
}
