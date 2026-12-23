package net.jasperfx.weasel

import java.nio.charset.StandardCharsets

/**
 * A PostgreSQL identifier (schema, table, column, sequence, index, function, partition name: anything derived from a
 * tenant id included), validated and quoted the way PostgreSQL's `quote_ident` / `format('%I')` does. This is the
 * only way to put a name into SQL; see issue #1.
 *
 * - [value] is the name as PostgreSQL stores it in the catalog.
 * - [sql] is the form to write into SQL: unquoted when `quote_ident` would leave it unquoted (lower-case letters,
 *   digits and `_`, not starting with a digit, and not a reserved, column-name or type/function-name keyword), and
 *   otherwise double-quoted with every embedded `"` doubled.
 *
 * Validation refuses what PostgreSQL cannot store faithfully: an empty name, a NUL, and a name longer than 63 bytes in
 * UTF-8, which PostgreSQL would silently truncate (so two long names could collide).
 *
 * Every value is untrusted, including one read back from the database (a stored tenant id, a stream key): the
 * second-order injection Marten shipped came from a stored value.
 */
class Identifier private constructor(@JvmField val value: String, @JvmField val sql: String) {

    override fun equals(other: Any?): Boolean = other is Identifier && other.value == value
    override fun hashCode(): Int = value.hashCode()

    /** The quoted SQL form. */
    override fun toString(): String = sql

    companion object {
        /** PostgreSQL's NAMEDATALEN - 1. */
        const val MAX_BYTES: Int = 63

        /** Validate [value] and quote it like `quote_ident`. */
        @JvmStatic
        fun of(value: String): Identifier {
            require(value.isNotEmpty()) { "An identifier cannot be empty" }
            require(value.indexOf('\u0000') < 0) { "An identifier cannot contain a NUL character" }
            val bytes = value.toByteArray(StandardCharsets.UTF_8).size
            require(bytes <= MAX_BYTES) {
                "The identifier '${value.replace("'", "''")}' is $bytes bytes; PostgreSQL would truncate it to $MAX_BYTES"
            }
            return Identifier(value, quote(value))
        }

        /**
         * For a generated name (primary key, foreign key, index): clipped to [MAX_BYTES] UTF-8 bytes on a character
         * boundary, exactly as PostgreSQL truncates an over-long identifier, so the name is the one the catalog
         * will hold (and the one Marten's DDL ends up with). Never use it for a name a user chose.
         */
        @JvmStatic
        fun ofTruncated(value: String): Identifier {
            var bytes = 0
            var end = 0
            while (end < value.length) {
                val cp = value.codePointAt(end)
                val size = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
                if (bytes + size > MAX_BYTES) break
                bytes += size
                end += Character.charCount(cp)
            }
            return of(value.substring(0, end))
        }

        /** As `quote_ident(value)`, without validation. Prefer [of]. */
        @JvmStatic
        fun quote(value: String): String {
            if (isSafe(value)) return value
            val sb = StringBuilder(value.length + 2).append('"')
            for (c in value) {
                if (c == '"') sb.append('"')
                sb.append(c)
            }
            return sb.append('"').toString()
        }

        private fun isSafe(value: String): Boolean {
            if (value.isEmpty()) return false
            val first = value[0]
            if (!(first in 'a'..'z' || first == '_')) return false
            for (c in value) if (!(c in 'a'..'z' || c in '0'..'9' || c == '_')) return false
            return value !in KEYWORDS_NEEDING_QUOTES
        }

        /**
         * Keywords `quote_ident` quotes: every keyword whose category is not unreserved, from PostgreSQL 18's
         * `pg_get_keywords()`. PostgreSQL 15's list is a strict subset (18 adds the `json_*` functions, `merge_action`
         * and `system_user`), so on 15 those 13 are quoted where its own `quote_ident` would not; a quoted lower-case
         * name resolves to the same object.
         */
        @JvmField
        val KEYWORDS_NEEDING_QUOTES: Set<String> = hashSetOf(
            "all", "analyse", "analyze", "and", "any", "array", "as", "asc", "asymmetric", "authorization",
            "between", "bigint", "binary", "bit", "boolean", "both", "case", "cast", "char", "character",
            "check", "coalesce", "collate", "collation", "column", "concurrently", "constraint", "create", "cross", "current_catalog",
            "current_date", "current_role", "current_schema", "current_time", "current_timestamp", "current_user", "dec", "decimal", "default", "deferrable",
            "desc", "distinct", "do", "else", "end", "except", "exists", "extract", "false", "fetch",
            "float", "for", "foreign", "freeze", "from", "full", "grant", "greatest", "group", "grouping",
            "having", "ilike", "in", "initially", "inner", "inout", "int", "integer", "intersect", "interval",
            "into", "is", "isnull", "join", "json", "json_array", "json_arrayagg", "json_exists", "json_object", "json_objectagg",
            "json_query", "json_scalar", "json_serialize", "json_table", "json_value", "lateral", "leading", "least", "left", "like",
            "limit", "localtime", "localtimestamp", "merge_action", "national", "natural", "nchar", "none", "normalize", "not",
            "notnull", "null", "nullif", "numeric", "offset", "on", "only", "or", "order", "out",
            "outer", "overlaps", "overlay", "placing", "position", "precision", "primary", "real", "references", "returning",
            "right", "row", "select", "session_user", "setof", "similar", "smallint", "some", "substring", "symmetric",
            "system_user", "table", "tablesample", "then", "time", "timestamp", "to", "trailing", "treat", "trim",
            "true", "union", "unique", "user", "using", "values", "varchar", "variadic", "verbose", "when",
            "where", "window", "with", "xmlattributes", "xmlconcat", "xmlelement", "xmlexists", "xmlforest", "xmlnamespaces", "xmlparse",
            "xmlpi", "xmlroot", "xmlserialize", "xmltable",
        )
    }
}

/**
 * A schema-qualified name: Weasel's `DbObjectName`. [qualifiedName] is the raw `schema.name` Weasel and Marten use
 * for display and lookup; [sql] is the quoted form to write into SQL.
 */
class DbObjectName(@JvmField val schema: Identifier, @JvmField val name: Identifier) {
    constructor(schema: String, name: String) : this(Identifier.of(schema), Identifier.of(name))

    companion object {
        /**
         * Weasel's `DbObjectName.Parse`: `schema.name`, or a bare `name` in [defaultSchema]. The text is split at the
         * first `.`; a name containing a dot needs the two-part constructor. No unquoting: the parts are raw names.
         */
        @JvmStatic
        @JvmOverloads
        fun parse(qualifiedName: String, defaultSchema: String = "public"): DbObjectName {
            val dot = qualifiedName.indexOf('.')
            return if (dot < 0) DbObjectName(defaultSchema, qualifiedName)
            else DbObjectName(qualifiedName.substring(0, dot), qualifiedName.substring(dot + 1))
        }
    }

    /** The same name in another schema. */
    fun inSchema(schema: String): DbObjectName = DbObjectName(Identifier.of(schema), name)

    /** `schema.name`, unquoted, as Weasel's `QualifiedName`. */
    val qualifiedName: String get() = schema.value + "." + name.value

    /**
     * The quoted form for SQL. Built once: operations append it for every command, and building it there cost a
     * `byte[]` per name per command (88 B/op over the raw-JDBC floor for two names, measured in #33).
     */
    @JvmField val sql: String = schema.sql + "." + name.sql

    override fun equals(other: Any?): Boolean = other is DbObjectName && other.schema == schema && other.name == name
    override fun hashCode(): Int = 31 * schema.hashCode() + name.hashCode()
    override fun toString(): String = sql
}

/** Literals, for the rare place a value cannot be a bound parameter (for example plan-time partition pruning). */
object SqlLiterals {
    /**
     * As PostgreSQL's `quote_literal`: `'` doubled; if the value contains a backslash, every backslash doubled and the
     * literal written as an `E'…'` string, so the result is the same whatever `standard_conforming_strings` is.
     * A NUL cannot be stored in a PostgreSQL text value and is refused.
     */
    @JvmStatic
    fun quoteLiteral(value: String): String {
        require(value.indexOf('\u0000') < 0) { "A text literal cannot contain a NUL character" }
        val escapeBackslashes = value.indexOf('\\') >= 0
        val sb = StringBuilder(value.length + 3)
        if (escapeBackslashes) sb.append('E')
        sb.append('\'')
        for (c in value) {
            if (c == '\'') sb.append('\'')
            if (escapeBackslashes && c == '\\') sb.append('\\')
            sb.append(c)
        }
        return sb.append('\'').toString()
    }
}
