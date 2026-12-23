package net.jasperfx.marten

import net.jasperfx.weasel.*

import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet
import java.util.UUID

private fun upsertSql(table: Identifier) = SqlText()
    .append("insert into ").appendIdentifier(table).append(" (id, data, mt_version) values (?, ?::jsonb, ?) ")
    .append("on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()")
    .toString()

/** An unversioned upsert: one statement, one row affected. */
class UpsertDocument(val table: Identifier, val id: UUID, val json: String, val version: UUID) : StorageOperation {
    constructor(table: String, id: UUID, json: String, version: UUID) : this(Identifier.of(table), id, json, version)

    private val sql = SQL_CACHE.computeIfAbsent(table, ::upsertSql)

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: cached text built by SqlText from an Identifier
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(CommandException("upsert into ${table.value} affected ${result.updateCount} rows", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.value
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true

    // Read by every upsert, written once per table (#27). The spike's operation: document storage keeps its SQL on the store.
    // shared-state: the text is derived from the table name alone, so it is the same for every store
    companion object { private val SQL_CACHE = net.jasperfx.internal.KeyLookup<Identifier, String>() }
}

/** A plain insert, so a duplicate id is a 23505 the operation translates itself. */
class InsertUser(val id: UUID, val json: String, val version: UUID, val userName: String?, val age: Int?) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(SQL) // sql-gate: a constant
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version); builder.bindString(userName)
        if (age == null) builder.bindNull(java.sql.Types.INTEGER) else builder.bindInt(age)
    }

    override fun transform(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        return if (e.sqlState == SqlStates.UNIQUE_VIOLATION && sem.table == "mt_doc_user" && sem.constraint == "mt_doc_user_pkey")
            DocumentAlreadyExistsException("Document mt_doc_user/$id already exists", e) else null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == "mt_doc_user"
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true

    companion object {
        const val SQL = "insert into mt_doc_user (id, data, mt_version, user_name, age) values (?, ?::jsonb, ?, ?, ?)"
    }
}

/** Optimistic update: zero rows affected means the version moved. Uses the statement's OWN count (#5502). */
class OptimisticUpdate(val table: Identifier, val id: UUID, val json: String, val expected: UUID, val newVersion: UUID) : StorageOperation {
    constructor(table: String, id: UUID, json: String, expected: UUID, newVersion: UUID) : this(Identifier.of(table), id, json, expected, newVersion)

    private val sql = SqlText().append("update ").appendIdentifier(table)
        .append(" set data = ?::jsonb, mt_version = ?, mt_last_modified = now() where id = ? and mt_version = ?").toString()
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: text built by SqlText from an Identifier
        builder.bindString(json); builder.bindUuid(newVersion); builder.bindUuid(id); builder.bindUuid(expected)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount == 0L) failures.add(ConcurrencyException("${table.value}/$id was not at version $expected"))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.value
}

/** The version-check select (FetchForWriting / AssertStreamVersion shape). */
class AssertStreamVersion(val streamId: UUID, val expected: Long, val forUpdate: Boolean = false) : StorageOperation {
    override val returnsRows get() = true
    override fun configureCommand(builder: CommandBuilder) {
        if (forUpdate) builder.appendTemplate("select version from mt_streams where id = ? for update")
        else builder.appendTemplate("select version from mt_streams where id = ?")
        builder.bindUuid(streamId)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet ?: run { failures.add(CommandException("expected a result set", null)); return }
        val actual = if (rs.next()) rs.getLong(1) else -1L
        if (actual != expected) failures.add(EventStreamUnexpectedMaxEventIdException("Stream $streamId is at $actual, expected $expected", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == "mt_streams"
}

/**
 * `select mt_quick_append_events(stream, ids uuid[], types text[], bodies jsonb[], ts bigint[], expected)`: one
 * statement per stream, array parameters bound from pooled rentals with an exact count. The `bigint[]` result is
 * decoded straight from the driver's raw bytes (getBytes returns the row's buffer, no copy), into arrays the operation
 * owns, so reading the result boxes nothing.
 */
class QuickAppendEvents(
    val streamId: UUID,
    val ids: PooledUuidArray,
    val types: PooledStringArray,
    val bodies: PooledStringArray,
    val timestamps: PooledLongArray,
    val expected: Long?,
) : StorageOperation {
    /** After success: versions[i] and sequences[i] for event i. */
    @JvmField val versions = LongArray(ids.capacity)
    @JvmField val sequences = LongArray(ids.capacity)
    private val decoded = LongArray(ids.capacity + 1)

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select mt_quick_append_events(")
        builder.appendParameter(streamId).append(',')
        builder.appendParameter(ids).append(',')
        builder.appendParameter(types).append(',')
        builder.appendJsonbArray(bodies).append(',')
        builder.appendParameter(timestamps).append(',')
        if (expected == null) { builder.bindNull(java.sql.Types.BIGINT); builder.append('?') } else builder.appendParameter(expected)
        builder.append(')')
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

    override fun transform(e: PSQLException): Throwable? =
        if (e.sqlState == "MT003") EventStreamUnexpectedMaxEventIdException(e.serverErrorMessage?.message ?: "MT003", e) else null

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean =
        sem.where?.contains("mt_quick_append_events") == true || sem.routine?.contains("mt_quick_append_events") == true

    override fun identifies(sem: ServerErrorMessage) = couldHaveRaised(sem) && sem.message?.contains(streamId.toString()) == true
}
