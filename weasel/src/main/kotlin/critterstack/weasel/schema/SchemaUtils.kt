package critterstack.weasel.schema

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier

/**
 * The name handling of Weasel's `SchemaUtils` / `PostgresqlIdentifierRules` / `QualifiedNameParser` that the schema
 * model needs: recognising a name the caller already delimited, stripping those delimiters on the way into the model
 * (weasel#499: the model holds what the catalog reports), and splitting a qualified name on the dots that really
 * separate identifiers (weasel#501).
 *
 * Quoting itself is [Identifier]'s, and follows `quote_ident` exactly; nothing here writes SQL.
 */
object SchemaUtils {
    /**
     * Whether [name] is a delimited identifier: `"…"` end to end, every interior `"` doubled. A name that merely
     * starts and ends with `"` but carries a loose one inside is NOT delimited, so it is never stripped: stripping it
     * would hand DDL back out of the identifier.
     */
    @JvmStatic
    fun isDelimited(name: String): Boolean {
        if (name.length < 2 || name[0] != '"' || name[name.length - 1] != '"') return false
        return !name.substring(1, name.length - 1).replace("\"\"", "").contains('"')
    }

    /** Weasel's `Unquote`: the raw name inside a delimited identifier, undoubling `""`; any other name as it is. */
    @JvmStatic
    fun unquote(name: String): String =
        if (isDelimited(name)) name.substring(1, name.length - 1).replace("\"\"", "\"") else name

    /**
     * Weasel's `SplitQualifiedName`: the parts of a qualified name, split on the dots outside a delimited identifier,
     * delimiters kept as written.
     */
    @JvmStatic
    fun splitQualifiedName(qualifiedName: String): List<String> {
        if (qualifiedName.isEmpty()) return listOf(qualifiedName)
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var delimited = false
        var i = 0
        while (i < qualifiedName.length) {
            val c = qualifiedName[i]
            if (delimited) {
                if (c == '"') {
                    if (i + 1 < qualifiedName.length && qualifiedName[i + 1] == '"') {
                        current.append(c).append(c)
                        i += 2
                        continue
                    }
                    delimited = false
                }
                current.append(c)
            } else if (c == '"') {
                delimited = true
                current.append(c)
            } else if (c == '.') {
                parts += current.toString()
                current.setLength(0)
            } else {
                current.append(c)
            }
            i++
        }
        parts += current.toString()
        return parts
    }

    /**
     * Weasel's `PostgresqlProvider.Parse`: `schema.name`, or a bare `name` in [defaultSchema]. Split on the dots that
     * separate identifiers, and each part unquoted, so `"RoundTripMixed".things` is held as `RoundTripMixed` /
     * `things`, the spelling the catalog reports.
     */
    @JvmStatic
    @JvmOverloads
    fun parseObjectName(qualifiedName: String, defaultSchema: String = "public"): DbObjectName {
        val parts = splitQualifiedName(qualifiedName)
        return when (parts.size) {
            1 -> objectName(defaultSchema, parts[0])
            2 -> objectName(parts[0], parts[1])
            else -> throw IllegalArgumentException(
                "'${qualifiedName.replace("'", "''")}' is not a valid qualified name: expected schema.name or name")
        }
    }

    /** A [DbObjectName] from two parts, each unquoted if the caller delimited it: Weasel's `Parse(schema, name)`. */
    @JvmStatic
    fun objectName(schema: String, name: String): DbObjectName = DbObjectName(unquote(schema), unquote(name))

    /**
     * Drop [schemaName] (cascade) on a connection from [dataSource], retrying up to three attempts when the server
     * terminated the session (57P01 admin_shutdown): Weasel's `SchemaUtils.DropSchema`.
     */
    @JvmStatic
    fun dropSchema(dataSource: javax.sql.DataSource, schemaName: String) = dropSchema(dataSource, schemaName) { source, schema ->
        try {
            source.connection.use { SchemaObjects.dropSchema(it, schema) }
            true
        } catch (e: java.sql.SQLException) {
            if (e.sqlState == "57P01") false else throw e
        }
    }

    /** The retry of [dropSchema], with the attempt supplied; an attempt answers whether it dropped the schema. */
    internal fun <S> dropSchema(source: S, schemaName: String, attempt: (S, String) -> Boolean) {
        val maxAttempts = 3
        for (attemptCount in 1..maxAttempts) {
            if (attempt(source, schemaName)) return
            if (attemptCount == maxAttempts) break
            Thread.sleep(attemptCount * 50L)
        }
        throw IllegalStateException("Unable to drop schema: $schemaName") // sql-gate: an exception message, Weasel's exact text
    }

    /** [name] with any delimiters the caller put on its parts stripped: what `PostgresqlObjectName.From` does. */
    @JvmStatic
    fun normalize(name: DbObjectName): DbObjectName {
        val schema = name.schema.value
        val objectName = name.name.value
        return if (isDelimited(schema) || isDelimited(objectName)) objectName(schema, objectName) else name
    }
}

/** Weasel's `DbObjectName.ToTempCopyTable`: the same name with `_temp` appended, in the same schema. */
fun DbObjectName.toTempCopyTable(): DbObjectName = DbObjectName(schema, Identifier.of(name.value + "_temp"))

/**
 * Weasel's `PostgresqlIdentifier`: keep a generated identifier within NAMEDATALEN by truncating it and appending a
 * deterministic hash suffix, so two long names that share a prefix do not collide the way PostgreSQL's own
 * truncation would make them. Marten names its event tag foreign keys with it, so the algorithm (FNV-1a over UTF-16
 * code units, the low 16 bits as four hex digits, lengths in characters) is Weasel's exactly.
 */
object PostgresqlIdentifier {
    /** PostgreSQL's default NAMEDATALEN - 1. */
    const val DEFAULT_MAX_LENGTH: Int = 63

    @JvmStatic
    @JvmOverloads
    fun shorten(name: String, maxLength: Int = DEFAULT_MAX_LENGTH): String {
        if (name.length <= maxLength) return name
        return name.substring(0, maxLength - 5) + "_" + shortHash(name)
    }

    private fun shortHash(value: String): String {
        var hash = 2166136261u
        for (c in value) {
            hash = hash xor c.code.toUInt()
            hash *= 16777619u
        }
        return (hash and 0xFFFFu).toString(16).padStart(4, '0')
    }
}
