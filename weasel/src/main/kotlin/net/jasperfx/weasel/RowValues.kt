package net.jasperfx.weasel

import java.math.BigDecimal
import java.net.InetAddress
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.UUID

/**
 * PostgreSQL's text form of a composite value, `(a,"b c",)`, as a `row(…)` column arrives over pgJDBC, which has no
 * reader for a nested row (#41). The rules are `record_out`'s: a field is written bare, or in double quotes when it
 * is empty or holds a comma, a parenthesis, a quote, a backslash or white space; inside the quotes a quote and a
 * backslash are doubled; a null field is nothing at all.
 */
object CompositeText {
    /** The fields of [text], a null field as null. `()` is one null field: a `row(null)`. */
    @JvmStatic
    fun fields(text: String): ArrayList<String?> {
        val n = text.length
        if (n < 2 || text[0] != '(' || text[n - 1] != ')') throw IllegalArgumentException("Not a composite value: $text")
        val fields = ArrayList<String?>(4)
        val field = StringBuilder()
        var i = 1
        while (true) {
            field.setLength(0)
            var isNull = true
            var quoted = false
            while (i < n - 1) {
                val c = text[i]
                if (quoted) {
                    if (c == '"') {
                        if (i + 1 < n - 1 && text[i + 1] == '"') { field.append('"'); i += 2 } else { quoted = false; i++ }
                    } else if (c == '\\' && i + 1 < n - 1) {
                        field.append(text[i + 1]); i += 2
                    } else {
                        field.append(c); i++
                    }
                } else if (c == ',') {
                    break
                } else if (c == '"') {
                    quoted = true; isNull = false; i++
                } else if (c == '\\' && i + 1 < n - 1) {
                    field.append(text[i + 1]); isNull = false; i += 2
                } else {
                    field.append(c); isNull = false; i++
                }
            }
            if (quoted) throw IllegalArgumentException("Not a composite value: $text")
            fields.add(if (isNull) null else field.toString())
            if (i >= n - 1) return fields
            i++ // the comma
        }
    }
}

/**
 * How one value of a scalar type is read: from a result's column, and from a field of a composite value's text (see
 * [CompositeText]). The types are the ones a query by SQL returns as they are: Marten's provider-mapped types.
 */
abstract class ScalarReader<T : Any> internal constructor(@JvmField val type: Class<T>) {
    /** The value of [column] in the row [rs] is on, or null for a SQL null. */
    abstract fun read(rs: ResultSet, column: Int): T?

    /** The value [text] is the server's text output of. */
    abstract fun parse(text: String): T

    companion object {
        /** The reader for [type] (a primitive type counts as its wrapper), or null when [type] is not a scalar. */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun <T : Any> of(type: Class<T>): ScalarReader<T>? = when (type) {
            String::class.java -> Strings
            Int::class.javaObjectType, Int::class.javaPrimitiveType -> Ints
            Long::class.javaObjectType, Long::class.javaPrimitiveType -> Longs
            Short::class.javaObjectType, Short::class.javaPrimitiveType -> Shorts
            Boolean::class.javaObjectType, Boolean::class.javaPrimitiveType -> Booleans
            Double::class.javaObjectType, Double::class.javaPrimitiveType -> Doubles
            Float::class.javaObjectType, Float::class.javaPrimitiveType -> Floats
            BigDecimal::class.java -> Decimals
            UUID::class.java -> Uuids
            Instant::class.java -> Instants
            OffsetDateTime::class.java -> OffsetDateTimes
            LocalDate::class.java -> LocalDates
            LocalDateTime::class.java -> LocalDateTimes
            ByteArray::class.java -> Bytes
            InetAddress::class.java -> InetAddresses
            else -> null
        } as ScalarReader<T>?
    }
}

private object Strings : ScalarReader<String>(String::class.java) {
    override fun read(rs: ResultSet, column: Int): String? = rs.getString(column)
    override fun parse(text: String): String = text
}

private object Ints : ScalarReader<Int>(Int::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Int? = rs.getInt(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Int = text.toInt()
}

private object Longs : ScalarReader<Long>(Long::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Long? = rs.getLong(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Long = text.toLong()
}

private object Shorts : ScalarReader<Short>(Short::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Short? = rs.getShort(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Short = text.toShort()
}

private object Booleans : ScalarReader<Boolean>(Boolean::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Boolean? = rs.getBoolean(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Boolean = when (text) {
        "t", "true" -> true
        "f", "false" -> false
        else -> throw IllegalArgumentException("Not a boolean: $text")
    }
}

private fun floating(text: String): Double = when (text) {
    "NaN" -> Double.NaN
    "Infinity" -> Double.POSITIVE_INFINITY
    "-Infinity" -> Double.NEGATIVE_INFINITY
    else -> text.toDouble()
}

private object Doubles : ScalarReader<Double>(Double::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Double? = rs.getDouble(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Double = floating(text)
}

private object Floats : ScalarReader<Float>(Float::class.javaObjectType) {
    override fun read(rs: ResultSet, column: Int): Float? = rs.getFloat(column).let { if (rs.wasNull()) null else it }
    override fun parse(text: String): Float = floating(text).toFloat()
}

private object Decimals : ScalarReader<BigDecimal>(BigDecimal::class.java) {
    override fun read(rs: ResultSet, column: Int): BigDecimal? = rs.getBigDecimal(column)
    override fun parse(text: String): BigDecimal = BigDecimal(text)
}

private object Uuids : ScalarReader<UUID>(UUID::class.java) {
    override fun read(rs: ResultSet, column: Int): UUID? = when (val value = rs.getObject(column)) {
        null -> null
        is UUID -> value
        else -> UUID.fromString(value.toString())
    }
    override fun parse(text: String): UUID = UUID.fromString(text)
}

/** `2026-12-24 17:46:38.123456+00`, the server's output under the ISO date style pgJDBC sets on every connection. */
private val TIMESTAMP_WITH_OFFSET: DateTimeFormatter = localDateTime().appendOffset("+HH:mm:ss", "+00").toFormatter()

private val TIMESTAMP: DateTimeFormatter = localDateTime().toFormatter()

/** The date, a space and the time, with the fraction of a second the server writes only when there is one. */
private fun localDateTime(): DateTimeFormatterBuilder = DateTimeFormatterBuilder()
    .appendPattern("uuuu-MM-dd HH:mm:ss")
    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)

private fun offsetDateTime(text: String): OffsetDateTime = when (text) {
    "infinity" -> OffsetDateTime.MAX
    "-infinity" -> OffsetDateTime.MIN
    else -> OffsetDateTime.parse(text, TIMESTAMP_WITH_OFFSET)
}

private object OffsetDateTimes : ScalarReader<OffsetDateTime>(OffsetDateTime::class.java) {
    override fun read(rs: ResultSet, column: Int): OffsetDateTime? = rs.getObject(column, OffsetDateTime::class.java)
    override fun parse(text: String): OffsetDateTime = offsetDateTime(text)
}

private object Instants : ScalarReader<Instant>(Instant::class.java) {
    override fun read(rs: ResultSet, column: Int): Instant? = rs.getObject(column, OffsetDateTime::class.java)?.toInstant()
    override fun parse(text: String): Instant = offsetDateTime(text).toInstant()
}

private object LocalDates : ScalarReader<LocalDate>(LocalDate::class.java) {
    override fun read(rs: ResultSet, column: Int): LocalDate? = rs.getObject(column, LocalDate::class.java)
    override fun parse(text: String): LocalDate = LocalDate.parse(text)
}

private object LocalDateTimes : ScalarReader<LocalDateTime>(LocalDateTime::class.java) {
    override fun read(rs: ResultSet, column: Int): LocalDateTime? = rs.getObject(column, LocalDateTime::class.java)
    override fun parse(text: String): LocalDateTime = LocalDateTime.parse(text, TIMESTAMP)
}

private object Bytes : ScalarReader<ByteArray>(ByteArray::class.java) {
    override fun read(rs: ResultSet, column: Int): ByteArray? = rs.getBytes(column)

    /** `\x0102ff`, the server's hex output (`bytea_output`'s default). */
    override fun parse(text: String): ByteArray {
        if (!text.startsWith("\\x") || text.length % 2 != 0) throw IllegalArgumentException("Not a bytea value in hex form: $text")
        val bytes = ByteArray((text.length - 2) / 2)
        for (i in bytes.indices) {
            bytes[i] = ((Character.digit(text[2 + i * 2], 16) shl 4) or Character.digit(text[3 + i * 2], 16)).toByte()
        }
        return bytes
    }
}

private object InetAddresses : ScalarReader<InetAddress>(InetAddress::class.java) {
    override fun read(rs: ResultSet, column: Int): InetAddress? = rs.getString(column)?.let(::parse)

    /** `192.168.0.1` or `::1`, with the netmask the server writes for anything but a single host left off. */
    override fun parse(text: String): InetAddress {
        val slash = text.indexOf('/')
        val host = if (slash < 0) text else text.substring(0, slash)
        // only an address in numbers reaches the resolver, which then looks nothing up: a name is refused here
        val numeric = if (host.indexOf(':') >= 0) host.all { it == ':' || it == '.' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        else host.indexOf('.') > 0 && host.all { it == '.' || it in '0'..'9' }
        if (!numeric) throw IllegalArgumentException("Not an inet value: $text")
        return try {
            InetAddress.getByName(host)
        } catch (e: java.net.UnknownHostException) {
            throw IllegalArgumentException("Not an inet value: $text", e)
        }
    }
}

/**
 * One statement read a page at a time through a server cursor (#41), for a result that should not be held in memory
 * whole. pgJDBC reads a result in pages only on a connection with autocommit off and with a fetch size set; the
 * caller owns the connection and its transaction, and closes this before either ends.
 */
class RowCursor private constructor(private val statement: PreparedStatement, @JvmField val rows: ResultSet) : AutoCloseable {
    private var closed = false

    /** Closes the result and its statement. Safe to call twice. */
    override fun close() {
        if (closed) return
        closed = true
        try {
            rows.close()
        } finally {
            statement.close()
        }
    }

    companion object {
        /**
         * Send the one statement in [builder] on [connection] and return its rows, read [fetchSize] at a time.
         * [timeoutMillis] is the driver's query timer for each fetch; 0 for none.
         */
        @JvmStatic
        fun open(connection: Connection, builder: CommandBuilder, fetchSize: Int, timeoutMillis: Long, observer: StoreObserver, sqlLogger: System.Logger?): RowCursor {
            val sql = builder.compose(null)
            observer.executing(sql)
            if (sqlLogger != null && sqlLogger.isLoggable(System.Logger.Level.DEBUG)) sqlLogger.log(System.Logger.Level.DEBUG, sql)
            val statement = connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
            try {
                CommandTimeouts.apply(statement, timeoutMillis)
                statement.fetchSize = fetchSize
                builder.bind(statement)
                return RowCursor(statement, statement.executeQuery())
            } catch (e: Throwable) {
                try { statement.close() } catch (c: Throwable) { e.addSuppressed(c) }
                throw e
            }
        }
    }
}
