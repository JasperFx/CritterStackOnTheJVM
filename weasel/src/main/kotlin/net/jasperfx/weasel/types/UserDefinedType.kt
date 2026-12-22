package net.jasperfx.weasel.types

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.DropAndCreateDelta
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlLiterals
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.readBack
import net.jasperfx.weasel.schema.IntrospectionResults
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaObjectDelta
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.schema.SchemaUtils
import java.sql.Connection

/** What a [UserDefinedType] is. */
enum class UserDefinedTypeKind { ENUM, DOMAIN, COMPOSITE }

/**
 * A PostgreSQL user-defined type: an enum, a domain or a composite (weasel#453). Weasel's `UserDefinedType`: one
 * class, since all three are a row in `pg_type` and Weasel does the same with each.
 *
 * - An enum's labels are values, written as escaped literals (`quote_literal`), never spliced.
 * - A domain's base type and check, and a composite's field types, are SQL the developer writes.
 * - A composite's field names are names, quoted like `quote_ident`.
 *
 * **A changed type is INVALID**, as in Weasel: reordering an enum's labels or changing a composite's fields is no
 * `ALTER`, and a type in use cannot be dropped, so a human decides. The drop has no `CASCADE`, so a type with
 * dependents refuses to go rather than taking its columns. The comparison ignores whitespace, case, double quotes
 * and parentheses, and maps PostgreSQL's spellings `character varying`, `timestamp with[out] time zone` to the short
 * ones first.
 */
class UserDefinedType private constructor(
    identifier: DbObjectName,
    val kind: UserDefinedTypeKind,
    private val labels: List<String>,
    private val baseType: String?,
    private val constraint: String?,
    private val fields: List<Pair<String, String>>,
) : SchemaObject {
    override val identifier: DbObjectName = SchemaUtils.normalize(identifier)

    /**
     * The type's contents as the catalog query renders them: the label list (`'a', 'b'`), the base type and check,
     * or the field list. Compared, never written as SQL.
     */
    val definition: String = when (kind) {
        UserDefinedTypeKind.ENUM -> labels.joinToString(", ") { SqlLiterals.quoteLiteral(it) }
        UserDefinedTypeKind.DOMAIN -> domainDefinition(baseType!!, constraint)
        UserDefinedTypeKind.COMPOSITE -> fields.joinToString(", ") { Identifier.quote(it.first) + " " + it.second }
    }

    init {
        if (kind == UserDefinedTypeKind.COMPOSITE) fields.forEach { Identifier.of(it.first) }
    }

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        when (kind) {
            UserDefinedTypeKind.ENUM -> {
                writer.append("CREATE TYPE ").appendIdentifier(identifier).append(" AS ENUM (")
                labels.forEachIndexed { i, label -> if (i > 0) writer.append(", "); writer.appendEscapedLiteral(label) }
                writer.append(");")
            }
            UserDefinedTypeKind.DOMAIN -> {
                writer.append("CREATE DOMAIN ").appendIdentifier(identifier).append(" AS ").appendFragment(baseType!!)
                if (!constraint.isNullOrEmpty()) writer.append(" CHECK (").appendFragment(constraint).append(")")
                writer.append(";")
            }
            UserDefinedTypeKind.COMPOSITE -> {
                writer.append("CREATE TYPE ").appendIdentifier(identifier).append(" AS (")
                fields.forEachIndexed { i, (name, type) ->
                    if (i > 0) writer.append(", ")
                    writer.appendIdentifier(Identifier.of(name)).append(" ").appendFragment(type)
                }
                writer.append(");")
            }
        }
        writer.appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        if (kind == UserDefinedTypeKind.DOMAIN) writer.append("DROP DOMAIN IF EXISTS ") else writer.append("DROP TYPE IF EXISTS ")
        writer.appendIdentifier(identifier).append(";").appendLine()
    }

    /** One query for all three kinds, Weasel's: the labels, the base type and check, or the fields. */
    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("SELECT CASE WHEN t.typtype = 'e' THEN (")
            .append("SELECT string_agg(quote_literal(e.enumlabel), ', ' ORDER BY e.enumsortorder) FROM pg_enum e WHERE e.enumtypid = t.oid) ")
            .append("WHEN t.typtype = 'd' THEN format_type(t.typbasetype, t.typtypmod) || ")
            .append("COALESCE((SELECT ' ' || pg_get_constraintdef(c.oid) FROM pg_constraint c WHERE c.contypid = t.oid LIMIT 1), '') ")
            .append("ELSE (SELECT string_agg(quote_ident(a.attname) || ' ' || format_type(a.atttypid, a.atttypmod), ', ' ORDER BY a.attnum) ")
            .append("FROM pg_attribute a WHERE a.attrelid = t.typrelid AND a.attnum > 0 AND NOT a.attisdropped) END ")
            .append("FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace WHERE t.typname = ")
            .appendParameter(identifier.name.value)
            .append(" AND n.nspname = ").appendParameter(identifier.schema.value)
            .append(" AND t.typtype IN ('e', 'd', 'c')")
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val existing = readDefinition(results) ?: return DropAndCreateDelta(this, SchemaPatchDifference.CREATE)
        return if (normalize(existing) == normalize(definition)) DropAndCreateDelta(this, SchemaPatchDifference.NONE)
        else DropAndCreateDelta(
            this, SchemaPatchDifference.INVALID,
            "the database holds ${kind.name.lowercase()} type ${identifier.qualifiedName} as ($existing), not ($definition); " +
                "changing a type in place is not supported, so drop or migrate it by hand",
        )
    }

    /** The definition the database holds, or null: Weasel's `FetchExistingDefinitionAsync`. */
    fun fetchExistingDefinition(conn: Connection): String? = readBack(conn, this) { readDefinition(it) }

    fun existsInDatabase(conn: Connection): Boolean = fetchExistingDefinition(conn) != null

    override fun toString(): String = "UserDefinedType ($kind): " + identifier.sql

    companion object {
        /** An enum over [labels], in order. Marten generates these. */
        @JvmStatic
        fun enumType(name: String, vararg labels: String): UserDefinedType =
            UserDefinedType(SchemaUtils.parseObjectName(name), UserDefinedTypeKind.ENUM, labels.toList(), null, null, emptyList())

        /** A domain: [baseType] and an optional check [constraint] (`VALUE > 0`). */
        @JvmStatic
        @JvmOverloads
        fun domain(name: String, baseType: String, constraint: String? = null): UserDefinedType =
            UserDefinedType(SchemaUtils.parseObjectName(name), UserDefinedTypeKind.DOMAIN, emptyList(), baseType, constraint, emptyList())

        /** A composite of named [fields], `name to type`, in order. */
        @JvmStatic
        fun composite(name: String, vararg fields: Pair<String, String>): UserDefinedType =
            UserDefinedType(SchemaUtils.parseObjectName(name), UserDefinedTypeKind.COMPOSITE, emptyList(), null, null, fields.toList())

        /** A composite of named [fields] (name to type), in the map's order. For Java. */
        @JvmStatic
        fun composite(name: String, fields: Map<String, String>): UserDefinedType =
            UserDefinedType(SchemaUtils.parseObjectName(name), UserDefinedTypeKind.COMPOSITE, emptyList(), null, null, fields.toList())

        /** `base CHECK (constraint)`: comparison text, never written as SQL. */
        private fun domainDefinition(baseType: String, constraint: String?): String {
            if (constraint.isNullOrEmpty()) return baseType
            val text = StringBuilder()
            text.append(baseType).append(" CHECK (").append(constraint).append(")") // sql-gate: comparison text for the delta, never executed
            return text.toString()
        }

        private val typeNames = Regex("character varying|timestamp without time zone|timestamp with time zone|double precision", RegexOption.IGNORE_CASE)

        /** Weasel's `Normalize`, for comparison only. */
        @JvmStatic
        fun normalize(definition: String): String =
            typeNames.replace(definition) { synonym(it.value.lowercase()) }
                .replace(" ", "").replace("\"", "").replace("\r", "").replace("\n", "")
                .replace("(", "").replace(")", "")
                .trim().uppercase()

        /** The synonyms of Weasel's `PostgresqlProvider.ConvertSynonyms` for the four spellings above. */
        private fun synonym(type: String): String = when (type) {
            "character varying" -> "varchar"
            "timestamp without time zone" -> "timestamp"
            "timestamp with time zone" -> "timestamptz"
            else -> type
        }

        private fun readDefinition(results: IntrospectionResults): String? =
            results.next().use { rs -> if (rs.next()) rs.getString(1)?.takeIf { it.isNotEmpty() } else null }
    }
}
