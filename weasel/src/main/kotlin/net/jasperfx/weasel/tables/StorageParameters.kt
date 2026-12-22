package net.jasperfx.weasel.tables

import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import java.math.BigDecimal

/**
 * A table's storage parameters, `CREATE TABLE … WITH (name = value, …)`: the port of Weasel's
 * `Table.StorageParameters` (`Table.StorageParameters.cs`), keyed by the lower-case PostgreSQL reloption name, in
 * declaration order. Prefer the names on [StorageParameterNames] and the fluent methods on [Table]
 * (`withFillFactor`, `withAutovacuum`, …).
 *
 * Keys are case-sensitive, as Weasel's `OrderedDictionary` is, but every name is lower-cased when written, so two
 * spellings of one parameter are refused rather than rendered as a duplicated setting PostgreSQL rejects (22023).
 * `toast.*` parameters live on the TOAST relation and are refused.
 *
 * SQL safety (issue #1): a name must be a plain lower-case word (`[a-z_][a-z0-9_]*`) and is written as an
 * [Identifier]. A value is rendered by its type: an integer as a number, a boolean as `True` / `False` (Weasel's
 * rendering), a decimal as a plain number. A string that is a plain number or a plain word is written bare, as Weasel
 * writes it; anything else is written as an escaped literal (`'…'`, which PostgreSQL accepts for every reloption), so
 * no value can leave its place in the list. Weasel wrote a bare token for anything matching `[A-Za-z0-9_.+-]+`,
 * which lets `1--` comment out the rest of the line.
 */
open class StorageParameters : Iterable<Map.Entry<String, Any>> {
    private val values = LinkedHashMap<String, Any>()

    /** The value declared under exactly [name] (case-sensitive), or null. */
    operator fun get(name: String): Any? = values[name]

    /** Declare [name] (exactly as given; prefer [StorageParameterNames]). A null value removes it. */
    operator fun set(name: String, value: Any?) {
        if (value == null) values.remove(name) else values[name] = value
    }

    fun remove(name: String): Any? = values.remove(name)

    fun clear() = values.clear()

    val count: Int get() = values.size

    fun isEmpty(): Boolean = values.isEmpty()

    val names: Set<String> get() = values.keys

    override fun iterator(): Iterator<Map.Entry<String, Any>> = values.entries.iterator()

    /**
     * The declared parameters, validated: Weasel's `DeclaredStorageParameters`. [owner] names the table in the
     * messages.
     */
    fun declared(owner: String): List<Pair<String, Any>> {
        val list = ArrayList<Pair<String, Any>>()
        for ((key, value) in values) {
            val name = key.trim().lowercase()
            if (name.startsWith("toast.")) {
                throw IllegalStateException(
                    "Table $owner declares the storage parameter $name. toast.* storage parameters are not supported because they live on the TOAST relation, not on the table.")
            }
            if (!PARAMETER_NAME.matches(name)) {
                throw IllegalStateException("Table $owner declares an invalid storage parameter name $name.")
            }
            if (value is String && value.isBlank()) {
                throw IllegalStateException("Table $owner declares the storage parameter $name without a value.")
            }
            if (list.any { it.first == name }) {
                throw IllegalStateException(
                    "Table $owner declares the storage parameter $name more than once. StorageParameters keys are case sensitive but are normalized to lower case when written, so two spellings collapse into one duplicated setting that PostgreSQL rejects. Use the names on StorageParameterNames.")
            }
            list += name to value
        }
        return list
    }

    /** ` WITH (name = value, …)` for a CREATE TABLE, or nothing when none are declared. */
    fun writeClause(writer: SqlText, owner: String) {
        if (values.isEmpty()) return
        writer.append(" WITH (")
        writeList(writer, owner)
        writer.append(")")
    }

    /** `name = value, name = value`: Weasel's `RenderStorageParameters`, also for a partition's WITH or an ALTER … SET. */
    fun writeList(writer: SqlText, owner: String) {
        declared(owner).forEachIndexed { i, (name, value) ->
            if (i > 0) writer.append(", ")
            writer.appendIdentifier(Identifier.of(name)).append(" = ")
            writeValue(writer, value)
        }
    }

    /** ` WITH (name = value, …)`, or empty: Weasel's `StorageParametersClause`. */
    open fun clause(): String = clause("this table")

    /** As [clause], naming [owner] in a validation message. */
    fun clause(owner: String): String = SqlText().also { writeClause(it, owner) }.toString()

    companion object {
        private val PARAMETER_NAME = Regex("^[a-z_][a-z0-9_]*$")
        private val BARE_NUMBER = Regex("^[+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+-]?[0-9]+)?$")
        private val BARE_WORD = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        /** One value: a number, a boolean, a bare token that cannot escape, or an escaped literal. */
        @JvmStatic
        fun writeValue(writer: SqlText, value: Any) {
            when (value) {
                is Boolean -> if (value) writer.append("True") else writer.append("False")
                is Int -> writer.appendNumber(value.toLong())
                is Long -> writer.appendNumber(value)
                is Short -> writer.appendNumber(value.toLong())
                is Byte -> writer.appendNumber(value.toLong())
                is Double, is Float, is BigDecimal -> writeBareToken(writer, decimal(value))
                else -> {
                    val text = value.toString().trim()
                    if (BARE_NUMBER.matches(text) || BARE_WORD.matches(text)) writeBareToken(writer, text)
                    else writer.appendEscapedLiteral(text)
                }
            }
        }

        private fun decimal(value: Any): String {
            val number = when (value) {
                is BigDecimal -> value
                is Double -> { require(value.isFinite()) { "A storage parameter value must be finite, not $value" }; BigDecimal(value.toString()) }
                is Float -> { require(value.isFinite()) { "A storage parameter value must be finite, not $value" }; BigDecimal(value.toString()) }
                else -> throw IllegalArgumentException("Not a decimal: $value")
            }
            return number.stripTrailingZeros().toPlainString()
        }

        /**
         * A declared value as the text PostgreSQL stores in `pg_class.reloptions`, for comparison: a boolean as
         * `true` / `false`, a decimal plain, anything else as its trimmed text.
         */
        @JvmStatic
        fun comparisonText(value: Any): String = when (value) {
            is Boolean -> value.toString()
            is Double, is Float, is BigDecimal -> decimal(value)
            else -> value.toString().trim()
        }

        /**
         * Two values compare equal case-insensitively, or numerically when both are numbers (PostgreSQL stores the
         * text as written, so `0.05` and `0.050` are one setting): Weasel's `StorageValuesEqual`.
         */
        @JvmStatic
        fun storageValuesEqual(expected: String, actual: String): Boolean {
            if (expected.trim().equals(actual.trim(), ignoreCase = true)) return true
            val e = expected.trim().toBigDecimalOrNull() ?: return false
            val a = actual.trim().toBigDecimalOrNull() ?: return false
            return e.compareTo(a) == 0
        }

        /** `pg_class.reloptions` (`name=value` entries) as parameters, names lower-cased: Weasel's `ParseReloptions`. */
        @JvmStatic
        fun parseReloptions(reloptions: List<String>?): StorageParameters {
            val parameters = StorageParameters()
            for (option in reloptions ?: emptyList()) {
                val index = option.indexOf('=')
                if (index <= 0) continue
                parameters[option.substring(0, index).trim().lowercase()] = option.substring(index + 1).trim()
            }
            return parameters
        }

        /** `ALTER TABLE target SET (name = value, …);`: Weasel's `RenderAlterSet`. Names validated as in [declared]. */
        @JvmStatic
        fun writeAlterSet(writer: SqlText, target: net.jasperfx.weasel.DbObjectName, parameters: List<Pair<String, Any>>) {
            writer.append("ALTER TABLE ").appendIdentifier(target).append(" SET (")
            parameters.forEachIndexed { i, (name, value) ->
                check(PARAMETER_NAME.matches(name)) { "Invalid storage parameter name" }
                if (i > 0) writer.append(", ")
                writer.appendIdentifier(Identifier.of(name)).append(" = ")
                writeValue(writer, value)
            }
            writer.append(");").appendLine()
        }

        /** `ALTER TABLE target RESET (name, …);`: Weasel's `RenderAlterReset`. */
        @JvmStatic
        fun writeAlterReset(writer: SqlText, target: net.jasperfx.weasel.DbObjectName, names: List<String>) {
            writer.append("ALTER TABLE ").appendIdentifier(target).append(" RESET (")
            names.forEachIndexed { i, name ->
                check(PARAMETER_NAME.matches(name)) { "Invalid storage parameter name" }
                if (i > 0) writer.append(", ")
                writer.appendIdentifier(Identifier.of(name))
            }
            writer.append(");").appendLine()
        }

        /** A token already matched against [BARE_NUMBER] or [BARE_WORD]: no quote, comment, parenthesis or comma. */
        private fun writeBareToken(writer: SqlText, token: String) {
            check(BARE_NUMBER.matches(token) || BARE_WORD.matches(token)) { "Not a bare storage parameter token" }
            writer.appendFragment(token)
        }
    }
}

/**
 * The PostgreSQL table storage parameter (reloption) names: Weasel's `StorageParameterNames`. Every name is lower
 * case, which keeps two spellings of one parameter from being declared. `toast.*` names are deliberately absent.
 */
object StorageParameterNames {
    /** How full PostgreSQL packs a page on insert, 10-100. */
    const val FILL_FACTOR: String = "fillfactor"

    /** Whether autovacuum and autoanalyze run on this table at all. */
    const val AUTOVACUUM_ENABLED: String = "autovacuum_enabled"

    /** Minimum number of dead tuples before autovacuum runs. */
    const val AUTOVACUUM_VACUUM_THRESHOLD: String = "autovacuum_vacuum_threshold"

    /** Fraction of the table size added to the vacuum threshold. */
    const val AUTOVACUUM_VACUUM_SCALE_FACTOR: String = "autovacuum_vacuum_scale_factor"

    /** Minimum number of inserted tuples before autovacuum runs. PostgreSQL 13+. */
    const val AUTOVACUUM_VACUUM_INSERT_THRESHOLD: String = "autovacuum_vacuum_insert_threshold"

    /** Fraction of the table size added to the insert vacuum threshold. PostgreSQL 13+. */
    const val AUTOVACUUM_VACUUM_INSERT_SCALE_FACTOR: String = "autovacuum_vacuum_insert_scale_factor"

    /** Minimum number of changed tuples before autoanalyze runs. */
    const val AUTOVACUUM_ANALYZE_THRESHOLD: String = "autovacuum_analyze_threshold"

    /** Fraction of the table size added to the analyze threshold. */
    const val AUTOVACUUM_ANALYZE_SCALE_FACTOR: String = "autovacuum_analyze_scale_factor"

    /** Cost delay, in milliseconds, for autovacuum on this table. */
    const val AUTOVACUUM_VACUUM_COST_DELAY: String = "autovacuum_vacuum_cost_delay"

    /** Cost limit for autovacuum on this table. */
    const val AUTOVACUUM_VACUUM_COST_LIMIT: String = "autovacuum_vacuum_cost_limit"

    /** Age at which autovacuum forces a vacuum to freeze tuples. */
    const val AUTOVACUUM_FREEZE_MAX_AGE: String = "autovacuum_freeze_max_age"

    /** Freeze age below which a vacuum will not bother freezing. */
    const val AUTOVACUUM_FREEZE_MIN_AGE: String = "autovacuum_freeze_min_age"

    /** Age at which a vacuum scans the whole table to freeze tuples. */
    const val AUTOVACUUM_FREEZE_TABLE_AGE: String = "autovacuum_freeze_table_age"

    /** Multixact equivalent of [AUTOVACUUM_FREEZE_MAX_AGE]. */
    const val AUTOVACUUM_MULTIXACT_FREEZE_MAX_AGE: String = "autovacuum_multixact_freeze_max_age"

    /** Multixact equivalent of [AUTOVACUUM_FREEZE_MIN_AGE]. */
    const val AUTOVACUUM_MULTIXACT_FREEZE_MIN_AGE: String = "autovacuum_multixact_freeze_min_age"

    /** Multixact equivalent of [AUTOVACUUM_FREEZE_TABLE_AGE]. */
    const val AUTOVACUUM_MULTIXACT_FREEZE_TABLE_AGE: String = "autovacuum_multixact_freeze_table_age"

    /** Milliseconds an autovacuum must exceed before it is logged; 0 logs every one, -1 none. */
    const val LOG_AUTOVACUUM_MIN_DURATION: String = "log_autovacuum_min_duration"

    /** Number of parallel workers a parallel scan of this table may use. */
    const val PARALLEL_WORKERS: String = "parallel_workers"

    /** Whether a vacuum of this table performs index cleanup. */
    const val VACUUM_INDEX_CLEANUP: String = "vacuum_index_cleanup"

    /** Whether a vacuum tries to truncate empty pages off the end of the table. */
    const val VACUUM_TRUNCATE: String = "vacuum_truncate"

    /** Declares the table as an additional catalog table for logical replication decoding. */
    const val USER_CATALOG_TABLE: String = "user_catalog_table"
}
