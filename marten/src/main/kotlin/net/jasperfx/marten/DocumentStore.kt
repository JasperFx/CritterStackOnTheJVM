package net.jasperfx.marten

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.TagValuePage
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.events.SequenceAnswers
import net.jasperfx.marten.events.TagValueListing
import net.jasperfx.marten.events.StoreEventRegistry
import net.jasperfx.marten.events.DeleteStream
import net.jasperfx.marten.events.TombstoneWriter
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.marten.sessions.AggregateWriteCaching
import net.jasperfx.marten.sessions.AutoClosingLifetime
import net.jasperfx.marten.sessions.BoundLifetime
import net.jasperfx.marten.sessions.HeldTransactionLifetime
import net.jasperfx.marten.sessions.IdentityMap
import net.jasperfx.marten.sessions.JoinedLifetime
import net.jasperfx.marten.sessions.ReadOnlySession
import net.jasperfx.marten.sessions.SessionCore
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.marten.storage.BulkInsertion
import net.jasperfx.marten.storage.DocumentStorageRegistry
import net.jasperfx.marten.storage.MartenDatabase
import net.jasperfx.weasel.AttemptContext
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.CompositeCache
import net.jasperfx.weasel.OwnedTransactions
import net.jasperfx.weasel.RetryPolicy
import net.jasperfx.weasel.TransactionStrategy
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.migrations.Database
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaPatchDifference
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The store: Marten's `DocumentStore`. A singleton, one per store and shared by every thread; an application may have
 * several, each with its own [StoreOptions.storeName]. Everything a store keeps (its schema objects, which of them it
 * has checked, its migrator) is its own: nothing is global or static, so two stores never see each other, whether
 * they are over two databases or two schemas of one.
 *
 * Built from [StoreOptions]: `StoreOptions.builder(dataSource)…buildStore()`, or [forOptions]. Building a store opens
 * no connection.
 *
 * The data source belongs to the application. [close] does not close it.
 */
class DocumentStore private constructor(
    /** This store's settings, read-only: Marten's `IReadOnlyStoreOptions`. */
    val options: StoreOptions,
) : AutoCloseable {
    /**
     * This store's JSON serializer, built from [StoreOptions.serialization] and owned by the store: Marten's
     * `store.Serializer`. Events, documents and headers are written and read with it, and with nothing else.
     */
    val serializer: StoreSerializer = StoreSerializer(options.serialization)

    /** The event types and the tag types this store knows. Built first: the schema follows from the tag types. */
    private val eventRegistry = StoreEventRegistry(options)

    internal val database = MartenDatabase(options, serializer, eventRegistry.tagTypes())

    /** The schema: apply, assert, migrate, export. Marten's `store.Storage`. */
    val storage: StoreStorage = StoreStorage(database)

    /** Cleaning and diagnostics. Marten's `store.Advanced`. */
    val advanced: AdvancedOperations = AdvancedOperations(database, { aggregateWriteCaching.forgetEverything() }, { events }) { documents }

    val storeName: String get() = options.storeName

    /**
     * How [type] is stored: the mapping the application registered, or the default one, which a type gets the first
     * time it is asked for. Marten's `Options.Storage.MappingFor`. Throws [InvalidDocumentException] for a type that
     * cannot be a document (no id member, an id type the store has no column for).
     */
    fun <T : Any> mappingFor(type: Class<T>): DocumentMapping<T> = documents.mappingFor(type)

    // What every session of this store shares. Each is safe to share between threads, and none is static: a second
    // store has its own.
    internal val documents = DocumentStorageRegistry(database, serializer)

    /** The store's event side (#8): its registry, and what a session appends and reads with. */
    internal val events = EventStorage(options, serializer, database, eventRegistry)

    /** The aggregates kept between sessions for `fetchForWriting` (#48), for the types that opted in. */
    internal val aggregateWriteCaching = AggregateWriteCaching(options)
    internal val compositeCache = CompositeCache()
    internal val readPolicy: RetryPolicy = options.resilience.readRetryPolicy()
    internal val writePolicy: RetryPolicy = options.resilience.writeRetryPolicy()
    internal val ownedTransactions = OwnedTransactions(options.dataSource)

    /** The tombstones of the saves that failed after drawing sequence numbers (#43), written in the background. */
    internal val tombstones = TombstoneWriter(this)

    /** Keeps the sequence numbers a save read before the server refused one of its later statements (#54). */
    internal val sequenceAnswers = SequenceAnswers()

    /** Used only for `executePage`, which keeps no state (#18), by the sessions that run inside another transaction. */
    internal val pageExecutor = BatchExecutor(ownedTransactions, writePolicy).also { it.answerKeeper = sequenceAnswers }

    /**
     * Where every composite this store's sessions send is written at debug level, as SQL text with its `?`
     * placeholders and never a bound value: the JDK's `System.Logger` named [SQL_LOGGER_NAME].
     */
    internal val sqlLogger: System.Logger = System.getLogger(SQL_LOGGER_NAME)

    private val bulkInsertion = BulkInsertion(options, documents, sqlLogger)

    // ---- sessions: Marten's LightweightSession, IdentitySession, QuerySession and OpenSession ----

    /** A session that tracks nothing, for the default tenant: Marten's `LightweightSession()`. The default kind. */
    fun lightweightSession(): DocumentSession = open(SessionOptions.DEFAULTS, DocumentTracking.NONE)

    /** A lightweight session for [tenantId]. */
    fun lightweightSession(tenantId: String): DocumentSession = open(SessionOptions.forTenant(tenantId), DocumentTracking.NONE)

    /** A lightweight session with [options]; their tracking is ignored. */
    fun lightweightSession(options: SessionOptions): DocumentSession = open(options, DocumentTracking.NONE)

    /** A session with an identity map, for the default tenant: Marten's `IdentitySession()`. */
    fun identitySession(): DocumentSession = open(SessionOptions.DEFAULTS, DocumentTracking.IDENTITY_ONLY)

    /** An identity-map session for [tenantId]. */
    fun identitySession(tenantId: String): DocumentSession = open(SessionOptions.forTenant(tenantId), DocumentTracking.IDENTITY_ONLY)

    /** An identity-map session with [options]; their tracking is ignored. */
    fun identitySession(options: SessionOptions): DocumentSession = open(options, DocumentTracking.IDENTITY_ONLY)

    /** A read-only session for the default tenant: Marten's `QuerySession()`. */
    fun querySession(): QuerySession = openQuery(SessionOptions.DEFAULTS)

    /** A read-only session for [tenantId]. */
    fun querySession(tenantId: String): QuerySession = openQuery(SessionOptions.forTenant(tenantId))

    /** A read-only session with [options]; their tracking and listeners are ignored. */
    fun querySession(options: SessionOptions): QuerySession = openQuery(options)

    /** A session of the kind [options] ask for with their tracking: Marten's `OpenSession(SessionOptions)`. */
    fun openSession(options: SessionOptions): DocumentSession = open(options, options.tracking)

    private fun open(sessionOptions: SessionOptions, tracking: DocumentTracking): DocumentSession =
        SessionImpl(core(sessionOptions, tracking), tenantFor(sessionOptions), IdentityMap(), null)

    private fun openQuery(sessionOptions: SessionOptions): QuerySession =
        ReadOnlySession(core(sessionOptions, DocumentTracking.NONE), tenantFor(sessionOptions), IdentityMap(), null)

    private fun tenantFor(sessionOptions: SessionOptions): String =
        if (sessionOptions.allowAnyTenant) options.maybeCorrectTenantId(sessionOptions.tenantId) else options.resolveTenantId(sessionOptions.tenantId)

    private fun timeoutMillis(sessionOptions: SessionOptions): Long = (sessionOptions.timeout ?: options.commandTimeout).toMillis()

    private fun core(sessionOptions: SessionOptions, tracking: DocumentTracking): SessionCore {
        val timeout = timeoutMillis(sessionOptions)
        val lifetime =
            if (sessionOptions.isolationLevel == IsolationLevel.READ_COMMITTED) AutoClosingLifetime(this, timeout)
            else HeldTransactionLifetime(this, sessionOptions.isolationLevel, timeout)
        return SessionCore(this, sessionOptions, tracking, lifetime)
    }

    /**
     * A session inside one attempt of a transaction someone else runs, on that attempt's [connection]: the command
     * pipeline's. It never commits; its after-commit listeners wait for [strategy]'s real commit.
     */
    internal fun openBoundSession(
        sessionOptions: SessionOptions,
        connection: Connection,
        strategy: TransactionStrategy,
        context: AttemptContext,
        kind: CommandKind,
    ): SessionImpl {
        val lifetime = BoundLifetime(this, connection, strategy, context, timeoutMillis(sessionOptions), kind)
        return SessionImpl(SessionCore(this, sessionOptions, sessionOptions.tracking, lifetime), tenantFor(sessionOptions), IdentityMap(), null)
    }

    /** The session of a [net.jasperfx.marten.sessions.JoinedSession]: every call goes to the transaction [lifetime] finds. */
    internal fun openJoinedSession(sessionOptions: SessionOptions, strategy: TransactionStrategy): Pair<SessionImpl, JoinedLifetime> {
        val lifetime = JoinedLifetime(this, strategy, timeoutMillis(sessionOptions))
        return SessionImpl(SessionCore(this, sessionOptions, sessionOptions.tracking, lifetime), tenantFor(sessionOptions), IdentityMap(), null) to lifetime
    }

    // ---- bulk insert: Marten's BulkInsertAsync and BulkInsertDocumentsAsync ----

    /**
     * Load [documents] into their tables through PostgreSQL's `COPY`, for the default tenant: Marten's
     * `BulkInsertAsync` and its `BulkInsertDocumentsAsync`, which are one call here (`docs/marten/BULK_INSERT.md`).
     * The documents may be of any mix of types: the class of each picks its table, as in `store`, and a null among
     * them is skipped.
     *
     * - **[mode]** says what happens to a document whose id is already stored; the default, [BulkInsertMode.INSERTS_ONLY],
     *   fails the call.
     * - **[batchSize]** is how many documents one `COPY` carries, 1,000 by default as in Marten.
     * - **Ids.** A settable id that is not set gets one first, by the rule of `store`, in every mode; an immutable
     *   document with no id is refused ([DocumentIdRequiredException]). The documents keep their ids when the call fails.
     * - **One transaction.** The call runs on a connection of its own in one transaction, and a failure leaves
     *   nothing in the database. It is attempted once. Inside a Spring-managed transaction on the same data source
     *   it is refused, like every write that commits by itself.
     * - **No session.** No listener is called, nothing reaches an identity map, and the columns a session fills are
     *   left empty. The store's observer is handed each statement (`executing`).
     * - **Versions.** Every row gets a new Guid version, or revision 1; after the commit a settable version member
     *   holds it.
     *
     * The store's command timeout bounds the statements around the copies, and not a copy itself.
     */
    @JvmOverloads
    fun bulkInsert(documents: Collection<*>, mode: BulkInsertMode = BulkInsertMode.INSERTS_ONLY, batchSize: Int = DEFAULT_BULK_INSERT_BATCH_SIZE) =
        bulkInsertion.insert(tenantFor(SessionOptions.DEFAULTS), documents, mode, batchSize)

    /** [bulkInsert] for [tenantId], which a table with conjoined tenancy stores with each row and any other table ignores. */
    @JvmOverloads
    fun bulkInsert(tenantId: String, documents: Collection<*>, mode: BulkInsertMode = BulkInsertMode.INSERTS_ONLY, batchSize: Int = DEFAULT_BULK_INSERT_BATCH_SIZE) =
        bulkInsertion.insert(tenantFor(SessionOptions.forTenant(tenantId)), documents, mode, batchSize)

    /**
     * Ends the store's background work: the prefetch of HiLo blocks (#38) and the writes of the tombstones of
     * failed saves (#43). Neither starts from now on. The ones in flight are waited for, all together for at most
     * the command timeout, so a tombstone that was queued is written before this returns (Marten can lose it,
     * marten#6453). One still running then is interrupted and waited for as long again. So this returns within
     * twice the command timeout, with no thread of the store's running and no connection of the data source's in
     * its hands. Nothing else is released: the data source is the application's, and stays open. A closed store's
     * sessions go on working; a sequence then reserves each block on the calling thread, and a save that fails
     * leaves its sequence numbers unfilled, which the observer is told (`tombstoneWriteFailed`). Safe to call twice.
     */
    override fun close() = database.background.close()

    override fun toString(): String = "DocumentStore(${options.storeName})"

    companion object {
        /** The name of the `System.Logger` the sessions' SQL is written to at debug level. */
        const val SQL_LOGGER_NAME: String = "net.jasperfx.marten.sql"

        /** How many documents one `COPY` of a bulk insert carries unless the call says otherwise: Marten's 1,000. */
        const val DEFAULT_BULK_INSERT_BATCH_SIZE: Int = 1000

        /** The store for [options]: Marten's `DocumentStore.For`. */
        @JvmStatic fun forOptions(options: StoreOptions): DocumentStore = DocumentStore(options)

        /** A store over [dataSource] with every setting at Marten 10's default. */
        @JvmStatic fun forDataSource(dataSource: DataSource): DocumentStore = DocumentStore(StoreOptions.builder(dataSource).build())
    }
}

/**
 * A store's schema operations: Marten's `store.Storage` (and its `IDatabase`). The store's objects are Marten's, name
 * for name, so the DDL exported here is what a .NET Marten 10 store with the same settings creates.
 */
class StoreStorage internal constructor(private val martenDatabase: MartenDatabase) {
    /** The store's database as the migration machinery sees it: Marten's `store.Storage.Database`. */
    val database: Database get() = martenDatabase

    /**
     * Create or update everything the store is configured for, under the store's advisory lock: Marten's
     * `ApplyAllConfiguredChangesToDatabaseAsync`. An explicit apply always applies, [AutoCreate.NONE] included. The
     * startup checks run first. Throws when a check fails, when the lock cannot be had within
     * [StoreOptions.applyChangesLockTimeout], or when a change is not allowed by the mode.
     */
    @JvmOverloads
    fun applyAllConfiguredChangesToDatabase(override: AutoCreate? = null): SchemaPatchDifference =
        martenDatabase.applyAllConfiguredChangesToDatabase(override, null)

    /**
     * Throw `DatabaseValidationException`, with the DDL that would make it match, when the database is not as
     * configured: Marten's `AssertDatabaseMatchesConfigurationAsync`. The startup checks run first.
     */
    fun assertDatabaseMatchesConfiguration() = martenDatabase.assertDatabaseMatchesConfiguration()

    /** The difference between the configuration and the database: Marten's `CreateMigrationAsync`. Changes nothing. */
    fun createMigration(): SchemaMigration = martenDatabase.createMigration()

    /** The migration as a patch file and its rollback file: Marten's `WriteMigrationFileAsync`. */
    fun writeMigrationFile(filename: Path) = martenDatabase.writeMigrationFile(filename)

    /** The creation script of everything the store is configured for: Marten's `ToDatabaseScript`. Needs no database. */
    fun toDatabaseScript(): String = martenDatabase.toDatabaseScript()

    /** [toDatabaseScript] into a file, for Flyway or Liquibase: Marten's `WriteCreationScriptToFileAsync`. */
    fun writeCreationScriptToFile(filename: Path) = martenDatabase.writeCreationScriptToFile(filename)

    /**
     * One script per feature, `schemas.sql` and an `all.sql` that runs them in order: Marten's
     * `WriteScriptsByTypeAsync`. The directory is emptied first.
     */
    fun writeScriptsByType(directory: Path) = martenDatabase.writeScriptsByType(directory)

    /** Every object the store is configured for: Marten's `AllObjects`. */
    fun allObjects(): List<SchemaObject> = martenDatabase.allObjects()

    /** Every schema those objects live in: Marten's `AllSchemaNames`. */
    fun allSchemaNames(): List<String> = martenDatabase.allSchemaNames()

    /**
     * Check and migrate the event store's objects the first time they are used: Marten's
     * `EnsureStorageExistsAsync(typeof(IEvent))`. Does nothing after the first call, and never migrates under
     * [AutoCreate.NONE].
     */
    fun ensureEventStorageExists() = martenDatabase.ensureStorage(EventEnvelope::class.java)

    /** [ensureEventStorageExists] for the feature keyed by [featureType]. */
    fun ensureStorageExists(featureType: Class<*>) = martenDatabase.ensureStorage(featureType)
}

/** Marten's `EventStoreStatistics`. */
class EventStoreStatistics(
    /** Rows in `mt_events`. */
    val eventCount: Long,
    /** Rows in `mt_streams`. */
    val streamCount: Long,
    /** The last value of `mt_events_sequence`. */
    val eventSequenceNumber: Long,
) {
    override fun toString(): String = "EventStoreStatistics(eventCount=$eventCount, streamCount=$streamCount, eventSequenceNumber=$eventSequenceNumber)"
}

/** Marten's `store.Advanced`. */
class AdvancedOperations internal constructor(
    private val database: MartenDatabase,
    rowsRemoved: () -> Unit,
    private val events: () -> EventStorage,
    private val documents: () -> DocumentStorageRegistry,
) {
    /** Deleting data and schema objects. Marten's `store.Advanced.Clean`. */
    val clean: StoreCleaner = StoreCleaner(database, rowsRemoved, documents)

    /**
     * Event, stream and sequence numbers in one round trip: Marten's `FetchEventStoreStatistics`. All zero when the
     * event store's tables are not there, which is the true shape of an event store with no tables (marten#5511).
     */
    fun fetchEventStoreStatistics(): EventStoreStatistics {
        database.ensureStorage(EventEnvelope::class.java)
        val schema = Identifier.of(database.options.events.databaseSchemaName)
        val builder = CommandBuilder()
        builder.append("select count(*) from ").appendIdentifier(EventTables.name(schema, EventTables.EVENTS))
        builder.startNewCommand()
        builder.append("select count(*) from ").appendIdentifier(EventTables.name(schema, EventTables.STREAMS))
        builder.startNewCommand()
        builder.append("select last_value from ").appendIdentifier(EventTables.name(schema, EventTables.EVENT_SEQUENCE))
        return try {
            database.createConnection().use { conn ->
                conn.prepareStatement(builder.compose(null)).use { ps ->
                    ps.queryTimeout = StartupChecks.queryTimeoutSeconds(database.options)
                    builder.bind(ps)
                    check(ps.execute())
                    val events = ps.resultSet.use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                    check(ps.moreResults)
                    val streams = ps.resultSet.use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                    check(ps.moreResults)
                    val sequence = ps.resultSet.use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                    EventStoreStatistics(events, streams, sequence)
                }
            }
        } catch (e: SQLException) {
            if (e.sqlState == UNDEFINED_TABLE) EventStoreStatistics(0, 0, 0) else throw e
        }
    }

    /**
     * The values of one tag type (#51), a page at a time and in order, each with how many events carry it and the
     * first and the last of their sequences: Marten's `IEventDatabase.FetchTagValuesAsync`, for a screen that lists
     * them. One round trip on a connection of its own. Archived events do not count. The query's tenant narrows the
     * listing under conjoined tenancy and names nothing otherwise.
     *
     * A tag type the store does not have is an [IllegalArgumentException]; a store whose event tables are not there
     * has no values.
     */
    fun fetchTagValues(query: TagValueQuery): TagValuePage {
        query.assertIsWellFormed()
        return TagValueListing(events(), query).read(database, StartupChecks.queryTimeoutSeconds(database.options))
    }

    /**
     * Move the floor of [documentType]'s HiLo sequence, so that every id drawn from now on is above [floor]: Marten's
     * `ResetHiloSequenceFloor<T>(floor)`. For after documents were loaded with ids of their own (a migration from
     * another database). The sequence's row is set to the page [floor] is on, so the next id is the first of the
     * page after it.
     *
     * This store holds a new block when the call returns, and drops one it had prefetched below the floor. Another
     * store drawing from the same sequence, in this JVM, another process or a .NET application, goes on with the
     * block it holds and the one it has prefetched, and is above the floor from its next reservation. Refused for a type whose id is not numeric.
     */
    fun resetHiloSequenceFloor(documentType: Class<*>, floor: Long) = documents().storageFor(documentType).resetHiloSequenceFloor(floor)

    private companion object {
        const val UNDEFINED_TABLE = "42P01"
    }
}

/**
 * Marten's `IDocumentCleaner`: deleting documents, events and schema objects. For tests and for resetting a
 * development database; nothing here is for a running application.
 */
class StoreCleaner internal constructor(
    private val database: MartenDatabase,
    /** Told after each deletion that has committed: the store forgets the aggregates it cached. */
    private val rowsRemoved: () -> Unit,
    private val documents: () -> DocumentStorageRegistry,
) {
    private val options: StoreOptions get() = database.options

    /**
     * Empty every `mt_` table in the store's schemas: Marten's `DeleteAllDocumentsAsync`. As in Marten that is every
     * document table whoever made it, and the event tables with them; the projection floors and range marks stay,
     * because they are configuration. The event sequence is not restarted: [deleteAllEventData] does that.
     *
     * `mt_hilo` is one of those tables, as in Marten, so the HiLo sequences start again: the next numeric id of every
     * type is 1. This store forgets the blocks it holds and the ones it has prefetched at once, and waits for a
     * prefetch in flight before it empties the table; Marten goes on with the block it holds and starts again at its
     * next reservation, which can bring an id of that block back a second time. Another store over the same schema
     * is not told.
     *
     * The names are read and the tables truncated by the server, in one `DO` block: nothing read from the catalog is
     * spliced into SQL on this side (issue #1).
     */
    fun deleteAllDocuments() {
        // The event tables are emptied too: a tombstone written behind that would be a row in an emptied table
        awaitTombstones()
        // Before the table is emptied: a prefetch in flight would otherwise put its row back behind the truncate
        database.sequences.reset()
        val sql = SqlText()
        sql.append("DO \$\$ DECLARE r record; BEGIN\n")
        sql.append("FOR r IN SELECT format('%I.%I', n.nspname, c.relname) AS name FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace ")
            .append("WHERE c.relkind IN ('r', 'p') AND c.relname LIKE 'mt\\_%' AND c.relname NOT IN (")
            .appendEscapedLiteral(EventTables.PROJECTION_FLOORS).append(", ").appendEscapedLiteral(EventTables.RANGE_MARKS)
            .append(") AND n.nspname = ANY(")
        schemaArray(sql)
        sql.append(") LOOP EXECUTE 'TRUNCATE TABLE ' || r.name || ' CASCADE'; END LOOP;\n")
        sql.append("END; \$\$;")
        inTransaction { conn -> execute(conn, sql) }
        // mt_hilo was emptied with the rest, so a block held from it is forgotten: the ids start again with the documents
        database.sequences.reset()
    }

    /**
     * Delete every document of [documentType]: Marten's `DeleteDocumentsByTypeAsync`. The type's storage is ensured
     * first, as in Marten, so a type the store has not seen yet is mapped and, where the store may, its table created.
     */
    fun deleteDocumentsByType(documentType: Class<*>) {
        val registry = documents()
        registry.storageFor(documentType)
        val mapping = registry.tableMappingFor(documentType)
        val sql = SqlText()
        if (mapping.documentType == documentType) {
            sql.append("TRUNCATE TABLE ").appendIdentifier(mapping.tableName).append(" CASCADE")
        } else {
            // a sub-class of a hierarchy: its rows only, as Marten's sub-class storage truncates
            sql.append("delete from ").appendIdentifier(mapping.tableName).append(" where mt_doc_type = ")
                .appendEscapedLiteral(mapping.aliasFor(documentType))
        }
        inTransaction { conn -> execute(conn, sql) }
    }

    /**
     * Delete the documents of every type the store has a mapping for, except [documentTypes]: Marten's
     * `DeleteDocumentsExceptAsync`. A mapped type whose table does not exist yet has nothing to delete.
     */
    fun deleteDocumentsExcept(vararg documentTypes: Class<*>) {
        val kept = documentTypes.toSet()
        val tables = database.documentMappings().filter { it.documentType !in kept }.map { it.tableName }
        if (tables.isEmpty()) return
        val sql = SqlText()
        sql.append("DO \$\$ BEGIN\n")
        for (table in tables) {
            ifTableExists(sql, table.schema.value, table.name.value)
            sql.append("TRUNCATE TABLE ").appendIdentifier(table).append(" CASCADE; END IF;\n")
        }
        sql.append("END; \$\$;")
        inTransaction { conn -> execute(conn, sql) }
    }

    /**
     * Drop the table of [documentType]: Marten's `CompletelyRemoveAsync`. The next use of the type creates it again,
     * where the store may.
     */
    fun completelyRemove(documentType: Class<*>) {
        val sql = SqlText()
        sql.append("DROP TABLE IF EXISTS ").appendIdentifier(documents().mappingFor(documentType).tableName).append(" CASCADE")
        inTransaction { conn -> execute(conn, sql) }
        database.resetSchemaExistenceChecks()
    }

    /**
     * Delete every event and stream, the daemon's progress with them, and restart the event sequence at 1: Marten's
     * `DeleteAllEventDataAsync`. Projection floors and range marks stay, as in Marten: they are configuration.
     */
    fun deleteAllEventData() {
        // marten#5688: a failed save's tombstones are written in the background, at the sequence numbers it drew.
        // The sequence starts again at 1 here, so one landing afterwards would sit on a number about to be handed
        // out again, and the append that reached it would fail on the events' key. The writes in flight end first.
        awaitTombstones()
        database.ensureStorage(EventEnvelope::class.java)
        val schemaName = options.events.databaseSchemaName
        val schema = Identifier.of(schemaName)
        val sql = SqlText()
        sql.append("DO \$\$ BEGIN\n")
        sql.append("ALTER SEQUENCE IF EXISTS ").appendIdentifier(EventTables.name(schema, EventTables.EVENT_SEQUENCE)).append(" RESTART WITH 1;\n")
        for (table in TRUNCATED) {
            ifTableExists(sql, schemaName, table)
            sql.append("TRUNCATE TABLE ").appendIdentifier(EventTables.name(schema, table)).append(" CASCADE; END IF;\n")
        }
        for (table in EMPTIED) {
            ifTableExists(sql, schemaName, table)
            sql.append("delete from ").appendIdentifier(EventTables.name(schema, table)).append("; END IF;\n")
        }
        sql.append("END; \$\$;")
        inTransaction { conn -> execute(conn, sql) }
    }

    /** Delete the stream [streamId] with its events: Marten's `DeleteSingleEventStreamAsync`. For Guid stream ids. */
    @JvmOverloads
    fun deleteSingleEventStream(streamId: UUID, tenantId: String? = null) {
        require(options.events.streamIdentity == StreamIdentity.AS_GUID) { "streamId should be a String: this store's streams are identified by strings" }
        deleteStream(tenantId) { builder -> builder.appendParameter(streamId) }
    }

    /** Delete the stream [streamKey] with its events. For string stream ids. */
    @JvmOverloads
    fun deleteSingleEventStream(streamKey: String, tenantId: String? = null) {
        require(options.events.streamIdentity == StreamIdentity.AS_STRING) { "streamId should be a UUID: this store's streams are identified by Guids" }
        deleteStream(tenantId) { builder -> builder.appendParameter(streamKey) }
    }

    /**
     * One statement per tenant, or two on a store with event tag types, each a chain of data-modifying CTEs as Marten's
     * `DeleteStreamOperation` writes it ([DeleteStream]), all in one round trip and one transaction. Under conjoined tenancy with no tenant given, the stream is deleted in
     * every tenant that has one with this id.
     */
    private fun deleteStream(tenantId: String?, appendStreamId: (CommandBuilder) -> Unit) {
        database.ensureStorage(EventEnvelope::class.java)
        val schema = Identifier.of(options.events.databaseSchemaName)
        val streams = EventTables.name(schema, EventTables.STREAMS)
        val conjoined = options.events.tenancyStyle == TenancyStyle.CONJOINED
        val delete = DeleteStream(schema, conjoined, database.tagTypes, appendStreamId)
        inTransaction { conn ->
            val tenants: List<String> = when {
                !conjoined -> listOf(options.maybeCorrectTenantId(tenantId))
                !tenantId.isNullOrEmpty() -> listOf(options.resolveTenantId(tenantId))
                else -> tenantsOf(conn, streams, appendStreamId)
            }
            if (tenants.isEmpty()) return@inTransaction
            val builder = CommandBuilder()
            for ((index, tenant) in tenants.withIndex()) {
                if (index > 0) builder.startNewCommand()
                delete.appendTo(builder, tenant)
            }
            conn.prepareStatement(builder.compose(null)).use { ps ->
                ps.queryTimeout = StartupChecks.queryTimeoutSeconds(options)
                builder.bind(ps)
                ps.execute()
            }
        }
    }

    private fun tenantsOf(conn: Connection, streams: DbObjectName, appendStreamId: (CommandBuilder) -> Unit): List<String> {
        val builder = CommandBuilder()
        builder.append("select distinct tenant_id from ").appendIdentifier(streams).append(" where id = ")
        appendStreamId(builder)
        builder.append(" order by tenant_id")
        val tenants = ArrayList<String>()
        conn.prepareStatement(builder.compose(null)).use { ps ->
            ps.queryTimeout = StartupChecks.queryTimeoutSeconds(options)
            builder.bind(ps)
            ps.executeQuery().use { rs -> while (rs.next()) tenants += rs.getString(1) }
        }
        return tenants
    }

    /**
     * Drop every `mt_` table, function and sequence in the store's schemas, and the objects the application
     * registered on the store: Marten's `CompletelyRemoveAllAsync`. The next use creates them again.
     *
     * The names are read and the drops run by the server, in one `DO` block: nothing read from the catalog is spliced
     * into SQL on this side (issue #1).
     */
    fun completelyRemoveAll() {
        // marten#5688, as in deleteAllEventData
        awaitTombstones()
        val sql = SqlText()
        for (schemaObject in options.extendedSchemaObjects) schemaObject.writeDropStatement(database.migrator, sql)
        sql.append("DO \$\$ DECLARE r record; BEGIN\n")
        sql.append("FOR r IN SELECT format('%I.%I', n.nspname, c.relname) AS name FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace ")
            .append("WHERE c.relkind IN ('r', 'p') AND c.relname LIKE 'mt\\_%' AND n.nspname = ANY(")
        schemaArray(sql)
        sql.append(") LOOP EXECUTE 'DROP TABLE IF EXISTS ' || r.name || ' CASCADE'; END LOOP;\n")
        sql.append("FOR r IN SELECT format('%I.%I(%s)', n.nspname, p.proname, pg_get_function_identity_arguments(p.oid)) AS name ")
            .append("FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE p.proname LIKE 'mt\\_%' AND n.nspname = ANY(")
        schemaArray(sql)
        sql.append(") LOOP EXECUTE 'DROP FUNCTION IF EXISTS ' || r.name || ' CASCADE'; END LOOP;\n")
        sql.append("FOR r IN SELECT format('%I.%I', n.nspname, c.relname) AS name FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace ")
            .append("WHERE c.relkind = 'S' AND c.relname LIKE 'mt\\_%' AND n.nspname = ANY(")
        schemaArray(sql)
        sql.append(") LOOP EXECUTE 'DROP SEQUENCE IF EXISTS ' || r.name || ' CASCADE'; END LOOP;\n")
        sql.append("END; \$\$;")
        inTransaction { conn -> execute(conn, sql) }
        database.resetSchemaExistenceChecks()
    }

    /** Marten's `WaitForPendingTombstonesAsync`: the tombstone writes in flight end before the events are removed. */
    private fun awaitTombstones() {
        database.background.await(TombstoneWriter.THREAD_NAME)
    }

    /** `ARRAY['a', 'b']::varchar[]` of the store's schema names, each escaped as a literal. */
    private fun schemaArray(sql: SqlText) {
        sql.append("ARRAY[")
        for ((index, schemaName) in database.allSchemaNames().withIndex()) {
            if (index > 0) sql.append(", ")
            sql.appendEscapedLiteral(schemaName)
        }
        sql.append("]::varchar[]")
    }

    private fun ifTableExists(sql: SqlText, schemaName: String, table: String) {
        sql.append("IF EXISTS(SELECT * FROM information_schema.tables WHERE table_name = ").appendEscapedLiteral(table)
            .append(" AND table_schema = ").appendEscapedLiteral(schemaName).append(") THEN ")
    }

    private fun execute(conn: Connection, sql: SqlText) {
        conn.createStatement().use { statement ->
            statement.queryTimeout = StartupChecks.queryTimeoutSeconds(options)
            statement.execute(sql.toString()) // sql-gate: text written by SqlText from Identifiers and escaped literals
        }
    }

    private fun inTransaction(work: (Connection) -> Unit) {
        database.createConnection().use { conn ->
            val autoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                work(conn)
                conn.commit()
            } catch (e: Throwable) {
                try {
                    conn.rollback()
                } catch (_: SQLException) {
                    // The failure being thrown is the one to report.
                }
                throw e
            } finally {
                conn.autoCommit = autoCommit
            }
        }
        rowsRemoved()
    }

    private companion object {
        /** Marten truncates these with CASCADE. */
        val TRUNCATED: List<String> = listOf(EventTables.EVENTS, EventTables.STREAMS)

        /** Marten deletes from these. */
        val EMPTIED: List<String> = listOf(
            EventTables.PROGRESSION, EventTables.HIGH_WATER_SKIPS, EventTables.LATE_EVENTS, EventTables.PARKED_IDENTITIES,
        )
    }
}
