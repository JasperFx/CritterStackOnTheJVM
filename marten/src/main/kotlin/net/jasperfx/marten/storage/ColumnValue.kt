package net.jasperfx.marten.storage

import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.BinaryCopy
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.SqlText
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * How a value of the application's goes into a column of its own: a duplicated field (#42), a column of a flat table
 * (#50). One rule for both, so that a value has one form in the database wherever a store writes it: an enum as the
 * store holds an enum in a column, a date or a time as Npgsql sends it ([NpgsqlMoments]), a list as an array or as its
 * JSON, everything else in the Java type of the column ([DuplicatedColumnType.convert]).
 */
internal class ColumnValue(
    /** What the value is, for a message, up to the words "a column of type …": `Order.total is duplicated into`. */
    private val described: String,
    /** The column's type as its table declares it. SQL written in code or by the application's configuration. */
    private val pgType: String,
    /** [DuplicatedColumnType.normalize]'s answer for [pgType]. */
    normalizedType: String,
    /** True for a value kept as its JSON. */
    private val isJson: Boolean,
    private val serializer: StoreSerializer,
    private val enumStorage: EnumStorage,
    /** The class of the value, or of an element of an array. */
    valueClass: Class<*>,
) {
    private val isArray: Boolean = normalizedType.endsWith("[]")

    /** The column's type, or its element's for an array; null for a type this store has no writer for. */
    private val columnType: DuplicatedColumnType? =
        DuplicatedColumnType.of(if (isArray) normalizedType.removeSuffix("[]").trim() else normalizedType)

    /** What the column holds for each constant of an enum; empty for any other class. */
    private val enumValues: Map<Enum<*>, Any> =
        if (valueClass.isEnum) enumValues(serializer, enumStorage, valueClass) else emptyMap()

    /**
     * What stands for the value in a statement: a parameter the server takes as the column's type, or a cast of one
     * where the value travels as text (an array, an interval, JSON, a type this store has no writer for).
     */
    val placeholder: String = when {
        isJson || isArray || columnType == null || columnType == DuplicatedColumnType.INTERVAL || columnType == DuplicatedColumnType.JSONB ->
            SqlText().append("CAST(? as ").appendFragment(pgType).append(")").toString()
        else -> "?"
    }

    /** One scalar as the column takes it: an enum as the column holds it, the rest in the Java type of the column. */
    private fun scalar(value: Any): Any {
        val plain: Any = when (value) {
            is Enum<*> -> enumValues[value] ?: enumValues(serializer, enumStorage, value.declaringJavaClass).getValue(value)
            is Char -> value.toString()
            is BigInteger -> BigDecimal(value)
            is ZonedDateTime -> value.toOffsetDateTime()
            else -> value
        }
        if (plain is Instant && !NpgsqlMoments.inRange(plain)) throw outOfRange()
        val type = columnType
        // a type with no writer here takes the value in its natural form, through the cast in the placeholder
        if (type == null) return if (plain is Instant) LocalDateTime.ofInstant(plain, ZoneOffset.UTC) else plain
        val held = type.convert(plain) ?: throw IllegalArgumentException(
            "$described a column of type $pgType, which cannot hold a ${value.javaClass.name}. Give the column " + // sql-gate: an exception's message, not SQL
                "a type its values fit, or leave the type to the store")
        // as Npgsql sends it, so that the column holds what a .NET store's write leaves for the same document
        return when (held) {
            is LocalDate -> NpgsqlMoments.date(held) ?: throw outOfRange()
            is LocalDateTime -> NpgsqlMoments.timestamp(held) ?: throw outOfRange()
            is OffsetDateTime -> NpgsqlMoments.timestampTz(held) ?: throw outOfRange()
            is LocalTime -> NpgsqlMoments.time(held)
            else -> held
        }
    }

    /** Never the value: a document's value is in no message. */
    private fun outOfRange() = IllegalArgumentException(
        "$described a column, and holds a date or a time outside what a PostgreSQL column of type $pgType holds (4713 BC to 294276 AD for a time, to 5874897 AD " + // sql-gate: an exception's message, not SQL
            "for a date). Java's own extremes, such as LocalDate.MIN and Instant.MAX, are among them")

    /** The elements of an array or a collection member's value, in order. */
    private fun elementsOf(value: Any): List<Any?> = when (value) {
        is Collection<*> -> value.toList()
        is Array<*> -> value.asList()
        is IntArray -> value.asList()
        is LongArray -> value.asList()
        is ShortArray -> value.asList()
        is DoubleArray -> value.asList()
        is FloatArray -> value.asList()
        is BooleanArray -> value.asList()
        else -> throw IllegalArgumentException("$described an array column, and a ${value.javaClass.name} is not a list or an array")
    }

    /** Bind [value], unwrapped or null, as the next parameter: the value of [placeholder]. */
    fun bind(builder: CommandBuilder, value: Any?) {
        if (value == null) {
            builder.bindNull(Types.NULL)
            return
        }
        if (isJson) {
            builder.bindString(serializer.toJson(value))
            return
        }
        if (isArray) {
            builder.bindString(arrayLiteral(elementsOf(value)))
            return
        }
        when (val held = scalar(value)) {
            is String -> builder.bindString(held)
            is Boolean -> builder.bindBoolean(held)
            is Int -> builder.bindInt(held)
            is Long -> builder.bindLong(held)
            is UUID -> builder.bindUuid(held)
            is Duration -> builder.bindString(intervalLiteral(held))
            // a Short, a Float, a Double, a BigDecimal, a date or a time: pgJDBC binds each as its own type
            else -> builder.bindObject(held)
        }
    }

    /** Write [value], unwrapped or null, as the next field of a binary copy's row. */
    fun copy(copy: BinaryCopy, value: Any?) {
        val type = columnType ?: throw IllegalArgumentException(
            "$described a column of type $pgType, which a bulk insert cannot write: a binary COPY converts nothing, and " + // sql-gate: an exception's message, not SQL
                "this store has no writer for that type. Store such documents through a session")
        if (value == null) {
            copy.writeNull()
            return
        }
        if (isJson) {
            copy.writeJsonb(serializer.toJson(value).toByteArray(Charsets.UTF_8))
            return
        }
        if (!isArray) {
            type.copy(copy, scalar(value))
            return
        }
        val elements = elementsOf(value)
        val mark = copy.beginArray(type.oid, elements.size, elements.any { serializer.unwrapped(it) == null })
        for (element in elements) {
            val unwrapped = serializer.unwrapped(element)
            if (unwrapped == null) copy.writeNull() else type.copy(copy, scalar(unwrapped))
        }
        copy.endArray(mark)
    }

    /** A PostgreSQL array literal: every element but a number and a boolean in double quotes, with `"` and `\` escaped. */
    private fun arrayLiteral(elements: List<Any?>): String {
        val out = StringBuilder(2 + elements.size * 8).append('{')
        for ((i, element) in elements.withIndex()) {
            if (i > 0) out.append(',')
            val unwrapped = serializer.unwrapped(element)
            if (unwrapped == null) {
                out.append("NULL")
                continue
            }
            when (val held = scalar(unwrapped)) {
                is BigDecimal -> out.append(held.toPlainString())
                is Number, is Boolean -> out.append(held)
                else -> {
                    val text = NpgsqlMoments.infinityText(held) ?: when (held) {
                        is LocalDateTime -> DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(held)
                        is OffsetDateTime -> DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(held)
                        is LocalTime -> DateTimeFormatter.ISO_LOCAL_TIME.format(held)
                        is Duration -> intervalLiteral(held)
                        else -> held.toString()
                    }
                    out.append('"')
                    for (c in text) {
                        if (c == '"' || c == '\\') out.append('\\')
                        out.append(c)
                    }
                    out.append('"')
                }
            }
        }
        return out.append('}').toString()
    }

    /** An interval as the server reads it: whole days and what is left in microseconds, the parts Npgsql sends for a `TimeSpan`. */
    private fun intervalLiteral(duration: Duration): String {
        return "${DuplicatedColumnType.daysOf(duration)} days ${DuplicatedColumnType.microsOf(duration)} microseconds"
    }

    companion object {
        /**
         * What a column holds for each constant of [enumType]: Marten's binder, `ToString()` or `Convert.ToInt32`.
         * Where the storage in a column is the serializer's, that is the stored form itself.
         */
        fun enumValues(serializer: StoreSerializer, enumStorage: EnumStorage, enumType: Class<*>): Map<Enum<*>, Any> {
            val out = LinkedHashMap<Enum<*>, Any>()
            for (constant in enumType.enumConstants) {
                constant as Enum<*>
                out[constant] = when {
                    enumStorage == serializer.enumStorage -> serializer.storedEnumValue(constant)
                    enumStorage == EnumStorage.AS_STRING -> constant.name
                    else -> constant.ordinal
                }
            }
            return out
        }
    }
}
