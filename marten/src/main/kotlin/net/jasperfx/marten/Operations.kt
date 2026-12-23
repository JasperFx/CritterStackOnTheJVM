package net.jasperfx.marten

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.events.schema.EventFunctions
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.PgArrays
import net.jasperfx.weasel.PooledLongArray
import net.jasperfx.weasel.PooledStringArray
import net.jasperfx.weasel.PooledUuidArray
import net.jasperfx.weasel.SqlStates
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.util.UUID

// The Marten-shaped operations of the spikes, on a store's own schema objects (#33): every name is schema-qualified.
// A document table is given as a DbObjectName, and the event store's tables and function are named from the store's
// options. They are queued on a session (`DocumentSession.queueOperation`) or added to a unit of work.
// Document storage (`snapshot-documents`) and the event append (`event-append-complete`) replace them.

private fun upsertSql(table: DbObjectName) = SqlText()
    .append("insert into ").appendIdentifier(table).append(" (id, data, mt_version) values (?, ?::jsonb, ?) ")
    .append("on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()")
    .toString()

/** An unversioned upsert: one statement, one row affected. */
class UpsertDocument(val table: DbObjectName, val id: UUID, val json: String, val version: UUID) : StorageOperation {
    private val sql = SQL_CACHE.computeIfAbsent(table, ::upsertSql)

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: cached text built by SqlText from a DbObjectName
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(CommandException("upsert into $table affected ${result.updateCount} rows", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true

    // Read by every upsert, written once per table (#27). The spike's operation: document storage keeps its SQL on the store.
    // shared-state: the text is derived from the qualified table name alone, so it is the same for every store
    companion object { private val SQL_CACHE = net.jasperfx.internal.KeyLookup<DbObjectName, String>() }
}

/** A plain insert, so a duplicate id is a 23505 the operation translates itself. */
class InsertUser(val table: DbObjectName, val id: UUID, val json: String, val version: UUID, val userName: String?, val age: Int?) : StorageOperation {
    private val sql = SqlText().append("insert into ").appendIdentifier(table)
        .append(" (id, data, mt_version, user_name, age) values (?, ?::jsonb, ?, ?, ?)").toString()

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: text built by SqlText from a DbObjectName
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version); builder.bindString(userName)
        if (age == null) builder.bindNull(java.sql.Types.INTEGER) else builder.bindInt(age)
    }

    override fun transform(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        return if (e.sqlState == SqlStates.UNIQUE_VIOLATION && sem.table == table.name.value && sem.constraint == table.name.value + "_pkey")
            DocumentAlreadyExistsException("Document ${table.name.value}/$id already exists", e) else null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true
}

/** Optimistic update: zero rows affected means the version moved. Uses the statement's OWN count (#5502). */
class OptimisticUpdate(val table: DbObjectName, val id: UUID, val json: String, val expected: UUID, val newVersion: UUID) : StorageOperation {
    private val sql = SqlText().append("update ").appendIdentifier(table)
        .append(" set data = ?::jsonb, mt_version = ?, mt_last_modified = now() where id = ? and mt_version = ?").toString()

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: text built by SqlText from a DbObjectName
        builder.bindString(json); builder.bindUuid(newVersion); builder.bindUuid(id); builder.bindUuid(expected)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount == 0L) failures.add(ConcurrencyException("${table.name.value}/$id was not at version $expected"))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
}

/** The store's `mt_streams`, schema-qualified. */
internal fun streamsTable(options: StoreOptions): DbObjectName =
    EventTables.name(Identifier.of(options.events.databaseSchemaName), EventTables.STREAMS)

/** The store's `mt_events`, schema-qualified. */
internal fun eventsTable(options: StoreOptions): DbObjectName =
    EventTables.name(Identifier.of(options.events.databaseSchemaName), EventTables.EVENTS)

/** The version-check select (FetchForWriting / AssertStreamVersion shape), on a store's `mt_streams`. */
class AssertStreamVersion(private val streams: DbObjectName, val streamId: UUID, val expected: Long, val forUpdate: Boolean) : StorageOperation {
    /** On the streams of the store with [options]. */
    @JvmOverloads
    constructor(options: StoreOptions, streamId: UUID, expected: Long, forUpdate: Boolean = false) : this(streamsTable(options), streamId, expected, forUpdate)

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select version from ").appendIdentifier(streams).append(" where id = ").appendParameter(streamId)
        if (forUpdate) builder.append(" for update")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet ?: run { failures.add(CommandException("expected a result set", null)); return }
        val actual = if (rs.next()) rs.getLong(1) else -1L
        if (actual != expected) failures.add(EventStreamUnexpectedMaxEventIdException("Stream $streamId is at $actual, expected $expected", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == streams.name.value
}

/**
 * One call of the store's own `mt_quick_append_events`, Marten 10's function, for one stream: the stream id, the
 * tenant, the events' ids, type aliases and bodies as array parameters bound from pooled rentals with an exact count,
 * the session's metadata for the columns the store keeps, the application's timestamps, and the expected version.
 * The `bigint[]` result is decoded straight from the driver's raw bytes (getBytes returns the row's buffer, no copy),
 * into arrays the operation owns, so reading the result boxes nothing.
 *
 * The spike's append: Guid stream ids, no stream type, no .NET type names, no tags. The event append
 * (`event-append-complete`) replaces it.
 */
class QuickAppendEvents internal constructor(
    options: StoreOptions,
    val streamId: UUID,
    val ids: PooledUuidArray,
    val types: PooledStringArray,
    val bodies: PooledStringArray,
    /** The application's timestamp of each event, in epoch milliseconds. */
    val timestamps: PooledLongArray,
    val expected: Long?,
    /**
     * The session that appends, or null: its tenant, and its correlation id, causation id, user name and headers for
     * the columns the store keeps, read when the command is written, so after the session's before-save listeners.
     */
    private val session: SessionImpl?,
) : StorageOperation {
    /** For the default tenant, with no metadata. */
    constructor(options: StoreOptions, streamId: UUID, ids: PooledUuidArray, types: PooledStringArray, bodies: PooledStringArray, timestamps: PooledLongArray, expected: Long?) :
        this(options, streamId, ids, types, bodies, timestamps, expected, null)

    init {
        require(options.events.streamIdentity == StreamIdentity.AS_GUID) { "this append takes Guid stream ids, and the store identifies streams by string" }
    }

    private val function: DbObjectName = EventTables.name(Identifier.of(options.events.databaseSchemaName), EventFunctions.QUICK_APPEND)
    private val keeps: EventMetadataOptions = options.events.metadata

    /** After success: versions[i] and sequences[i] for event i. */
    @JvmField val versions = LongArray(ids.capacity)
    @JvmField val sequences = LongArray(ids.capacity)
    private val decoded = LongArray(ids.capacity + 1)

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        val count = ids.count
        // (stream, stream_type, tenantid, event_ids, event_types, dotnet_types, bodies, bdatas, [metadata], timestamps, expected_version)
        builder.append("select ").appendIdentifier(function).append('(')
        builder.appendParameter(streamId).append(", null::varchar, ")
        builder.appendParameter(session?.tenantId ?: StorageConstants.DEFAULT_TENANT_ID).append(", ")
        builder.appendParameter(ids).append(", ")
        builder.appendParameter(types).append("::varchar[], null::varchar[], ")
        builder.appendJsonbArray(bodies).append(", null::bytea[], ")
        // Marten's order: causation, correlation, headers, user name. One value for every event of the append.
        if (keeps.causationIdEnabled) repeated(builder, session?.causationId, false, count)
        if (keeps.correlationIdEnabled) repeated(builder, session?.correlationId, false, count)
        if (keeps.headersEnabled) repeated(builder, session?.headersJson(), true, count)
        if (keeps.userNameEnabled) repeated(builder, session?.lastModifiedBy, false, count)
        // The function takes timestamps; the spike's rentals hold epoch milliseconds, converted in order on the server
        builder.append("(select array_agg(to_timestamp(t::double precision / 1000) order by o) from unnest(")
            .appendParameter(timestamps).append("::bigint[]) with ordinality as u(t, o)), ")
        if (expected == null) builder.append("null::bigint") else builder.appendParameter(expected)
        builder.append(')')
    }

    /** `array_fill(value::type, array[count])`: one bound value, as many elements as there are events. */
    private fun repeated(builder: CommandBuilder, value: String?, json: Boolean, count: Int) {
        builder.append("array_fill(").appendParameter(value)
        if (json) builder.append("::jsonb") else builder.append("::varchar")
        builder.append(", array[").appendParameter(count).append("]), ")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet!!
        if (!rs.next()) { failures.add(CommandException("mt_quick_append_events returned no row", null)); return }
        val n = PgArrays.decodeLongs(rs.getBytes(1), decoded)
        val count = ids.count
        if (n != count + 1) { failures.add(CommandException("expected ${count + 1} elements, got $n", null)); return }
        val last = decoded[0]
        for (i in 0 until count) {
            versions[i] = last - count + 1 + i
            sequences[i] = decoded[i + 1]
        }
    }

    /**
     * Another writer got there first: the function's own version check (MT003), or the unique violation two appends
     * to one stream end in when neither could see the other (Marten's `EventStreamUnexpectedMaxEventIdExceptionTransform`
     * for the events' stream-and-version key; the streams' primary key when both started the stream).
     */
    override fun transform(e: PSQLException): Throwable? {
        if (e.sqlState == "MT003") return EventStreamUnexpectedMaxEventIdException(e.serverErrorMessage?.message ?: "MT003", e)
        if (e.sqlState != SqlStates.UNIQUE_VIOLATION) return null
        val sem = e.serverErrorMessage ?: return null
        val constraint = sem.constraint ?: return null
        val collided = (sem.table == EventTables.EVENTS && constraint.contains("stream_and_version")) ||
            (sem.table == EventTables.STREAMS && constraint.startsWith("pkey_"))
        return if (collided) EventStreamUnexpectedMaxEventIdException("Stream $streamId was appended to by another writer (${sem.message})", e) else null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean =
        sem.where?.contains(EventFunctions.QUICK_APPEND) == true || sem.routine?.contains(EventFunctions.QUICK_APPEND) == true ||
            sem.table == EventTables.EVENTS || sem.table == EventTables.STREAMS

    override fun identifies(sem: ServerErrorMessage): Boolean {
        if (!couldHaveRaised(sem)) return false
        val id = streamId.toString()
        return sem.message?.contains(id) == true || sem.detail?.contains(id) == true
    }
}
