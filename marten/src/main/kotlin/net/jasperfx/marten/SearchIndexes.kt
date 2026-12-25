package net.jasperfx.marten

import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import java.util.Locale

/** The label `setweight` gives a member of a weighted full-text index: Marten's `TextSearchWeight`. `A` ranks highest. */
enum class TextSearchWeight { A, B, C, D }

/**
 * The members of a weighted full-text index and their weights, handed to the callback of
 * [DocumentMapping.Builder.weightedFullTextIndex]: Marten's `WeightedFullTextIndexExpression<T>`. A member is a path
 * of declared names, as everywhere on the mapping.
 */
class WeightedFullTextIndexExpression internal constructor() {
    internal val members: MutableList<Pair<String, TextSearchWeight>> = ArrayList()

    /** [memberPath] at weight `D`, the lowest: Marten's default. */
    fun weighted(memberPath: String): WeightedFullTextIndexExpression = weighted(memberPath, TextSearchWeight.D)

    /** [memberPath] at [weight]. */
    fun weighted(memberPath: String, weight: TextSearchWeight): WeightedFullTextIndexExpression {
        require(memberPath.isNotBlank()) { "A weighted member needs a member path" }
        members.add(memberPath to weight)
        return this
    }
}

/**
 * An index for searching a text member by its trigrams: Marten's `NgramIndex` (#42), which
 * [DocumentMapping.Builder.ngramIndex] makes. It is a GIN index over `<schema>.mt_grams_vector(<member>, <unaccent>)`,
 * the function the store has had since #32; the second argument is the store's `useNGramSearchWithUnaccent`.
 *
 * The name, unless one is set ([named]), is `<table>_idx_ngram_<member>`, the member being its stored names in lower
 * case, joined with nothing between them: `mt_doc_user_idx_ngram_username`, `mt_doc_user_idx_ngram_addresscity`.
 * Marten derives it from the indexed expression by removing `data`, the arrows, the quotes and the spaces, and so does
 * this class, letter for letter: a member whose name holds `data` loses those letters (`metadata` is `meta`).
 *
 * **[dataConfig] is SQL**: it is written into the index definition as it is, so it is text the application writes in
 * its configuration, never a value that came from a document or a request. So are [predicate], [mask] and
 * [collation], as on every index.
 */
class NgramIndex internal constructor(
    private val tableName: String,
    private val schema: Identifier,
    private val useUnaccent: Boolean,
    dataConfig: String?,
) : IndexDefinition() {
    init {
        method = IndexMethod.GIN
    }

    /**
     * What is indexed, as SQL over the table's columns: the member's locator (`data ->> 'name'`), or `data` when the
     * index was declared with no member, as in Marten. Setting it also changes the derived name.
     */
    var dataConfig: String = dataConfig ?: DEFAULT_DATA_CONFIG

    /** Give the index this name in place of the derived one. Returns this index. */
    fun named(name: String): NgramIndex {
        this.name = Identifier.of(unquote(name))
        return this
    }

    /** The one expression indexed, worked out from the settings as they are now. Setting it changes nothing, as in Marten. */
    override var columns: List<String>
        get() {
            val sql = SqlText().appendIdentifier(schema).append(".mt_grams_vector(").appendFragment(dataConfig)
            if (useUnaccent) sql.append(",TRUE)") else sql.append(",FALSE)")
            return listOf(sql.toString())
        }
        set(@Suppress("UNUSED_PARAMETER") value) {}

    override fun deriveIndexName(): String {
        var field = dataConfig.lowercase(Locale.ROOT).split(" as ")[0]
        for (removed in REMOVED_FROM_THE_NAME) field = field.replace(removed, "")
        return tableName + "_idx_ngram_" + field
    }

    override fun toString(): String = "NgramIndex over $dataConfig"

    companion object {
        /** Marten's `NgramIndex.DefaultDataConfig`. */
        const val DEFAULT_DATA_CONFIG: String = "data"

        /** What Marten's `deriveIndexName` takes out of the lower-cased expression, in its order. */
        private val REMOVED_FROM_THE_NAME = listOf("cast(", "data", " ", "'", "->>", "->")
    }
}

/**
 * Two full-text indexes of one name over different expressions on one document type: Marten's
 * `AmbiguousFullTextIndexException`. A full-text index is named after the table (and the text search configuration,
 * when it is not `english`), never after its members, so two declarations over different members collide. Give one
 * of them a name, or put the members into one index.
 */
class AmbiguousFullTextIndexException(message: String) : RuntimeException(message)

/**
 * The name of a PostgreSQL text search configuration, as Marten's `RegConfigValidation` takes it: a plain identifier,
 * optionally qualified by a schema, each part at most 63 characters.
 */
internal object RegConfigValidation {
    private val PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,62}(\\.[a-zA-Z_][a-zA-Z0-9_]{0,62})?$")

    fun validate(regConfig: String) {
        require(PATTERN.matches(regConfig)) {
            "Invalid PostgreSQL text-search configuration name '$regConfig'. regConfig must be a simple PostgreSQL identifier " + // sql-gate: an exception's message, not SQL
                "(optionally schema-qualified), matching ^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)?$."
        }
    }
}
