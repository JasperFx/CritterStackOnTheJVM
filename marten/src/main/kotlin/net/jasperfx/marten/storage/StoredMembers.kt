package net.jasperfx.marten.storage

import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MemberStep
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import tools.jackson.databind.JavaType
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.UUID

/**
 * What a member of the stored document is to SQL: the kinds of Marten's `IQueryableMember` an index, a duplicated
 * field or a foreign key can be declared over, each with the way Marten reads it out of `data`.
 */
internal enum class StoredMemberKind {
    /** A `String`: Marten's `StringMember`. Read as text. */
    STRING,

    /** A `boolean`: Marten's `BooleanMember`. `CAST(… as boolean)`. */
    BOOLEAN,

    /** A number, a `UUID`, a `Duration`: Marten's `SimpleCastMember`. `CAST(… as <column type>)`. */
    CAST,

    /** An enum stored as its integer: Marten's `EnumAsIntegerMember`. `CAST(… as integer)`. */
    ENUM_AS_INTEGER,

    /** An enum stored as its name: Marten's `EnumAsStringMember`. Read as text. */
    ENUM_AS_STRING,

    /** An `Instant` or a `LocalDateTime` (.NET's `DateTime`): `mt_immutable_timestamp(…)`. */
    DATE_TIME,

    /** An `OffsetDateTime` or a `ZonedDateTime` (.NET's `DateTimeOffset`): `mt_immutable_timestamptz(…)`. */
    DATE_TIME_OFFSET,

    /** A `LocalDate` (.NET's `DateOnly`): `mt_immutable_date(…)`. */
    DATE_ONLY,

    /** A `LocalTime` (.NET's `TimeOnly`): `mt_immutable_time(…)`. */
    TIME_ONLY,

    /** A list, a set or an array of scalars: Marten's `ValueCollectionMember`. `CAST(… as jsonb)`. */
    VALUE_COLLECTION,

    /** A list, a set or an array of anything else: Marten's `ChildCollectionMember`. `data -> 'name'`. */
    CHILD_COLLECTION,

    /** A nested object: Marten's `ChildDocument`. `data -> 'name'`, and its members are read through it. */
    CHILD_DOCUMENT,

    /** A map: Marten's `DictionaryMember`. */
    DICTIONARY,
}

/**
 * One member of a stored document as SQL reaches it: the locator half of Marten's `IQueryableMember` (#42). The
 * locators are written against the bare `data` column, which is the form an index definition and a duplicated
 * field's backfill take; the query nodes (#28) put the table alias in front and add the comparisons.
 *
 * Every piece of a locator is written in this codebase or by the application's configuration: the column, the
 * operators, a column type from [StoredMembers], the store's schema as an [Identifier], and the stored member names,
 * which come from the document class and its annotations and are written as escaped literals. No document value
 * is part of one.
 */
internal class StoredMember(
    /** The path as it was declared: `address.city`. */
    val path: String,
    /** The members' names as the classes declare them, one for each part of the path. */
    val names: List<String>,
    /** The names the members are stored under, one for each part of the path. */
    val storedNames: List<String>,
    /** The type of what is written for the member. */
    val type: JavaType,
    val kind: StoredMemberKind,
    /** The column type of the member's value: what Weasel's `GetDatabaseType` gives for the .NET twin. */
    val pgType: String,
    /** Marten's `RawLocator`, without the table alias. */
    val rawLocator: String,
    /** Marten's `TypedLocator`, without the table alias. */
    val typedLocator: String,
    /**
     * True for a member Marten's `ComputedIndex` applies its casing to: one declared as a `String`. A type that
     * wraps a string is read as text and keeps its case, as Marten's string value types do.
     */
    val isString: Boolean,
    /** How each part of the path is read from an instance, in order (#42's duplicated fields). */
    val steps: List<MemberStep> = emptyList(),
) {
    /**
     * This member as an index sees it once it is a duplicated field: Marten's `DuplicatedField`, whose locators are
     * its column. [column] is the column's name as SQL writes it.
     */
    fun asColumn(column: String): StoredMember = StoredMember(path, names, storedNames, type, kind, pgType, column, column, isString, steps)

    /**
     * What a computed index is over: Marten's `ComputedIndex.buildColumns`, which takes the raw locator of anything
     * enumerable but a child collection, and the typed locator of everything else.
     */
    val indexExpression: String
        get() = if (kind == StoredMemberKind.VALUE_COLLECTION || kind == StoredMemberKind.DICTIONARY) rawLocator else typedLocator

    override fun toString(): String = "$path: $kind ($pgType)"
}

/**
 * Finds the members of a store's document types and says how SQL reads each: Marten's
 * `StoreOptions.CreateQueryableMember`, for the JVM types that have a .NET twin (#31's table in `docs/marten/JSON.md`).
 * One per store: the stored names and the enum storage are the store's serializer's, and the `mt_immutable_*`
 * functions are in the store's schema. It keeps nothing.
 *
 * A member whose type has no twin Marten can index is refused, with the member and the type named.
 */
internal class StoredMembers(
    internal val serializer: StoreSerializer,
    storeSchema: String,
    /** How a duplicated enum is held: Marten's `Advanced.DuplicatedFieldEnumStorage`, the serializer's unless the store says otherwise. */
    internal val duplicatedFieldEnumStorage: EnumStorage = serializer.enumStorage,
    /** Marten's `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime`. */
    internal val duplicatedFieldUseTimestampWithoutTimeZoneForDateTime: Boolean = true,
    /** Marten's `Advanced.UseNGramSearchWithUnaccent`: the second argument of `mt_grams_vector` in an ngram index. */
    internal val useNGramSearchWithUnaccent: Boolean = false,
) {
    private val schema: Identifier = Identifier.of(storeSchema)

    /**
     * The member [path] names in a document of [documentType]. [purpose] says what it is for, for the message of an
     * [InvalidDocumentException]: "an index", "a duplicated field".
     */
    fun find(documentType: Class<*>, path: String, purpose: String): StoredMember {
        val steps = try {
            serializer.memberSteps(documentType, path)
        } catch (e: IllegalArgumentException) {
            throw InvalidDocumentException("${documentType.name} cannot have $purpose on '$path': ${e.message}") // sql-gate: an exception's message, not SQL
        }
        // Marten's ChildDocument: every part before the last is read with ->, as a JSON value
        val parent = SqlText().append("data")
        for (i in 0 until steps.size - 1) {
            val step = steps[i]
            if (classify(step.type) != StoredMemberKind.CHILD_DOCUMENT) throw InvalidDocumentException(
                "${documentType.name} cannot have $purpose on '$path': '${step.name}' is a ${describe(step.type)}, which has no members to go into") // sql-gate: an exception's message, not SQL
            parent.append(" -> ").appendEscapedLiteral(step.storedName)
        }
        val last = steps.last()
        val kind = classify(last.type) ?: throw InvalidDocumentException(
            "${documentType.name} cannot have $purpose on '$path': the member '${last.name}' is a ${describe(last.type)}, " + // sql-gate: an exception's message, not SQL
                "which has no .NET twin that Marten reads out of the stored document by its type. See docs/marten/INDEXES.md for the member types")
        val text = SqlText().appendFragment(parent.toString()).append(" ->> ").appendEscapedLiteral(last.storedName).toString()
        val json = SqlText().appendFragment(parent.toString()).append(" -> ").appendEscapedLiteral(last.storedName).toString()
        val pgType = columnType(last.type, kind)
        val raw: String
        val typed: String
        when (kind) {
            StoredMemberKind.STRING, StoredMemberKind.ENUM_AS_STRING -> { raw = text; typed = text }
            StoredMemberKind.BOOLEAN, StoredMemberKind.CAST, StoredMemberKind.ENUM_AS_INTEGER -> { raw = text; typed = cast(text, pgType) }
            StoredMemberKind.DATE_TIME -> { raw = text; typed = immutable("mt_immutable_timestamp", text) }
            StoredMemberKind.DATE_TIME_OFFSET -> { raw = text; typed = immutable("mt_immutable_timestamptz", text) }
            StoredMemberKind.DATE_ONLY -> { raw = text; typed = immutable("mt_immutable_date", text) }
            StoredMemberKind.TIME_ONLY -> { raw = text; typed = immutable("mt_immutable_time", text) }
            // Marten's ValueCollectionMember: the raw locator is the array as jsonb, the typed one the array as its column type
            StoredMemberKind.VALUE_COLLECTION -> { raw = cast(text, "jsonb"); typed = cast(text, pgType) }
            StoredMemberKind.CHILD_COLLECTION -> { raw = text; typed = json }
            StoredMemberKind.CHILD_DOCUMENT -> { raw = json; typed = json }
            StoredMemberKind.DICTIONARY -> { raw = text; typed = json }
        }
        return StoredMember(path, steps.map { it.name }, steps.map { it.storedName }, last.type, kind, pgType, raw, typed,
            kind == StoredMemberKind.STRING && last.declared.rawClass == String::class.java, steps)
    }

    /**
     * The names [path] is stored under in a document of [documentType], one for each part: what a GIN index on a
     * member is over. Any member will do, whatever its type.
     */
    fun storedNames(documentType: Class<*>, path: String, purpose: String): List<String> {
        val steps = try {
            serializer.memberSteps(documentType, path)
        } catch (e: IllegalArgumentException) {
            throw InvalidDocumentException("${documentType.name} cannot have $purpose on '$path': ${e.message}") // sql-gate: an exception's message, not SQL
        }
        for (step in steps) if (step.storedName.contains('?')) throw InvalidDocumentException(
            "${documentType.name} cannot have $purpose on '$path': the stored name of '${step.name}' holds a '?', which an index definition cannot carry") // sql-gate: an exception's message, not SQL
        return steps.map { it.storedName }
    }

    internal fun cast(locator: String, pgType: String): String =
        SqlText().append("CAST(").appendFragment(locator).append(" as ").appendFragment(pgType).append(")").toString()

    internal fun immutable(function: String, locator: String): String =
        SqlText().appendIdentifier(schema).append(".").appendFragment(function).append("(").appendFragment(locator).append(")").toString()

    /** The kind of a member whose written type is [type], or null for a type Marten has no way to read. */
    private fun classify(type: JavaType): StoredMemberKind? {
        val raw = type.rawClass
        return when {
            raw == String::class.java -> StoredMemberKind.STRING
            type.isMapLikeType -> StoredMemberKind.DICTIONARY
            type.isEnumType -> if (serializer.enumStorage == EnumStorage.AS_INTEGER) StoredMemberKind.ENUM_AS_INTEGER else StoredMemberKind.ENUM_AS_STRING
            raw == Instant::class.java || raw == LocalDateTime::class.java -> StoredMemberKind.DATE_TIME
            raw == OffsetDateTime::class.java || raw == ZonedDateTime::class.java -> StoredMemberKind.DATE_TIME_OFFSET
            raw == LocalDate::class.java -> StoredMemberKind.DATE_ONLY
            raw == LocalTime::class.java -> StoredMemberKind.TIME_ONLY
            // Jackson writes a char[] as one string and System.Text.Json writes an array: no twin
            raw == CharArray::class.java -> null
            // a byte[] is among them, as in Marten, though both runtimes store it as one Base64 string
            type.isCollectionLikeType || type.isArrayType ->
                if (isValueElement(serializer.written(type.contentType))) StoredMemberKind.VALUE_COLLECTION else StoredMemberKind.CHILD_COLLECTION
            raw == Boolean::class.javaPrimitiveType || raw == Boolean::class.javaObjectType -> StoredMemberKind.BOOLEAN
            SCALARS.containsKey(raw) -> StoredMemberKind.CAST
            // Weasel has no column type for a Uri, so Marten reads it as it reads a nested document
            raw == java.net.URI::class.java -> StoredMemberKind.CHILD_DOCUMENT
            // any other type of the JDK has no .NET twin whose definition could be taken
            raw.name.startsWith("java.") && raw != Any::class.java -> null
            else -> StoredMemberKind.CHILD_DOCUMENT
        }
    }

    /**
     * Marten's `IsValueTypeForQuerying` for a collection's element: a string, a primitive, an enum, a `Guid`, a date
     * or a time. A `decimal`, a `BigInteger` and a `TimeSpan` are not among them, so their collections are child
     * collections, as a list of objects is.
     */
    private fun isValueElement(element: JavaType): Boolean {
        val raw = element.rawClass
        return raw == String::class.java || raw == UUID::class.java || element.isEnumType || element.isPrimitive ||
            raw in BOXES || raw == Instant::class.java || raw == LocalDateTime::class.java || raw == OffsetDateTime::class.java ||
            raw == ZonedDateTime::class.java || raw == LocalDate::class.java || raw == LocalTime::class.java
    }

    /** Weasel's `GetDatabaseType` for the .NET twin of [type]. */
    private fun columnType(type: JavaType, kind: StoredMemberKind): String = when (kind) {
        StoredMemberKind.STRING, StoredMemberKind.ENUM_AS_STRING -> "varchar"
        StoredMemberKind.BOOLEAN -> "boolean"
        StoredMemberKind.ENUM_AS_INTEGER -> "integer"
        StoredMemberKind.CAST -> SCALARS.getValue(type.rawClass)
        StoredMemberKind.DATE_TIME -> "timestamp without time zone"
        StoredMemberKind.DATE_TIME_OFFSET -> "timestamp with time zone"
        StoredMemberKind.DATE_ONLY -> "date"
        StoredMemberKind.TIME_ONLY -> "time without time zone"
        StoredMemberKind.VALUE_COLLECTION -> elementColumnType(serializer.written(type.contentType)) + "[]"
        StoredMemberKind.CHILD_COLLECTION, StoredMemberKind.CHILD_DOCUMENT, StoredMemberKind.DICTIONARY -> "jsonb"
    }

    /**
     * The column type of a value of [type] that is no member of a document (#50): Weasel's `GetDatabaseType`, an enum
     * under [enumStorage]. Null for a type with no .NET twin a column type is known for.
     */
    internal fun columnTypeOf(type: JavaType, enumStorage: EnumStorage): String? {
        val written = serializer.written(type)
        val enum = if (enumStorage == EnumStorage.AS_INTEGER) "integer" else "varchar"
        if (written.isEnumType) return enum
        if (written.isArrayType && elementOf(written).isEnumType) return "$enum[]"
        return classify(written)?.let { columnType(written, it) }
    }

    /** Marten's `ValueCollectionMember` asks for the element's type with enums as integers, whatever the store's storage. */
    private fun elementColumnType(element: JavaType): String {
        val raw = element.rawClass
        return when {
            raw == String::class.java -> "varchar"
            element.isEnumType -> "integer"
            raw == Boolean::class.javaPrimitiveType || raw == Boolean::class.javaObjectType -> "boolean"
            raw == Instant::class.java || raw == LocalDateTime::class.java -> "timestamp without time zone"
            raw == OffsetDateTime::class.java || raw == ZonedDateTime::class.java -> "timestamp with time zone"
            raw == LocalDate::class.java -> "date"
            raw == LocalTime::class.java -> "time without time zone"
            else -> SCALARS[raw] ?: "jsonb"
        }
    }

    internal fun describe(type: JavaType): String = type.toCanonical()

    /** The element of a collection or an array member, as it is written. */
    internal fun elementOf(type: JavaType): JavaType = serializer.written(type.contentType)

    private companion object {
        /** The column type Weasel gives the .NET twin of each scalar a member is cast to: constants, read only. */
        val SCALARS: Map<Class<*>, String> = java.util.Map.ofEntries(
            java.util.Map.entry(Byte::class.javaPrimitiveType!!, "smallint"),
            java.util.Map.entry(Byte::class.javaObjectType, "smallint"),
            java.util.Map.entry(Short::class.javaPrimitiveType!!, "smallint"),
            java.util.Map.entry(Short::class.javaObjectType, "smallint"),
            java.util.Map.entry(Int::class.javaPrimitiveType!!, "integer"),
            java.util.Map.entry(Int::class.javaObjectType, "integer"),
            java.util.Map.entry(Long::class.javaPrimitiveType!!, "bigint"),
            java.util.Map.entry(Long::class.javaObjectType, "bigint"),
            java.util.Map.entry(Float::class.javaPrimitiveType!!, "real"),
            java.util.Map.entry(Float::class.javaObjectType, "real"),
            java.util.Map.entry(Double::class.javaPrimitiveType!!, "double precision"),
            java.util.Map.entry(Double::class.javaObjectType, "double precision"),
            java.util.Map.entry(BigDecimal::class.java, "decimal"),
            // measured against Marten 10.7.0: a BigInteger is cast as decimal, and a char as text
            java.util.Map.entry(BigInteger::class.java, "decimal"),
            java.util.Map.entry(Char::class.javaPrimitiveType!!, "text"),
            java.util.Map.entry(Char::class.javaObjectType, "text"),
            java.util.Map.entry(UUID::class.java, "uuid"),
            java.util.Map.entry(Duration::class.java, "interval"),
        )

        val BOXES: Set<Class<*>> = java.util.Set.of(
            Boolean::class.javaObjectType, Byte::class.javaObjectType, Short::class.javaObjectType, Int::class.javaObjectType,
            Long::class.javaObjectType, Float::class.javaObjectType, Double::class.javaObjectType, Char::class.javaObjectType,
        )
    }
}
