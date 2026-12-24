package net.jasperfx.marten.storage

import net.jasperfx.events.EventTypeNames
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.IndexDeclaration
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.UniqueIndexType
import net.jasperfx.weasel.BinaryCopy
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TableColumn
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
 * The column types a duplicated field's value can be written as, each with the names PostgreSQL and Marten know it
 * by and the OID of the type, which a binary `COPY` of an array needs. A column type that is not here (one the
 * application named with `pgType`, such as `citext`) is still written by a session, through a cast the server does;
 * a bulk insert cannot write it, because a binary copy converts nothing.
 */
internal enum class DuplicatedColumnType(val oid: Int, vararg val names: String) {
    TEXT(BinaryCopy.OID_TEXT, "text"),
    VARCHAR(BinaryCopy.OID_VARCHAR, "varchar", "character varying"),
    BOOLEAN(BinaryCopy.OID_BOOLEAN, "boolean", "bool"),
    SMALLINT(BinaryCopy.OID_SMALLINT, "smallint", "int2"),
    INTEGER(BinaryCopy.OID_INTEGER, "integer", "int", "int4"),
    BIGINT(BinaryCopy.OID_BIGINT, "bigint", "int8"),
    REAL(BinaryCopy.OID_REAL, "real", "float4"),
    DOUBLE(BinaryCopy.OID_DOUBLE, "double precision", "float8"),
    NUMERIC(BinaryCopy.OID_NUMERIC, "decimal", "numeric"),
    UUID(BinaryCopy.OID_UUID, "uuid"),
    TIMESTAMP(BinaryCopy.OID_TIMESTAMP, "timestamp", "timestamp without time zone"),
    TIMESTAMPTZ(BinaryCopy.OID_TIMESTAMPTZ, "timestamptz", "timestamp with time zone"),
    DATE(BinaryCopy.OID_DATE, "date"),
    TIME(BinaryCopy.OID_TIME, "time", "time without time zone"),
    INTERVAL(BinaryCopy.OID_INTERVAL, "interval"),
    JSONB(BinaryCopy.OID_JSONB, "jsonb");

    /**
     * [value] as this column type holds it, or null when a value of its class cannot be one: the exact Java type a
     * session binds and a copy writes. An `Instant` is the UTC wall clock in a `timestamp` column, which is what
     * `mt_immutable_timestamp` reads out of the stored text. A `LocalDateTime` has no instant, so a
     * `timestamp with time zone` column takes none: such a field is refused when the store is built
     * ([DuplicatedFields.resolve]), and a value that reaches one some other way is refused here.
     */
    fun convert(value: Any): Any? = when (this) {
        TEXT, VARCHAR -> when (value) {
            is String -> value
            is Number, is java.util.UUID, is Boolean -> value.toString()
            else -> null
        }
        BOOLEAN -> value as? Boolean
        SMALLINT -> whole(value)?.takeIf { it >= Short.MIN_VALUE && it <= Short.MAX_VALUE }?.toShort()
        INTEGER -> whole(value)?.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()
        BIGINT -> whole(value)
        REAL -> (value as? Number)?.toFloat()
        DOUBLE -> (value as? Number)?.toDouble()
        NUMERIC -> when (value) {
            is BigDecimal -> value
            is Double, is Float -> BigDecimal(value.toString())
            else -> whole(value)?.let(BigDecimal::valueOf)
        }
        UUID -> value as? java.util.UUID
        TIMESTAMP -> when (value) {
            is LocalDateTime -> value
            is Instant -> LocalDateTime.ofInstant(value, ZoneOffset.UTC)
            else -> null
        }
        TIMESTAMPTZ -> when (value) {
            is OffsetDateTime -> value
            is Instant -> value.atOffset(ZoneOffset.UTC)
            else -> null
        }
        DATE -> value as? LocalDate
        TIME -> value as? LocalTime
        INTERVAL -> value as? Duration
        JSONB -> value as? String
    }

    private fun whole(value: Any): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        else -> null
    }

    /** Write [value], which [convert] made, as one value of a binary copy: a field, or an element of an array. */
    fun copy(copy: BinaryCopy, value: Any) {
        when (this) {
            TEXT, VARCHAR -> copy.writeText(value as String)
            BOOLEAN -> copy.writeBoolean(value as Boolean)
            SMALLINT -> copy.writeShort(value as Short)
            INTEGER -> copy.writeInt(value as Int)
            BIGINT -> copy.writeLong(value as Long)
            REAL -> copy.writeFloat(value as Float)
            DOUBLE -> copy.writeDouble(value as Double)
            NUMERIC -> copy.writeNumeric(value as BigDecimal)
            UUID -> copy.writeUuid(value as java.util.UUID)
            // one of .NET's two extremes arrives as the Java extreme of its sign (NpgsqlMoments), and is an infinity
            TIMESTAMP -> NpgsqlMoments.infinityOf(value)?.let(copy::writeTimestampInfinity) ?: copy.writeTimestamp(value as LocalDateTime)
            TIMESTAMPTZ -> NpgsqlMoments.infinityOf(value)?.let(copy::writeTimestampInfinity) ?: copy.writeTimestampTz((value as OffsetDateTime).toInstant())
            DATE -> NpgsqlMoments.infinityOf(value)?.let(copy::writeDateInfinity) ?: copy.writeDate(value as LocalDate)
            TIME -> copy.writeTime(value as LocalTime)
            INTERVAL -> {
                val duration = value as Duration
                val days = daysOf(duration)
                if (days < Int.MIN_VALUE || days > Int.MAX_VALUE) throw IllegalArgumentException("The duration $duration is outside what a PostgreSQL interval holds")
                copy.writeInterval(0, days.toInt(), microsOf(duration))
            }
            JSONB -> copy.writeJsonb((value as String).toByteArray(Charsets.UTF_8))
        }
    }

    companion object {
        private val PARENTHESIZED = Regex("\\([^)]*\\)")
        private val WHITESPACE = Regex("\\s+")

        /** A column type as it is compared: lower case, no length or precision, single spaces. */
        fun normalize(pgType: String): String = pgType.lowercase().replace(PARENTHESIZED, "").replace(WHITESPACE, " ").trim()

        /** The type named [normalized] ([normalize]'s answer), or null for one this store has no writer for. */
        fun of(normalized: String): DuplicatedColumnType? = entries.firstOrNull { normalized in it.names }

        /**
         * The whole days of a duration, toward zero, as .NET's `TimeSpan.Days` counts them: the days of its
         * magnitude, where `Duration.toDays()` counts the days of its seconds and so takes a negative duration of
         * a nanosecond under a day for a whole day.
         */
        fun daysOf(duration: Duration): Long {
            val days = duration.abs().toDays()
            return if (duration.isNegative) -days else days
        }

        /**
         * What a duration has beyond its whole days ([daysOf]), in microseconds, cut toward zero: Npgsql divides a
         * `TimeSpan`'s ticks by ten, so a negative duration loses its seventh digit as a positive one does
         * ([NpgsqlMoments]).
         */
        fun microsOf(duration: Duration): Long {
            val magnitude = duration.abs()
            val rest = magnitude.minusDays(magnitude.toDays())
            val micros = rest.seconds * 1_000_000L + rest.nano / 1000
            return if (duration.isNegative) -micros else micros
        }
    }
}

/**
 * One duplicated field of a document type (#42): Marten's `DuplicatedField`, a member kept in a column of its own
 * beside the stored document, which every write of a document fills. It knows the column, what a write puts into
 * it, and the SQL that fills it from the stored document for the rows a write did not touch (a backfill, the
 * refresh after a patch).
 *
 * | | Marten 10.7.0 | Here |
 * |---|---|---|
 * | the column's name | `ToTableAlias` of the stored names, joined with nothing | the same |
 * | the column's type | Weasel's type for the member, the duplicated-field enum storage and the timestamp setting | the same, for the member's .NET twin |
 * | a write | the member's value, read from the document | the same |
 * | the SQL that fills it | `"column" = <selector>` | the same, but where Marten's selector gives another value than its write (below) |
 *
 * **Where the fill differs from Marten's**, each because Marten's selector and Marten's write disagree and the write
 * is what both runtimes store (the lead's call on the node, 2026-12-24; measured in `interop/README.md`):
 * - an enum whose duplicated storage is not the serializer's: Marten's selector copies the stored form into the
 *   column, the integer's text into a `varchar` or the name into an `integer`, which fails. Here a `CASE` over the
 *   enum's constants gives what a write gives;
 * - an `Instant` in a `timestamp with time zone` column (the setting off): Marten's selector is
 *   `mt_immutable_timestamp`, whose result the server then reads in the session's zone. Here it is
 *   `mt_immutable_timestamptz`, which reads the stored offset;
 * - a list in a `jsonb` column: the column holds the member's JSON on every path;
 * - a date or a time at one of .NET's two extremes, or with digits below a microsecond: a write gives what Npgsql
 *   sends ([NpgsqlMoments]: `-infinity`, `infinity`, the time cut to microseconds), and Marten's selector reads the
 *   stored text as it is. Here the selector gives the write's value.
 *
 * Every piece of SQL here is written in this codebase or by the application's configuration (`pgType`): the stored
 * names and an enum's constants are escaped literals, the column an [Identifier]. No document value is part of it;
 * a value travels as a bound parameter or as copy data.
 */
internal class DuplicatedField(
    val member: StoredMember,
    /** The column's type as the table declares it: the member's own, or the application's `pgType`. */
    val pgType: String,
    val notNull: Boolean,
    documentType: Class<*>,
    private val members: StoredMembers,
) {
    private val serializer: StoreSerializer = members.serializer
    private val enumStorage: EnumStorage = members.duplicatedFieldEnumStorage

    /** Marten's `ColumnName`: the stored names, joined with nothing, as a table alias. */
    val columnName: String = columnNameOf(member)
    val column: Identifier = Identifier.of(columnName.lowercase())

    /** `type.path`, for messages. */
    private val described: String = documentType.name + "." + member.path

    private val normalizedType: String = DuplicatedColumnType.normalize(pgType)
    private val isArray: Boolean = normalizedType.endsWith("[]")

    /** The column's type, or its element's for an array; null for a type this store has no writer for. */
    private val columnType: DuplicatedColumnType? =
        DuplicatedColumnType.of(if (isArray) normalizedType.removeSuffix("[]").trim() else normalizedType)

    /** True for a collection kept as its JSON, in a `jsonb` column. */
    private val isJson: Boolean = member.kind == StoredMemberKind.VALUE_COLLECTION && !isArray

    /** What the column holds for each constant of an enum member, or of an enum element; empty for any other member. */
    private val enumValues: Map<Enum<*>, Any> =
        enumValuesOf(if (member.kind == StoredMemberKind.VALUE_COLLECTION) members.elementOf(member.type) else member.type)

    /**
     * What stands for the value in an `insert` or an `update`: a parameter the server takes as the column's type, or
     * a cast of one where the value travels as text (an array, an interval, JSON, a type this store has no writer for).
     */
    val placeholder: String = when {
        isJson || isArray || columnType == null || columnType == DuplicatedColumnType.INTERVAL || columnType == DuplicatedColumnType.JSONB ->
            SqlText().append("CAST(? as ").appendFragment(pgType).append(")").toString()
        else -> "?"
    }

    /** Marten's `UpdateSqlFragment()`: `"column" = <the member read out of the stored document as the column's type>`. */
    val updateFragment: String = SqlText().appendQuotedIdentifier(column).append(" = ").appendFragment(selector()).toString()

    /** Marten's `SelectorForDuplication`, with the three corrections the class comment lists. */
    private fun selector(): String {
        val raw = member.rawLocator
        return when (member.kind) {
            StoredMemberKind.STRING -> raw
            StoredMemberKind.BOOLEAN, StoredMemberKind.CAST ->
                // a duration loses its digits below a microsecond, as a write cuts them
                members.cast(if (columnType == DuplicatedColumnType.INTERVAL) NpgsqlMoments.microseconds(raw) else raw, pgType)
            StoredMemberKind.ENUM_AS_INTEGER ->
                if (enumStorage == EnumStorage.AS_INTEGER) members.cast(raw, pgType) else members.cast(enumCase(raw, member.type.rawClass), pgType)
            StoredMemberKind.ENUM_AS_STRING ->
                if (enumStorage == EnumStorage.AS_STRING) raw else members.cast(enumCase(raw, member.type.rawClass), pgType)
            StoredMemberKind.DATE_TIME, StoredMemberKind.DATE_TIME_OFFSET, StoredMemberKind.DATE_ONLY, StoredMemberKind.TIME_ONLY ->
                moment(raw) ?: member.typedLocator
            StoredMemberKind.VALUE_COLLECTION -> {
                if (!isArray) return raw
                val element = members.elementOf(member.type)
                val sql = SqlText().append("CAST(ARRAY(SELECT ")
                val each = if (element.isEnumType && enumStorage != serializer.enumStorage) enumCase("e", element.rawClass) else momentElement("e")
                if (each != null) {
                    // the elements, each as what a write gives for it
                    sql.appendFragment(each).append(" FROM jsonb_array_elements_text(").appendFragment(raw).append(") as e")
                } else {
                    sql.append("jsonb_array_elements_text(").appendFragment(raw).append(")")
                }
                sql.append(") as ").appendFragment(pgType).append(")").toString()
            }
            else -> throw IllegalStateException("A ${member.kind} member cannot be a duplicated field")
        }
    }

    /**
     * A date or a time read out of the stored text [raw] as a write puts it into this column (`NpgsqlMoments`): the
     * digits below a microsecond cut off, and .NET's two extremes as infinity. Null for a column that is not a
     * `date`, a `timestamp`, a `timestamp with time zone` or a `time`, where Marten's locator stands.
     */
    private fun moment(raw: String): String? {
        val cut = NpgsqlMoments.microseconds(raw)
        return when (columnType) {
            DuplicatedColumnType.DATE -> NpgsqlMoments.dateFill(members.immutable("mt_immutable_date", raw))
            DuplicatedColumnType.TIMESTAMP -> NpgsqlMoments.timestampFill(members.immutable("mt_immutable_timestamp", cut), raw, withTimeZone = false)
            // Marten's locator for a DateTime here is mt_immutable_timestamp, whose result the server reads in the session's zone
            DuplicatedColumnType.TIMESTAMPTZ -> NpgsqlMoments.timestampFill(members.immutable("mt_immutable_timestamptz", cut), raw, withTimeZone = true)
            DuplicatedColumnType.TIME -> members.immutable("mt_immutable_time", cut)
            else -> null
        }
    }

    /** [moment] for one element of an array, read from the text [element] and answered as text, which the array's cast reads. */
    private fun momentElement(element: String): String? {
        val cut = NpgsqlMoments.microseconds(element)
        fun typed(text: String) = members.cast(text, columnType!!.names.last())
        fun asText(sql: String) = members.cast(sql, "text")
        return when (columnType) {
            DuplicatedColumnType.DATE -> asText(NpgsqlMoments.dateFill(typed(element)))
            DuplicatedColumnType.TIMESTAMP -> asText(NpgsqlMoments.timestampFill(typed(cut), element, withTimeZone = false))
            DuplicatedColumnType.TIMESTAMPTZ -> asText(NpgsqlMoments.timestampFill(typed(cut), element, withTimeZone = true))
            DuplicatedColumnType.TIME, DuplicatedColumnType.INTERVAL -> cut
            else -> null
        }
    }

    /** `CASE <text> WHEN '<stored form>' THEN <what the column holds> … END` over the constants of [enumType]. */
    private fun enumCase(text: String, enumType: Class<*>): String {
        val sql = SqlText().append("CASE ").appendFragment(text)
        for ((constant, held) in enumValuesOf(enumType)) {
            sql.append(" WHEN ").appendEscapedLiteral(serializer.storedEnumValue(constant).toString()).append(" THEN ")
            if (held is Int) sql.appendNumber(held.toLong()) else sql.appendEscapedLiteral(held as String)
        }
        return sql.append(" END").toString()
    }

    /**
     * What the column holds for each constant of [type] when it is an enum: Marten's binder, `ToString()` or
     * `Convert.ToInt32`. Where the duplicated storage is the serializer's, that is the stored form itself.
     */
    private fun enumValuesOf(type: tools.jackson.databind.JavaType): Map<Enum<*>, Any> =
        if (type.isEnumType) enumValuesOf(type.rawClass) else emptyMap()

    private fun enumValuesOf(enumType: Class<*>): Map<Enum<*>, Any> {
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

    /** The member's value in [document] as the serializer reads it, unwrapped; null when it has none. */
    private fun read(document: Any): Any? {
        var at: Any = document
        for (step in member.steps) {
            at = serializer.unwrapped(step.read(at)) ?: return null
        }
        return at
    }

    /** One scalar as the column takes it: an enum as the column holds it, the rest in the Java type of the column. */
    private fun scalar(value: Any): Any {
        val plain: Any = when (value) {
            is Enum<*> -> enumValues[value] ?: enumValuesOf(value.declaringJavaClass).getValue(value)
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
            "$described is duplicated into a column of type $pgType, which cannot hold a ${value.javaClass.name}. Give the duplicated field " + // sql-gate: an exception's message, not SQL
                "a column type its values fit, or leave the type to the store")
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
        "$described holds a date or a time outside what a PostgreSQL column of type $pgType holds (4713 BC to 294276 AD for a time, to 5874897 AD " + // sql-gate: an exception's message, not SQL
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
        else -> throw IllegalArgumentException("$described is duplicated into an array column, and a ${value.javaClass.name} is not a list or an array")
    }

    /** Bind the value [document] has for this field, as the next parameter: the value of [placeholder]. */
    fun bind(builder: CommandBuilder, document: Any) {
        val value = read(document)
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

    /** Write the value [document] has for this field as the next field of a binary copy's row. */
    fun copy(copy: BinaryCopy, document: Any) {
        val type = columnType ?: throw IllegalArgumentException(
            "$described is duplicated into a column of type $pgType, which a bulk insert cannot write: a binary COPY converts nothing, and " + // sql-gate: an exception's message, not SQL
                "this store has no writer for that type. Store such documents through a session")
        val value = read(document)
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

    /** The column of the table: Marten's `DuplicatedFieldColumn`. */
    fun toColumn(): TableColumn = DuplicatedFieldColumn(this)

    override fun toString(): String = "DuplicatedField(${member.path} -> $columnName $pgType)"

    companion object {
        /** Marten's `DuplicatedField.ColumnName`: the stored names with nothing between them, split at their capitals and lower-cased. */
        fun columnNameOf(member: StoredMember): String = EventTypeNames.toTableAlias(member.storedNames.joinToString(""))
    }
}

/**
 * Marten's `DuplicatedFieldColumn`: a column that, added to a table that has rows, is filled from the stored
 * documents in the same migration (Marten's `Bug_1002`), and whose type cannot be altered in place, so a change of
 * type drops the column and adds it again.
 */
internal class DuplicatedFieldColumn(private val field: DuplicatedField) : TableColumn(field.columnName, field.pgType) {
    init {
        allowNulls = !field.notNull
    }

    override fun addColumnSql(parent: Table): String =
        SqlText().appendFragment(super.addColumnSql(parent)).append("update ").appendIdentifier(parent.identifier).append(" set ")
            .appendFragment(field.updateFragment).append(";").toString()

    override fun alterColumnTypeSql(table: Table, changeActual: TableColumn): String =
        SqlText().append("alter table ").appendIdentifier(table.identifier).append(" drop column ").appendIdentifier(identifier).append(";")
            .appendFragment(addColumnSql(table)).toString()
}

/**
 * The duplicated fields of a document type, from what its mapping declares: Marten's `DocumentMapping.DuplicatedFields`
 * after `Duplicate`, `[DuplicateField]` and a unique index over duplicated fields have run, in the order of the first
 * declaration of each member. A member declared twice is one field: a later `duplicate` gives it its column type
 * when it names one, and its nullability.
 */
internal object DuplicatedFields {
    fun resolve(mapping: DocumentMapping<*>, members: StoredMembers): List<DuplicatedField> {
        val type = mapping.documentType
        val pending = LinkedHashMap<String, Pending>()
        for (declaration in mapping.indexDeclarations) {
            when (declaration) {
                is IndexDeclaration.Duplicate -> {
                    val member = members.find(declaration.subClass ?: type, declaration.memberPath, "a duplicated field")
                    val existing = pending[keyOf(member)]
                    if (existing == null) {
                        pending[keyOf(member)] = Pending(member, declaration.pgType, declaration.notNull)
                    } else if (declaration.updatesExisting) {
                        // Marten's DuplicateField(members, …): the type only when one is given, the nullability always
                        if (declaration.pgType != null) existing.pgType = declaration.pgType
                        existing.notNull = declaration.notNull
                    }
                }
                is IndexDeclaration.Unique -> if (declaration.indexType == UniqueIndexType.DUPLICATED_FIELD) {
                    for (path in declaration.memberPaths) {
                        val member = members.find(type, path, "a unique index over duplicated fields")
                        val existing = pending[keyOf(member)]
                        // measured against Marten 10.7.0: its AddUniqueIndex duplicates the member with no settings, which takes NOT NULL off
                        if (existing == null) pending[keyOf(member)] = Pending(member, null, false) else existing.notNull = false
                    }
                }
                // Marten's AddForeignKey: the id is its own column, any other member is duplicated with no settings
                is IndexDeclaration.DocumentKey -> if (!isId(mapping, declaration.memberPath)) {
                    val member = members.find(type, declaration.memberPath, "a foreign key")
                    val existing = pending[keyOf(member)]
                    if (existing == null) pending[keyOf(member)] = Pending(member, null, false) else existing.notNull = false
                }
                is IndexDeclaration.ExternalKey -> {
                    val member = members.find(type, declaration.memberPath, "a foreign key")
                    val existing = pending[keyOf(member)]
                    if (existing == null) pending[keyOf(member)] = Pending(member, null, false) else existing.notNull = false
                }
                else -> {}
            }
        }
        return pending.values.map { build(type, it, members) }
    }

    /** True when [path] names the document's id, or a member of it: Marten's `members.Contains(IdMember)`. */
    fun isId(mapping: DocumentMapping<*>, path: String): Boolean {
        val id = mapping.identity.memberName
        return path == id || path.startsWith(id + ".")
    }

    /** One field per member: the names the classes declare, down the path. */
    fun keyOf(member: StoredMember): String = member.names.joinToString(".")

    private class Pending(val member: StoredMember, var pgType: String?, var notNull: Boolean)

    private fun build(type: Class<*>, pending: Pending, members: StoredMembers): DuplicatedField {
        val member = pending.member
        val raw = member.type.rawClass
        // Marten 10.7.0 makes a smallint[] of a byte[], filled from a JSON array, though both runtimes store one Base64 string
        if (raw == ByteArray::class.java) throw InvalidDocumentException(
            "${type.name} cannot have a duplicated field on '${member.path}': a byte[] is stored as one Base64 string, and the column Marten makes " + // sql-gate: an exception's message, not SQL
                "for it is a smallint[] filled from a JSON array, which no stored document has. Duplicate a member that holds the value in another form")
        val own = when (member.kind) {
            StoredMemberKind.STRING -> "varchar"
            StoredMemberKind.BOOLEAN, StoredMemberKind.CAST, StoredMemberKind.DATE_TIME_OFFSET, StoredMemberKind.DATE_ONLY, StoredMemberKind.TIME_ONLY -> member.pgType
            StoredMemberKind.ENUM_AS_INTEGER, StoredMemberKind.ENUM_AS_STRING ->
                if (members.duplicatedFieldEnumStorage == EnumStorage.AS_INTEGER) "integer" else "varchar"
            StoredMemberKind.DATE_TIME ->
                if (members.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime) "timestamp without time zone" else "timestamp with time zone"
            // Weasel has a column type for an array and none for a list, which is jsonb
            StoredMemberKind.VALUE_COLLECTION -> when {
                !member.type.isArrayType -> "jsonb"
                members.elementOf(member.type).isEnumType && members.duplicatedFieldEnumStorage == EnumStorage.AS_STRING -> "varchar[]"
                else -> member.pgType
            }
            StoredMemberKind.CHILD_COLLECTION, StoredMemberKind.CHILD_DOCUMENT, StoredMemberKind.DICTIONARY -> throw InvalidDocumentException(
                "${type.name} cannot have a duplicated field on '${member.path}': the member is a ${members.describe(member.type)}, and only a " + // sql-gate: an exception's message, not SQL
                    "string, a number, a boolean, a UUID, an enum, a date or a time, or a list or an array of those, can be kept in a column. " +
                    "See docs/marten/INDEXES.md for the member types")
        }
        val pgType = pending.pgType ?: own
        // The lead's call on the node (2026-12-24): Marten 10.7.0 refuses the write (Npgsql takes no DateTime of
        // Kind Unspecified for such a column), and the instant would be the writing JVM's zone's.
        val held = if (member.kind == StoredMemberKind.VALUE_COLLECTION) members.elementOf(member.type).rawClass else raw
        val columnType = DuplicatedColumnType.of(DuplicatedColumnType.normalize(pgType).removeSuffix("[]").trim())
        if (held == LocalDateTime::class.java && columnType == DuplicatedColumnType.TIMESTAMPTZ) throw InvalidDocumentException(
            "${type.name} cannot have a duplicated field on '${member.path}' in a column of type $pgType: a LocalDateTime has no time zone, so the " + // sql-gate: an exception's message, not SQL
                "instant in the column would depend on the zone of the JVM that wrote it. Make the member an Instant or an OffsetDateTime, or keep " +
                "it in a `timestamp without time zone` column: leave duplicatedFieldUseTimestampWithoutTimeZoneForDateTime at its default (true) " +
                "and give the field no pgType with a time zone")
        return DuplicatedField(member, pgType, pending.notNull, type, members)
    }
}
