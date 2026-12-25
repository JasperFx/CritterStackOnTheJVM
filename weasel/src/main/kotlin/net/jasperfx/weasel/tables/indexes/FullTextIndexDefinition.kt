package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import java.util.Locale

/**
 * A gin index over a `tsvector`: Weasel's `FullTextIndexDefinition`. By default the vector is
 * `to_tsvector('<regConfig>', <documentConfig>)`; [tsVectorExpression] indexes an expression that already is a
 * `tsvector` instead (per-member `setweight` weighting, weasel#541).
 *
 * [regConfig] is a value and is written as an escaped literal: Weasel spliced it between quotes, the injection class
 * issue #1 closes. [documentConfig] and [tsVectorExpression] are SQL the developer writes.
 *
 * The name, unless given, derives from the table: `<table>_idx_fts`, or `<table>_<regConfig>_idx_fts` for a
 * configuration other than [DEFAULT_REG_CONFIG]; a given name is lower-cased and takes [indexPrefix] unless it
 * already starts with it.
 */
open class FullTextIndexDefinition @JvmOverloads constructor(
    val parent: DbObjectName,
    documentConfig: String,
    regConfig: String? = null,
    private val indexName: String? = null,
    private val indexPrefix: String? = null,
) : IndexDefinition() {
    init {
        method = IndexMethod.GIN
    }

    /** The text search configuration, `english` unless set. */
    var regConfig: String = regConfig ?: DEFAULT_REG_CONFIG

    /** The text to convert (SQL): a column, or an expression such as `(data ->> 'Name')`. */
    var documentConfig: String = documentConfig

    /**
     * An expression that is already a `tsvector`. When set it wins outright: [documentConfig] and [regConfig] take no
     * part in the DDL. Blank is unset; the value is trimmed.
     */
    var tsVectorExpression: String? = null
        set(value) { field = if (value.isNullOrBlank()) null else value.trim() }

    /**
     * The `tsvector` expression the index is built over, whichever way it was configured. The DDL is generated from it
     * and nothing else, so a query-side filter should read it from here too (Marten's `FullTextWhereFragment` does).
     */
    val indexedTsVector: String
        get() {
            val expression = tsVectorExpression
            return if (expression == null) {
                SqlText().append("to_tsvector(").appendEscapedLiteral(regConfig).append(",").appendFragment(documentConfig.trim()).append(")").toString()
            } else {
                parenthesize(expression)
            }
        }

    /** Give the index this name in place of the derived one, as it is written: Weasel's `Name = …`. Returns this index. */
    fun named(name: String): FullTextIndexDefinition {
        this.name = Identifier.of(unquote(name))
        return this
    }

    /** Always the one [indexedTsVector]; setting it does nothing. */
    override var columns: List<String>
        get() = listOf(indexedTsVector)
        set(@Suppress("UNUSED_PARAMETER") value) {}

    override fun deriveIndexName(): String {
        val lowerValue = indexName?.lowercase(Locale.ROOT)
        if (!lowerValue.isNullOrEmpty()) {
            return if (!indexPrefix.isNullOrEmpty() && !lowerValue.startsWith(indexPrefix)) indexPrefix + lowerValue else lowerValue
        }
        val table = parent.name.value
        return if (regConfig != DEFAULT_REG_CONFIG) table + "_" + regConfig + "_idx_fts" else table + "_idx_fts"
    }

    companion object {
        const val DEFAULT_REG_CONFIG: String = "english"
        const val DATA_DOCUMENT_CONFIG: String = "data"

        /**
         * An index over an expression that is already a `tsvector`, for example
         * `setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A') || setweight(…, 'B')`.
         * A factory rather than a constructor overload, which would be ambiguous with the constructor's optional
         * strings.
         */
        @JvmStatic
        @JvmOverloads
        fun forTsVector(parent: DbObjectName, tsVectorExpression: String, indexName: String? = null, indexPrefix: String? = null): FullTextIndexDefinition {
            require(tsVectorExpression.isNotBlank()) {
                "A tsvector expression is required. To index text for Weasel to convert, use the constructor and documentConfig instead."
            }
            return FullTextIndexDefinition(parent, DATA_DOCUMENT_CONFIG, indexName = indexName, indexPrefix = indexPrefix)
                .also { it.tsVectorExpression = tsVectorExpression }
        }

        /**
         * Wrap the expression unless it already carries its own outermost pair. Not cosmetic: an index expression
         * built with an operator (`a || b`) needs parentheses of its own inside `USING gin (…)`.
         */
        private fun parenthesize(expression: String): String {
            if (expression.startsWith('(') && expression.endsWith(')')) {
                // The leading '(' must be the one the trailing ')' closes, or it is "(a) || (b)": balanced, not wrapped
                var depth = 0
                for (i in expression.indices) {
                    when (expression[i]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) {
                                if (i == expression.length - 1) return expression
                                break
                            }
                        }
                    }
                }
            }
            return SqlText().append("(").appendFragment(expression).append(")").toString()
        }
    }
}
