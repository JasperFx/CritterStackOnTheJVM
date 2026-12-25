package net.jasperfx.marten

import net.jasperfx.events.EventTypeNames
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.storage.StoredMember
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.PostgresqlIdentifier
import net.jasperfx.weasel.tables.IndexDefinition

/** Whether an index speaks for every tenant or for one: Marten's `TenancyScope`. */
enum class TenancyScope {
    /** One index entry space for all tenants: a unique index is unique across them. Marten's `Global`. */
    GLOBAL,

    /** `tenant_id` is part of the index: a unique index is unique within a tenant. Marten's `PerTenant`. */
    PER_TENANT,
}

/** What a unique index is over: Marten's `UniqueIndexType`. */
enum class UniqueIndexType {
    /** The members as they are read out of the stored document: a [ComputedIndex] named `<table>_uidx_<members>`. Marten's `Computed`. */
    COMPUTED,

    /**
     * The members' own columns: each member becomes a duplicated field ([DocumentMapping.Builder.duplicate]) and
     * the index is a [DocumentIndex] over the columns, named `<table>_idx_<columns joined by _>`. Marten's
     * `DuplicatedField`.
     */
    DUPLICATED_FIELD,
}

/**
 * The settings of a duplicated field, handed to the callback of [DocumentMapping.Builder.duplicate]: what Marten's
 * `Duplicate(expression, pgType, dbType, configure, notNull, partOfPrimaryKey)` takes, without `dbType` and
 * `partOfPrimaryKey`, which are not ported.
 */
class DuplicatedFieldOptions internal constructor() {
    internal var pgType: String? = null
    internal var notNull: Boolean = false
    internal var index: java.util.function.Consumer<DocumentIndex>? = null

    /**
     * The column's type, in place of the one the member's type gives: Marten's `pgType`. **This is SQL**, written
     * into the table's definition and into the cast that fills the column from the stored document, so it is text
     * the application writes in its configuration. A list becomes an array column with `varchar[]`, `text[]`,
     * `integer[]` and the like.
     */
    fun pgType(value: String): DuplicatedFieldOptions {
        require(value.isNotBlank()) { "The column type of a duplicated field must not be blank" }
        pgType = value
        return this
    }

    /** The column is `NOT NULL`: Marten's `notNull`. A document whose member is null is then refused by the server. */
    fun notNull(): DuplicatedFieldOptions = notNull(true)

    /** [notNull], or back to a column that takes nulls. */
    fun notNull(value: Boolean): DuplicatedFieldOptions { notNull = value; return this }

    /** Configure the index every duplicated field gets on its column: Marten's `configure` callback. */
    fun index(configure: java.util.function.Consumer<DocumentIndex>): DuplicatedFieldOptions { index = configure; return this }
}

/**
 * An index on columns of a document table: Marten's `DocumentIndex` (#42). The store makes one for
 * [DocumentMapping.Builder.ginIndexJsonData], [DocumentMapping.Builder.ginIndexJsonDataMember],
 * [DocumentMapping.Builder.indexLastModified], [DocumentMapping.Builder.indexCreatedAt],
 * [DocumentMapping.Builder.indexTenantId] and the index of a soft-deleted type's `mt_deleted_at`, and hands it to the
 * callback those methods take.
 *
 * It is weasel's [IndexDefinition], as Marten's is Weasel's: the method, uniqueness, sort order, `INCLUDE` columns,
 * storage parameters and the rest are set on it. **[predicate], [mask] and [collation] are SQL**: they are written
 * into the index definition as they are, so they are text the application writes in its configuration, never a
 * value that came from a document or a request.
 *
 * The name, unless one is set ([named]), is `<table>_idx_<columns joined by _>`, shortened as Marten shortens it when
 * it is over PostgreSQL's 63 characters.
 */
class DocumentIndex internal constructor(private val tableName: String, internal val own: List<String>) : IndexDefinition() {
    /** [TenancyScope.PER_TENANT] adds `tenant_id` after the columns. Global by default. */
    var tenancyScope: TenancyScope = TenancyScope.GLOBAL

    /** The columns, with `tenant_id` last under [TenancyScope.PER_TENANT]. Setting them changes nothing, as in Marten. */
    override var columns: List<String>
        get() = if (tenancyScope == TenancyScope.GLOBAL) own else own + DocumentTables.TENANT_ID
        set(@Suppress("UNUSED_PARAMETER") value) {}

    /** Give the index this name in place of the derived one. Returns this index. */
    fun named(name: String): DocumentIndex {
        this.name = Identifier.of(unquote(name))
        return this
    }

    /** The derived name again, whatever name was given: what Marten's `AddUniqueIndex` does with no index name. */
    internal fun useDerivedName() = resetName()

    override fun deriveIndexName(): String = PostgresqlIdentifier.shorten(tableName + "_idx_" + own.joinToString("_"))

    override fun toString(): String = "DocumentIndex on " + columns.joinToString(", ")
}

/**
 * An index on members of the stored document: Marten's `ComputedIndex` (#42), which [DocumentMapping.Builder.index]
 * and [DocumentMapping.Builder.uniqueIndex] make. Each member is indexed through the expression that reads it out of
 * `data` with its type, the same expression Marten writes for the member's .NET twin, so a .NET store and a JVM
 * store define one index:
 *
 * | Member | Indexed as |
 * |---|---|
 * | a `String` | `(data ->> 'name')`, or `upper(…)` / `lower(…)` by [casing] |
 * | a number, a `UUID`, a `boolean` | `(CAST(data ->> 'number' as integer))`, with the member's column type |
 * | an enum | its integer or its name, by the store's enum storage |
 * | a date or a time | `(<schema>.mt_immutable_timestamp(data ->> 'moment'))` and its three siblings |
 * | a member of a nested object | `(data -> 'address' ->> 'city')` |
 *
 * `docs/marten/INDEXES.md` has the whole table. `tenant_id` leads the columns when the mapping starts its indexes by
 * tenant id ([DocumentMapping.Builder.startIndexesByTenantId]), except in a unique index that is
 * [TenancyScope.GLOBAL]; [TenancyScope.PER_TENANT] adds it last otherwise.
 *
 * The name, unless one is set ([named]), is `<table>_idx_<members>` (`_uidx_` for a unique index): each member's
 * path with its names split at their capitals and joined by `_`, the members following each other with nothing
 * between them. `userId` and `flag` give `mt_doc_target_idx_user_idflag`, which is what Marten derives from `UserId`
 * and `Flag`.
 *
 * It is weasel's [IndexDefinition]. **[predicate], [mask] and [collation] are SQL** the application writes in its
 * configuration.
 */
class ComputedIndex internal constructor(
    private val tableName: String,
    private val members: List<StoredMember>,
    private val startsByTenantId: Boolean,
) : IndexDefinition() {
    /** What [ComputedIndex.casing] does to an indexed `String`: Marten's `ComputedIndex.Casings`. */
    enum class Casings {
        /** The value as stored. */
        DEFAULT,

        /** `upper(…)`. */
        UPPER,

        /** `lower(…)`. */
        LOWER,
    }

    /** Index a `String` member in upper or lower case. A member of another type is indexed as it is. */
    var casing: Casings = Casings.DEFAULT

    /** [TenancyScope.PER_TENANT] makes `tenant_id` part of the index. Global by default. */
    var tenancyScope: TenancyScope = TenancyScope.GLOBAL

    /** The member paths this index is over, as they were declared (`address.city`), in order. */
    val memberPaths: List<String> get() = members.map { it.path }

    private var given: Identifier? = null

    /**
     * The name: the one given ([named]), or the derived one. Marten does not shorten a computed index's name, so a
     * derived name over PostgreSQL's 63 bytes is refused here, where Marten's migration refuses it
     * (`PostgresqlIdentifierTooLongException`): give such an index a name.
     */
    override var name: Identifier
        get() = given ?: derivedNameTooLong()?.let { throw IllegalArgumentException(it) } ?: Identifier.of(deriveIndexName())
        set(value) { given = value }

    /** Why the derived name cannot be the index's name, or null when it can or a name was given. */
    internal fun derivedNameTooLong(): String? {
        if (given != null) return null
        val derived = deriveIndexName()
        val bytes = derived.toByteArray(Charsets.UTF_8).size
        return if (bytes <= Identifier.MAX_BYTES) null
        else "The index over ${memberPaths.joinToString(", ")} would be named '$derived', which is $bytes bytes, and PostgreSQL holds " + // sql-gate: an exception's message, not SQL
            "${Identifier.MAX_BYTES}. Give it a shorter name: index(member, i -> i.named(\"...\"))"
    }

    /** Give the index this name in place of the derived one. Returns this index. */
    fun named(name: String): ComputedIndex {
        this.name = Identifier.of(unquote(name))
        return this
    }

    /** The expressions indexed, worked out from the settings as they are now. Setting them changes nothing, as in Marten. */
    override var columns: List<String>
        get() {
            // marten#5812: a unique index scoped globally stays global, so tenant_id never leads it
            val leadWithTenantId = startsByTenantId && !(isUnique && tenancyScope == TenancyScope.GLOBAL)
            val out = ArrayList<String>(members.size + 1)
            if (leadWithTenantId) out.add(DocumentTables.TENANT_ID)
            for (member in members) {
                val sql = SqlText()
                when (if (member.isString) casing else Casings.DEFAULT) {
                    Casings.UPPER -> sql.append("upper(")
                    Casings.LOWER -> sql.append("lower(")
                    Casings.DEFAULT -> sql.append("(")
                }
                // the member's locator: the column, the stored names as escaped literals, a type written in this codebase
                out.add(sql.appendFragment(member.indexExpression).append(")").toString())
            }
            if (tenancyScope == TenancyScope.PER_TENANT && !leadWithTenantId) out.add(DocumentTables.TENANT_ID)
            return out
        }
        set(@Suppress("UNUSED_PARAMETER") value) {}

    override fun deriveIndexName(): String {
        // Marten joins the members of one index with nothing between them
        val joined = members.joinToString("") { member -> member.names.joinToString("_") { EventTypeNames.toTableAlias(it) } }
        return tableName + (if (isUnique) "_uidx_" else "_idx_") + joined
    }

    override fun toString(): String = "ComputedIndex over " + memberPaths.joinToString(", ")
}

/**
 * An index as the application declared it on a [DocumentMapping.Builder]: member paths and settings, kept until the
 * store builds the type's table, which is where the paths are resolved against the store's serializer.
 */
internal sealed class IndexDeclaration {
    /** [DocumentMapping.Builder.index]. */
    class Computed(val memberPaths: List<String>, val configure: java.util.function.Consumer<ComputedIndex>?) : IndexDeclaration()

    /** [DocumentMapping.Builder.uniqueIndex], and `@UniqueIndex`: Marten's `AddUniqueIndex`, computed or over duplicated fields. */
    class Unique(
        val memberPaths: List<String>,
        val indexName: String?,
        val tenancyScope: TenancyScope,
        val method: net.jasperfx.weasel.tables.IndexMethod,
        val indexType: UniqueIndexType = UniqueIndexType.COMPUTED,
    ) : IndexDeclaration()

    /**
     * [DocumentMapping.Builder.duplicate], and `@DuplicateField`: a member kept in a column of its own, with the
     * index Marten adds on that column. [subClass] is the class of a hierarchy the member belongs to, or null for
     * the document type. [updatesExisting] is false for the annotation, whose settings a field that is already
     * duplicated keeps (Marten's `DuplicateField(memberName, …)`).
     */
    class Duplicate(
        val subClass: Class<*>?,
        val memberPath: String,
        val pgType: String?,
        val notNull: Boolean,
        val updatesExisting: Boolean,
        val configure: java.util.function.Consumer<DocumentIndex>?,
    ) : IndexDeclaration()

    /** [DocumentMapping.Builder.ginIndexJsonData]. */
    class GinData(val configure: java.util.function.Consumer<DocumentIndex>?) : IndexDeclaration()

    /** [DocumentMapping.Builder.ginIndexJsonDataMember]. */
    class GinMember(val memberPath: String, val configure: java.util.function.Consumer<DocumentIndex>?) : IndexDeclaration()

    /** An index on a metadata column: `mt_last_modified`, `mt_created_at` or `tenant_id`. */
    class OnColumn(val column: MetadataColumn, val configure: java.util.function.Consumer<DocumentIndex>?) : IndexDeclaration()

    /**
     * [DocumentMapping.Builder.foreignKey] to a document type, and `@ForeignKey`: Marten's `ForeignKey<TReference>`.
     * The member becomes a duplicated field unless it is the id, the column gets a foreign key to [referenceType]'s
     * table and an index.
     */
    class DocumentKey(
        val memberPath: String,
        val referenceType: Class<*>,
        val configureKey: java.util.function.Consumer<DocumentForeignKey>?,
        val configureIndex: java.util.function.Consumer<DocumentIndex>?,
        /**
         * Whether the type was stored with conjoined tenancy when the key was declared, which is when Marten's
         * `AddForeignKey` builds the key and decides whether `tenant_id` is part of it. Null while that is not
         * known: the declaration was made on a builder that had not been told, and the answer is what the policies
         * and the annotations say ([DocumentMapping.Builder.overlay]).
         */
        val conjoinedWhenDeclared: Boolean?,
    ) : IndexDeclaration() {
        fun declaredUnder(tenancy: net.jasperfx.events.TenancyStyle): DocumentKey =
            DocumentKey(memberPath, referenceType, configureKey, configureIndex, tenancy == net.jasperfx.events.TenancyStyle.CONJOINED)
    }

    /**
     * [DocumentMapping.Builder.fullTextIndex], and `@FullTextIndex`: Marten's `AddFullTextIndex`. With no
     * [memberPaths] the index is over the whole document, [indexName] and [configure] applied before Marten's check
     * for an index of that name; with members, [configure] is handed the index that check kept.
     */
    class FullText(
        val regConfig: String,
        val memberPaths: List<String>?,
        val indexName: String?,
        val configure: java.util.function.Consumer<net.jasperfx.weasel.tables.indexes.FullTextIndexDefinition>?,
    ) : IndexDeclaration()

    /** [DocumentMapping.Builder.weightedFullTextIndex]: Marten's `AddWeightedFullTextIndex`. */
    class WeightedFullText(val members: List<Pair<String, TextSearchWeight>>, val regConfig: String, val indexName: String?) : IndexDeclaration()

    /**
     * [DocumentMapping.Builder.ngramIndex]: Marten's `AddNgramIndex`. With no [memberPath] the index is Marten's
     * `NgramIndex(configure)`, over what [configure] says.
     */
    class Ngram(val memberPath: String?, val configure: java.util.function.Consumer<NgramIndex>?) : IndexDeclaration()

    /**
     * [DocumentMapping.Builder.foreignKey] to a table that is not a document's: Marten's `ForeignKey(expression,
     * schemaName, tableName, columnName)`. The member becomes a duplicated field, with a key and no index.
     */
    class ExternalKey(
        val memberPath: String,
        val schemaName: String?,
        val tableName: String,
        val columnName: String,
        val configure: java.util.function.Consumer<net.jasperfx.weasel.tables.ForeignKey>?,
    ) : IndexDeclaration()
}
