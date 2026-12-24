package net.jasperfx.weasel

import org.postgresql.PGConnection
import org.postgresql.copy.CopyIn
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID

/**
 * One `COPY … FROM STDIN BINARY` on a connection, written a value at a time: the JVM's counterpart of Npgsql's
 * `NpgsqlBinaryImporter`, over pgJDBC's `CopyManager` (#40).
 *
 * ```
 * val copy = BinaryCopy.begin(connection, "COPY … (id, data) FROM STDIN BINARY")
 * try {
 *     for (row in rows) { copy.startRow(2); copy.writeUuid(row.id); copy.writeJsonb(row.json) }
 *     copy.complete()
 * } catch (e: Throwable) {
 *     copy.cancel(e)
 *     throw e
 * }
 * ```
 *
 * **The values.** Binary `COPY` has no type conversion: each value must be in the binary form of its column's own
 * type, or the server refuses the row (22P03). So [writeInt] is for an `integer` column and [writeLong] for a `bigint`
 * one, and neither does for the other. [writeText] serves `text` and `varchar`.
 *
 * **Safety (issue #1).** A value never becomes SQL here: it travels as bytes in the copy stream, the way a bound
 * parameter travels in a Bind message. The statement is text written in code, with its names through [SqlText].
 *
 * **Limits.** Nothing times a copy: pgJDBC's `CopyManager` takes no query timeout, and a statement's timer
 * ([CommandTimeouts]) does not cover it. A copy that waits (for a lock on the table, or on a server that stopped
 * reading) waits until the connection's socket timeout, if the application set one, or a server setting such as
 * `statement_timeout` or `lock_timeout` ends it. Rows are buffered and sent in pieces of about 64 KB, so a copy holds
 * no more than that and its largest row in memory, however many rows it carries.
 *
 * Not thread-safe; it lives for one copy. The connection must be pgJDBC's, or unwrap to it (a pool's does).
 */
class BinaryCopy private constructor(private val copy: CopyIn) {
    private var buffer = ByteArray(INITIAL_BUFFER)
    private var at = 0
    private var finished = false

    init {
        // the format's signature, PGCOPY\n\377\r\n\0, then the flags and the length of the header extension, both zero
        val b = buffer
        b[0] = 'P'.code.toByte(); b[1] = 'G'.code.toByte(); b[2] = 'C'.code.toByte(); b[3] = 'O'.code.toByte()
        b[4] = 'P'.code.toByte(); b[5] = 'Y'.code.toByte(); b[6] = '\n'.code.toByte(); b[7] = 0xFF.toByte()
        b[8] = '\r'.code.toByte(); b[9] = '\n'.code.toByte(); b[10] = 0
        at = 11 + 8
    }

    /** Start a row of [fieldCount] values. The row before it is sent on once enough has gathered. */
    fun startRow(fieldCount: Int) {
        if (at >= FLUSH_AT) flush()
        ensure(2)
        putShort(fieldCount)
    }

    /** A SQL null, for a column of any type. */
    fun writeNull() {
        ensure(4)
        putInt(-1)
    }

    /** A `uuid`. */
    fun writeUuid(value: UUID) {
        ensure(20)
        putInt(16)
        putLong(value.mostSignificantBits)
        putLong(value.leastSignificantBits)
    }

    /** An `integer`. */
    fun writeInt(value: Int) {
        ensure(8)
        putInt(4)
        putInt(value)
    }

    /** A `bigint`. */
    fun writeLong(value: Long) {
        ensure(12)
        putInt(8)
        putLong(value)
    }

    /** A `boolean`. */
    fun writeBoolean(value: Boolean) {
        ensure(5)
        putInt(1)
        buffer[at++] = if (value) 1 else 0
    }

    /** A `date`: the days since 2000-01-01, as the server holds it. */
    fun writeDate(value: LocalDate) {
        val days = value.toEpochDay() - POSTGRES_EPOCH_DAY
        if (days < Int.MIN_VALUE || days > Int.MAX_VALUE) throw IllegalArgumentException("The date $value is outside what a PostgreSQL date holds")
        ensure(8)
        putInt(4)
        putInt(days.toInt())
    }

    /** A `text` or `varchar`, encoded as UTF-8 straight into the buffer. A NUL character is refused by the server. */
    fun writeText(value: String) {
        val length = value.length
        // three bytes for each char is the most UTF-8 takes: a surrogate pair is two chars and four bytes
        ensure(4 + length * 3)
        val start = at
        at += 4
        val bytes = buffer
        var i = 0
        var out = at
        while (i < length) {
            val c = value[i++]
            val code = c.code
            if (code < 0x80) {
                bytes[out++] = code.toByte()
            } else if (code < 0x800) {
                bytes[out++] = (0xC0 or (code shr 6)).toByte()
                bytes[out++] = (0x80 or (code and 0x3F)).toByte()
            } else if (Character.isHighSurrogate(c) && i < length && Character.isLowSurrogate(value[i])) {
                val point = Character.toCodePoint(c, value[i++])
                bytes[out++] = (0xF0 or (point shr 18)).toByte()
                bytes[out++] = (0x80 or ((point shr 12) and 0x3F)).toByte()
                bytes[out++] = (0x80 or ((point shr 6) and 0x3F)).toByte()
                bytes[out++] = (0x80 or (point and 0x3F)).toByte()
            } else if (Character.isSurrogate(c)) {
                // a surrogate with no partner is not a character: what String.getBytes writes for it
                bytes[out++] = '?'.code.toByte()
            } else {
                bytes[out++] = (0xE0 or (code shr 12)).toByte()
                bytes[out++] = (0x80 or ((code shr 6) and 0x3F)).toByte()
                bytes[out++] = (0x80 or (code and 0x3F)).toByte()
            }
        }
        at = start
        putInt(out - start - 4)
        at = out
    }

    /** A `text` or `varchar` that is already UTF-8: a value written many times over is encoded once by the caller. */
    fun writeText(utf8: ByteArray) {
        ensure(4 + utf8.size)
        putInt(utf8.size)
        System.arraycopy(utf8, 0, buffer, at, utf8.size)
        at += utf8.size
    }

    /** A `jsonb` from JSON text in UTF-8: the format's version byte, then the text, which the server parses. */
    fun writeJsonb(utf8: ByteArray) = writeJsonb(utf8, 0, utf8.size)

    /** [writeJsonb] for [length] bytes of [utf8] from [offset]. */
    fun writeJsonb(utf8: ByteArray, offset: Int, length: Int) {
        ensure(5 + length)
        putInt(length + 1)
        buffer[at++] = JSONB_VERSION
        System.arraycopy(utf8, offset, buffer, at, length)
        at += length
    }

    /**
     * End the copy: the trailer, what is still buffered, and the server's answer. Returns the rows the server took.
     * A row it refuses (a duplicate key, a value its column cannot hold) fails here or at an earlier write, with the
     * server's error, and the copy is over either way.
     */
    @Throws(SQLException::class)
    fun complete(): Long {
        check(!finished) { "This copy has ended" }
        ensure(2)
        putShort(-1)
        flush()
        finished = true
        return copy.endCopy()
    }

    /**
     * Abandon the copy after [cause], so the connection can be rolled back: the server drops the rows it was sent
     * and fails the transaction, as it does after any error. Does nothing once the copy has ended, by [complete] or
     * by an error of the server's. A failure to cancel is added to [cause] and never replaces it.
     */
    fun cancel(cause: Throwable) {
        if (finished) return
        finished = true
        try {
            if (copy.isActive) copy.cancelCopy()
        } catch (e: Throwable) {
            if (e !== cause) cause.addSuppressed(e)
        }
    }

    private fun flush() {
        if (at == 0) return
        val length = at
        at = 0
        try {
            copy.writeToCopy(buffer, 0, length)
        } catch (e: SQLException) {
            // the server ended the copy with an error: there is nothing left to cancel
            if (!copy.isActive) finished = true
            throw e
        }
    }

    private fun ensure(more: Int) {
        val needed = at + more
        if (needed < 0) throw IllegalArgumentException("A copy row cannot be larger than ${Int.MAX_VALUE} bytes")
        if (needed > buffer.size) buffer = buffer.copyOf(maxOf(needed, if (buffer.size > Int.MAX_VALUE / 2) Int.MAX_VALUE else buffer.size * 2))
    }

    private fun putShort(value: Int) {
        buffer[at++] = (value shr 8).toByte()
        buffer[at++] = value.toByte()
    }

    private fun putInt(value: Int) {
        buffer[at++] = (value shr 24).toByte()
        buffer[at++] = (value shr 16).toByte()
        buffer[at++] = (value shr 8).toByte()
        buffer[at++] = value.toByte()
    }

    private fun putLong(value: Long) {
        putInt((value ushr 32).toInt())
        putInt(value.toInt())
    }

    companion object {
        private const val INITIAL_BUFFER = 128 * 1024
        private const val FLUSH_AT = 64 * 1024
        private const val JSONB_VERSION: Byte = 1

        /** 2000-01-01, the day PostgreSQL counts a date from, as a day of the Java epoch. */
        private const val POSTGRES_EPOCH_DAY = 10957L

        /**
         * Start [sql], a `COPY … FROM STDIN BINARY` statement written in code, on [connection], which must be inside
         * the transaction the copy belongs to. Throws when the connection is not pgJDBC's and does not unwrap to it.
         */
        @JvmStatic
        @Throws(SQLException::class)
        fun begin(connection: Connection, sql: String): BinaryCopy {
            val pg = if (connection is PGConnection) connection else try {
                connection.unwrap(PGConnection::class.java)
            } catch (e: SQLException) {
                throw SQLException("COPY needs a pgJDBC connection, and ${connection.javaClass.name} neither is one nor unwraps to one", e)
            }
            return BinaryCopy(pg.copyAPI.copyIn(sql)) // sql-gate: a COPY statement the caller wrote in code; the rows travel as copy data, never as SQL
        }
    }
}
