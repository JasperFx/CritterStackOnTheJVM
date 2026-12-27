package net.jasperfx.weasel

import org.postgresql.core.Oid
import org.postgresql.core.ParameterList
import org.postgresql.jdbc.PgArray
import org.postgresql.jdbc.PgConnection
import org.postgresql.util.ByteConverter
import org.postgresql.util.PGBinaryObject
import org.postgresql.util.PGTimestamp
import org.postgresql.util.PGobject
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.util.UUID

/**
 * Binds a page's values into pgJDBC's own parameter list, for the [AnswerKeeper]: for each value the type and the bytes
 * pgJDBC's `PgPreparedStatement` sends for it on this connection, whose settings decide some of them (`stringtype`,
 * `binaryTransferEnable` / `binaryTransferDisable`). `AnswerKeeperTests` compares the messages value by value.
 */
internal class DriverParameters(private val pg: PgConnection, private val to: ParameterList) {
    /** What a string goes as: the server works the type out itself under `stringtype=unspecified`. */
    private val stringOid = if (pg.stringVarcharFlag) Oid.VARCHAR else Oid.UNSPECIFIED

    fun long(index: Int, value: Long) =
        if (pg.binaryTransferSend(Oid.INT8)) to.setBinaryParameter(index, ByteArray(8).also { ByteConverter.int8(it, 0, value) }, Oid.INT8)
        else to.setLiteralParameter(index, value.toString(), Oid.INT8)

    fun int(index: Int, value: Int) =
        if (pg.binaryTransferSend(Oid.INT4)) to.setBinaryParameter(index, ByteArray(4).also { ByteConverter.int4(it, 0, value) }, Oid.INT4)
        else to.setLiteralParameter(index, value.toString(), Oid.INT4)

    private fun short(index: Int, value: Int) =
        if (pg.binaryTransferSend(Oid.INT2)) to.setBinaryParameter(index, ByteArray(2).also { ByteConverter.int2(it, 0, value) }, Oid.INT2)
        else to.setLiteralParameter(index, value.toString(), Oid.INT2)

    fun boolean(index: Int, value: Boolean) = to.setLiteralParameter(index, if (value) "TRUE" else "FALSE", Oid.BOOL)

    fun string(index: Int, value: String) = to.setStringParameter(index, value, stringOid)

    fun uuid(index: Int, value: UUID) =
        if (pg.binaryTransferSend(Oid.UUID)) {
            val bytes = ByteArray(16)
            ByteConverter.int8(bytes, 0, value.mostSignificantBits)
            ByteConverter.int8(bytes, 8, value.leastSignificantBits)
            to.setBinaryParameter(index, bytes, Oid.UUID)
        } else {
            to.setLiteralParameter(index, value.toString(), Oid.UUID)
        }

    /** False for a `java.sql.Types` value the driver refuses. */
    fun nothing(index: Int, sqlType: Int): Boolean {
        val oid = when (sqlType) {
            Types.SQLXML -> Oid.XML
            Types.INTEGER -> Oid.INT4
            Types.TINYINT, Types.SMALLINT -> Oid.INT2
            Types.BIGINT -> Oid.INT8
            Types.REAL -> Oid.FLOAT4
            Types.DOUBLE, Types.FLOAT -> Oid.FLOAT8
            Types.DECIMAL, Types.NUMERIC -> Oid.NUMERIC
            Types.CHAR -> Oid.BPCHAR
            Types.VARCHAR, Types.LONGVARCHAR -> stringOid
            Types.DATE -> Oid.DATE
            Types.BOOLEAN, Types.BIT -> Oid.BOOL
            Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> Oid.BYTEA
            Types.TIME, Types.TIME_WITH_TIMEZONE, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE,
            Types.ARRAY, Types.DISTINCT, Types.STRUCT, Types.NULL, Types.OTHER -> Oid.UNSPECIFIED
            else -> return false
        }
        to.setNull(index, oid)
        return true
    }

    /** `PgPreparedStatement.setObject`; false for a value that is not rebuilt here, which the ordinary path binds. */
    fun any(index: Int, value: Any): Boolean {
        when (value) {
            is UUID -> uuid(index, value)
            is String -> string(index, value)
            is BigDecimal -> decimal(index, value)
            is Short -> short(index, value.toInt())
            is Int -> int(index, value)
            is Long -> long(index, value)
            is Float ->
                if (pg.binaryTransferSend(Oid.FLOAT4)) to.setBinaryParameter(index, ByteArray(4).also { ByteConverter.float4(it, 0, value) }, Oid.FLOAT4)
                else to.setLiteralParameter(index, value.toString(), Oid.FLOAT8) // the driver's own choice
            is Double ->
                if (pg.binaryTransferSend(Oid.FLOAT8)) to.setBinaryParameter(index, ByteArray(8).also { ByteConverter.float8(it, 0, value) }, Oid.FLOAT8)
                else to.setLiteralParameter(index, value.toString(), Oid.FLOAT8)
            is ByteArray -> to.setBytea(index, value.copyOf(), 0, value.size)
            is PGTimestamp -> return false // carries a calendar of its own
            is Timestamp -> pg.timestampUtils.let { to.setStringParameter(index, it.toString(it.getSharedCalendar(null), value), Oid.UNSPECIFIED) }
            is Boolean -> boolean(index, value)
            is Byte -> short(index, value.toInt())
            is PGobject -> return pgObject(index, value)
            is Char -> string(index, value.toString())
            is LocalDate -> to.setStringParameter(index, pg.timestampUtils.toString(value), Oid.DATE)
            is LocalTime -> to.setStringParameter(index, pg.timestampUtils.toString(value), Oid.TIME)
            is OffsetTime -> to.setStringParameter(index, pg.timestampUtils.toString(value), Oid.TIMETZ)
            is LocalDateTime -> to.setStringParameter(index, pg.timestampUtils.toString(value), Oid.TIMESTAMP)
            is OffsetDateTime -> to.setStringParameter(index, pg.timestampUtils.toString(value), Oid.TIMESTAMPTZ)
            is BigInteger -> to.setLiteralParameter(index, value.toString(), Oid.NUMERIC)
            is LongArray -> return array(index, "int8", value)
            is IntArray -> return array(index, "int4", value)
            is Array<*> -> return array(index, elementTypeOf(value.javaClass) ?: return false, value)
            else -> return false
        }
        return true
    }

    private fun decimal(index: Int, value: BigDecimal) {
        val binary = if (!pg.binaryTransferSend(Oid.NUMERIC)) null else try {
            ByteConverter.numeric(value)
        } catch (_: IllegalArgumentException) {
            null // the binary form cannot hold it, and the server refuses the text
        }
        if (binary != null) to.setBinaryParameter(index, binary, Oid.NUMERIC) else to.setLiteralParameter(index, value.toString(), Oid.NUMERIC)
    }

    /** The store's pooled arrays, and any other value that names its type. */
    private fun pgObject(index: Int, value: PGobject): Boolean {
        val oid = pg.typeInfo.getPGType(value.type)
        if (oid == Oid.UNSPECIFIED) return false
        if (value is PGBinaryObject && pg.binaryTransferSend(oid)) {
            val length = value.lengthInBytes()
            if (length == 0) to.setNull(index, oid) else to.setBinaryParameter(index, ByteArray(length).also { value.toBytes(it, 0) }, oid)
        } else {
            val text = value.value
            if (text == null) to.setNull(index, oid) else to.setStringParameter(index, text, oid)
        }
        return true
    }

    /** The element types whose arrays the driver sends in binary, under the names its own encoder gives them. */
    private fun elementTypeOf(array: Class<*>): String? = when (array.componentType) {
        String::class.java -> "varchar"
        Long::class.javaObjectType -> "int8"
        Int::class.javaObjectType -> "int4"
        Short::class.javaObjectType -> "int2"
        Double::class.javaObjectType -> "float8"
        Float::class.javaObjectType -> "float4"
        Boolean::class.javaObjectType -> "bool"
        else -> null
    }

    /** Encoded by the driver. In simple query mode it writes an array as text, which is left to the ordinary path. */
    private fun array(index: Int, elementType: String, value: Any): Boolean {
        val encoded = pg.createArrayOf(elementType, value) as? PgArray ?: return false
        val bytes = encoded.toBytes() ?: return false
        to.setBinaryParameter(index, bytes, pg.typeInfo.getPGArrayType(elementType))
        return true
    }
}
