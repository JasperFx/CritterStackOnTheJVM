package net.jasperfx.interop

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.DuplicateField
import net.jasperfx.marten.FullTextIndex
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TextSearchWeight
import java.util.UUID

// The documents of the search index shapes (#42): the twins of interop/dotnet/MartenInterop/SearchFixtures.cs, with
// the same indexes declared on their mappings in [SearchShapes.configure] as `SearchShapes.Configure` declares there,
// in its order, so the schema parity checks compare every full-text, weighted full-text and ngram index, both ways,
// and `SearchIndexInteropTests` runs Marten's search operators over what the JVM wrote.
//
// The stored names are .NET's (`Title`, by @JsonProperty), which give Marten's definitions (`data ->> 'Title'`).

private val NO_ID = UUID(0L, 0L)

/** The whole document, under the default configuration. */
class InteropSearchWhole(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Title") var title: String = "")

/** The whole document under another configuration, and once more under a third with a name of its own. */
class InteropSearchConfigured(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Title") var title: String = "")

class InteropSearchOrigin(@JsonProperty("City") var city: String = "")

/** Indexes over members: one, two with a nested one, a number; and ngram indexes. */
class InteropSearchArticle(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Title") var title: String = "",
    @JsonProperty("Body") var body: String = "",
    @JsonProperty("Number") var number: Int = 0,
    @JsonProperty("Origin") var origin: InteropSearchOrigin = InteropSearchOrigin(),
)

/** Weighted indexes: the default one, one under another configuration, and one named. */
class InteropSearchWeighted(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Title") var title: String? = null,
    @JsonProperty("Tagline") var tagline: String? = null,
    @JsonProperty("Description") var description: String? = null,
    @JsonProperty("Origin") var origin: InteropSearchOrigin = InteropSearchOrigin(),
)

/**
 * A member duplicated before its search indexes are declared, and one duplicated after. The weighted index is over a
 * column declared `text`: over a `varchar` column both runtimes read a weighted index as changed at every migration
 * ([InteropSearchVarcharWeighted]).
 */
class InteropSearchDuplicated(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Name") var name: String = "",
    @JsonProperty("Title") var title: String = "",
    @JsonProperty("Later") var later: String = "",
    @JsonProperty("Label") var label: String = "",
)

/** A weighted index over a duplicated `varchar` column: not a parity shape's document. */
class InteropSearchVarcharWeighted(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Name") var name: String = "", @JsonProperty("Title") var title: String = "")

/** Conjoined, with its indexes starting by the tenant: a search index is not one of them. */
class InteropSearchTenant(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Title") var title: String = "")

/** The annotation on the class: the whole document. */
@FullTextIndex
class InteropSearchBook(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Title") var title: String = "")

/**
 * The annotation on members: two of the default configuration make one index, with a member that is also a
 * duplicated field; one of another configuration; one with a name.
 */
class InteropSearchPost(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @field:FullTextIndex @JsonProperty("EnglishText") var englishText: String = "",
    @field:FullTextIndex @JsonProperty("MoreEnglish") var moreEnglish: String = "",
    @field:FullTextIndex(regConfig = "italian") @JsonProperty("ItalianText") var italianText: String = "",
    @field:FullTextIndex(indexName = "mt_interop_search_named", regConfig = "french") @JsonProperty("FrenchText") var frenchText: String = "",
    @field:DuplicateField @field:FullTextIndex @JsonProperty("Subject") var subject: String = "",
)

object SearchShapes {
    /** As `SearchShapes.Configure` in SearchFixtures.cs, declaration for declaration and in its order. */
    fun configure(options: StoreOptions.Builder) {
        options.document(InteropSearchWhole::class.java) { it.fullTextIndex() }
        options.document(InteropSearchConfigured::class.java) {
            it.fullTextIndex("italian")
                .fullTextIndex { index ->
                    index.named("mt_interop_search_custom")
                    index.regConfig = "french"
                }
        }
        options.document(InteropSearchArticle::class.java) {
            it.fullTextIndex(listOf("body", "number")) { index ->
                index.named("mt_interop_search_body")
                index.regConfig = "french"
            }
                .fullTextIndex(listOf("title"))
                .fullTextIndex("italian", listOf("title", "origin.city"))
                .ngramIndex("title")
                .ngramIndex("origin.city")
                .ngramIndex("body") { index -> index.named("interop_search_body_ngram") }
        }
        options.document(InteropSearchWeighted::class.java) {
            it.weightedFullTextIndex { w ->
                w.weighted("title", TextSearchWeight.A).weighted("tagline", TextSearchWeight.B).weighted("origin.city", TextSearchWeight.C).weighted("description")
            }
                .weightedFullTextIndex({ w -> w.weighted("title", TextSearchWeight.A).weighted("description", TextSearchWeight.C) }, "french")
                .weightedFullTextIndex({ w -> w.weighted("tagline", TextSearchWeight.B).weighted("title") }, "italian", "Interop_Search_Weighted")
        }
        options.document(InteropSearchDuplicated::class.java) {
            it.duplicate("name")
                .duplicate("label") { f -> f.pgType("text") }
                .fullTextIndex(listOf("name", "title"))
                .ngramIndex("name")
                .weightedFullTextIndex({ w -> w.weighted("label", TextSearchWeight.A).weighted("title", TextSearchWeight.B) }, "french")
                .fullTextIndex("italian", listOf("later"))
                .ngramIndex("later")
                .duplicate("later")
        }
        options.document(InteropSearchTenant::class.java) { it.multiTenanted().startIndexesByTenantId().fullTextIndex(listOf("title")).ngramIndex("title") }
        options.registerDocumentType(InteropSearchBook::class.java)
        options.registerDocumentType(InteropSearchPost::class.java)
    }

    /** As `SearchShapes.ConfigureTwoIndexesOfOneName`. */
    fun configureTwoIndexesOfOneName(options: StoreOptions.Builder) {
        options.document(InteropSearchVarcharWeighted::class.java) {
            it.fullTextIndex(listOf("title")) { index -> index.named("interop_search_same") }
                .ngramIndex("name") { index -> index.named("interop_search_same") }
        }
    }

    /** As `SearchShapes.ConfigureWeightedOnVarcharColumn`. */
    fun configureWeightedOnVarcharColumn(options: StoreOptions.Builder) {
        options.document(InteropSearchVarcharWeighted::class.java) {
            it.duplicate("name").weightedFullTextIndex { w -> w.weighted("name", TextSearchWeight.A).weighted("title", TextSearchWeight.B) }
        }
    }
}
