package critterstack.weasel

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
