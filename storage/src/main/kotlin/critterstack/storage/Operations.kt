package critterstack.storage

import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet
import java.util.UUID

/** One statement's result, handed to its operation in statement order. One instance per executor, reused. */
class StatementResult {
    /** The statement's result set, or null when it returned an update count. Valid only during the callback. */
    @JvmField var resultSet: ResultSet? = null
    /** This statement's OWN affected-row count (#5502), or -1 when it returned rows. Never cumulative on JDBC. */
    @JvmField var updateCount: Long = -1
    /** 0-based index of the statement in the composite. */
    @JvmField var statementIndex: Int = 0
    /** 0-based index of the statement within its operation (an operation may write several). */
    @JvmField var localIndex: Int = 0
}

/**
 * Weasel/Marten `IStorageOperation`. [configureCommand] runs once per unit of work, never per attempt: a retry
 * re-sends what it wrote. It may run a second time only when the page builder rewinds it to start a new page, so it
 * must be deterministic (ids and versions are created in the constructor, as Marten does).
 */
interface StorageOperation {
    fun configureCommand(builder: CommandBuilder)

    /** Called once per statement the operation wrote, in order. Add domain failures to [failures]; do not throw. */
    fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {}

    /** The operation's own exception transform (#5682: operation, then application, then built-ins). */
    fun transform(e: PSQLException): Throwable? = null

    /** Public-API attribution (Q2): could this operation's statement have raised [sem]? */
    fun couldHaveRaised(sem: ServerErrorMessage): Boolean = false

    /**
     * Narrower than [couldHaveRaised]: does the error carry THIS operation's key value? PostgreSQL echoes the key in
     * DETAIL for 23505 (`Key (id)=(...)`) and the whole row for 23514/23502 (`Failing row contains (...)`).
     */
    fun identifies(sem: ServerErrorMessage): Boolean = false

    /** Whether the operation's statement returns rows. Only used by the optional row-returning-last ordering. */
    val returnsRows: Boolean get() = false
}

private fun upsertSql(table: String) =
    "insert into $table (id, data, mt_version) values (?, ?::jsonb, ?) " +
        "on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()"

/** An unversioned upsert: one statement, one row affected. */
class UpsertDocument(val table: String, val id: UUID, val json: String, val version: UUID) : StorageOperation {
    private val sql = SQL_CACHE.computeIfAbsent(table, ::upsertSql)

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql)
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(CommandException("upsert into $table affected ${result.updateCount} rows", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true

    companion object { private val SQL_CACHE = java.util.concurrent.ConcurrentHashMap<String, String>() }
}

/** A plain insert, so a duplicate id is a 23505 the operation translates itself. */
class InsertUser(val id: UUID, val json: String, val version: UUID, val userName: String?, val age: Int?) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(SQL)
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
class OptimisticUpdate(val table: String, val id: UUID, val json: String, val expected: UUID, val newVersion: UUID) : StorageOperation {
    private val sql = "update $table set data = ?::jsonb, mt_version = ?, mt_last_modified = now() where id = ? and mt_version = ?"
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql)
        builder.bindString(json); builder.bindUuid(newVersion); builder.bindUuid(id); builder.bindUuid(expected)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount == 0L) failures.add(ConcurrencyException("$table/$id was not at version $expected"))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table
}

/** The version-check select (FetchForWriting / AssertStreamVersion shape). */
class AssertStreamVersion(val streamId: UUID, val expected: Long, val forUpdate: Boolean = false) : StorageOperation {
    override val returnsRows get() = true
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(if (forUpdate) "select version from mt_streams where id = ? for update" else "select version from mt_streams where id = ?")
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

/** Arbitrary SQL, for tests that need a statement to fail in a particular way. */
class RawStatement(val sql: String, private val expectRows: Boolean = false, val tag: String? = null) : StorageOperation {
    @JvmField var lastUpdateCount = Long.MIN_VALUE
    @JvmField var rowsSeen = -1
    override val returnsRows get() = expectRows
    override fun configureCommand(builder: CommandBuilder) { builder.append(sql) }
    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        lastUpdateCount = result.updateCount
        val rs = result.resultSet
        if (rs != null) { var n = 0; while (rs.next()) n++; rowsSeen = n }
    }
    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = tag != null && (sem.table == tag || sem.constraint == tag)
    override fun toString() = "RawStatement($sql)"
}

/** Decoding PostgreSQL `bigint[]` from the raw column bytes, text (`{1,2}`) or binary format, without boxing. */
object PgArrays {
    fun decodeLongs(bytes: ByteArray?, out: LongArray): Int {
        if (bytes == null || bytes.isEmpty()) return 0
        return if (bytes[0] == '{'.code.toByte()) decodeText(bytes, out) else decodeBinary(bytes, out)
    }

    private fun decodeText(b: ByteArray, out: LongArray): Int {
        var n = 0
        var i = 1
        var v = 0L
        var neg = false
        var any = false
        while (i < b.size) {
            val c = b[i].toInt()
            when {
                c == '-'.code -> neg = true
                c >= '0'.code && c <= '9'.code -> { v = v * 10 + (c - '0'.code); any = true }
                c == ','.code || c == '}'.code -> {
                    if (any) { if (n < out.size) out[n] = if (neg) -v else v; n++ }
                    v = 0; neg = false; any = false
                }
            }
            i++
        }
        return n
    }

    private fun decodeBinary(b: ByteArray, out: LongArray): Int {
        val ndim = int(b, 0)
        if (ndim == 0) return 0
        val count = int(b, 12)
        var p = 20
        for (k in 0 until count) {
            val len = int(b, p); p += 4
            if (len == 8 && k < out.size) out[k] = long(b, p)
            if (len > 0) p += len
        }
        return count
    }

    private fun int(b: ByteArray, p: Int) =
        (b[p].toInt() and 0xFF shl 24) or (b[p + 1].toInt() and 0xFF shl 16) or (b[p + 2].toInt() and 0xFF shl 8) or (b[p + 3].toInt() and 0xFF)

    private fun long(b: ByteArray, p: Int) = (int(b, p).toLong() shl 32) or (int(b, p + 4).toLong() and 0xFFFFFFFFL)
}
