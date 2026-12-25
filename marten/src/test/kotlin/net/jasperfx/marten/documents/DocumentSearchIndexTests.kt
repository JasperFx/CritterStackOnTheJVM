package net.jasperfx.marten.documents

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.AmbiguousFullTextIndexException
import net.jasperfx.marten.DatabaseSchemaName
import net.jasperfx.marten.DuplicateField
import net.jasperfx.marten.FullTextIndex
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.NgramIndex
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TextSearchWeight
import net.jasperfx.marten.query
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.Extension
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.indexes.FullTextIndexDefinition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

private val NO_SEARCH_ID = UUID(0L, 0L)

/** Marten's test `Target`, cut to the members its full-text tests index. */
internal class SearchTarget(
    var id: UUID = NO_SEARCH_ID,
    var string: String = "",
    var anotherString: String = "",
    var number: Int = 0,
    var inner: SearchInner? = null,
    @get:JsonProperty("renamed_member") @param:JsonProperty("renamed_member") var renamed: String = "",
)
internal class SearchInner(var name: String = "")

/** Marten's test `Company` and `User`. */
internal class SearchCompany(var id: UUID = NO_SEARCH_ID, var name: String = "")
internal class SearchUser(var id: UUID = NO_SEARCH_ID, var firstName: String = "", var lastName: String = "")

/** Marten's `full_text_index` documents: `Book`, `UserProfile`, `UserDetails`, `Article` and `BlogPost`. */
@FullTextIndex
internal class Book(var id: UUID = NO_SEARCH_ID, var title: String = "", var author: String = "", var information: String = "")
internal class UserProfile(var id: UUID = NO_SEARCH_ID, @FullTextIndex var information: String = "")
internal class UserDetails(var id: UUID = NO_SEARCH_ID, @FullTextIndex(indexName = "mt_custom_user_details_fts_idx", regConfig = "italian") var details: String = "")
internal class Article(var id: UUID = NO_SEARCH_ID, @FullTextIndex var heading: String = "", @FullTextIndex var text: String = "")
internal class BlogPost(
    var id: UUID = NO_SEARCH_ID,
    var category: String = "",
    @FullTextIndex var englishText: String = "",
    @FullTextIndex(regConfig = "italian") var italianText: String = "",
    @FullTextIndex(regConfig = "french") var frenchText: String = "",
)

/** Marten's `weighted_full_text_index.Achievement`. */
internal class Achievement(var id: UUID = NO_SEARCH_ID, var title: String? = null, var tagline: String? = null, var description: String? = null)

/** Marten's `Bug_5315` `FtsDoc`, `NGramDoc`, `NGramDifferentSchema`, `FullTextIndexDoc` and `Bug4367Doc`. */
internal class FtsDoc(var id: UUID = NO_SEARCH_ID, var title: String = "", var body: String = "")
internal class NGramDoc(var id: UUID = NO_SEARCH_ID, var someList: MutableList<String> = ArrayList(), var nGramString: String = "")
internal class NGramDifferentSchema(var id: UUID = NO_SEARCH_ID, var name: String = "")
internal class FullTextIndexDoc(var id: String = "", var value: String = "")
internal class Bug4367Doc(var id: UUID = NO_SEARCH_ID, var name: String = "")

/** A member that is a duplicated field and part of a full-text index, each by annotation. */
internal class AnnotatedSearch(
    var id: UUID = NO_SEARCH_ID,
    @FullTextIndex var summary: String = "",
    @DuplicateField @FullTextIndex var title: String = "",
)
internal class OnlyDuplicatedSearch(var id: UUID = NO_SEARCH_ID, @DuplicateField @FullTextIndex var title: String = "")
internal class NamedGroupSearch(
    var id: UUID = NO_SEARCH_ID,
    @FullTextIndex(indexName = "mt_named_group") var first: String = "",
    @FullTextIndex var alone: String = "",
    @FullTextIndex(indexName = "mt_named_group") var second: String = "",
)

@DatabaseSchemaName(DocumentSearchIndexTests.OTHER_SCHEMA)
internal class NgramElsewhere(var id: UUID = NO_SEARCH_ID, var name: String = "")

/**
 * The schema side of search (#42, `docs/marten/INDEXES.md`): full-text indexes over the document and over members,
 * weighted full-text indexes, and ngram indexes.
 *
 * The first parts are Marten's tests by name, each under a comment naming its file. The JSON names are the JVM's
 * (`string`, where Marten's DDL says `String`). The search operators are the query nodes': where Marten's test
 * searches through LINQ, the same rows are read here by SQL with the expression the index is over.
 *
 * The rest is the JVM's own: explicit names, the order of a duplicated field and a search index, the annotations'
 * groups, the unaccent setting and its extension, and the refusals.
 */
class DocumentSearchIndexTests : OneOffConfigurationsContext("documents_search_indexes") {
    companion object {
        const val OTHER_SCHEMA = "documents_search_indexes_other"
    }

    private fun configured(type: Class<*>, of: net.jasperfx.marten.DocumentStore = store): Table {
        val name = of.mappingFor(type).tableName.qualifiedName
        return of.storage.allObjects().filterIsInstance<Table>().single { it.identifier.qualifiedName == name }
    }

    private fun existing(type: Class<*>): Table = TestDataSource().connection.use { configured(type).fetchExisting(it)!! }

    private fun fullTextIndexes(type: Class<*>): List<FullTextIndexDefinition> = configured(type).indexes.filterIsInstance<FullTextIndexDefinition>()

    private fun ngramIndexes(type: Class<*>): List<NgramIndex> = configured(type).indexes.filterIsInstance<NgramIndex>()

    /** The statement the store writes for the index: Marten's `ToDDL`. */
    private fun ddl(type: Class<*>, index: String, of: net.jasperfx.marten.DocumentStore = store): String {
        val table = configured(type, of)
        assertTrue(table.hasIndex(index), "$index is not on ${table.identifier.qualifiedName}: ${table.indexes.map { it.name.value }}")
        return (table.indexFor(index) as IndexDefinition).toDDL(table)
    }

    /** Marten's `ShouldContainIndexDefinitionFor<T>`: a full-text index of that name, configuration and text expression. */
    private fun shouldContainIndexDefinitionFor(type: Class<*>, indexName: String, regConfig: String = "english", dataConfig: String = "data") {
        val index = fullTextIndexes(type).firstOrNull { it.name.value == indexName }
        assertNotNull(index, "no full-text index named $indexName on ${type.simpleName}: ${fullTextIndexes(type).map { it.name.value }}")
        assertEquals(regConfig, index!!.regConfig)
        assertEquals(dataConfig, index.documentConfig)
        assertEquals(IndexMethod.GIN, index.method)
    }

    /** The definition PostgreSQL holds for [index]: `pg_indexes.indexdef`. */
    private fun catalogDefinition(index: String, schema: String = "documents_search_indexes"): String? = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select indexdef from pg_indexes where schemaname = ? and indexname = ?").use { ps ->
            ps.setString(1, schema)
            ps.setString(2, index)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun execute(sql: String) = TestDataSource().connection.use { c -> c.createStatement().use { it.execute(sql) } } // sql-gate: SQL written in this test

    private fun targets(count: Int): List<SearchTarget> = (1..count).map {
        SearchTarget(id = UUID.randomUUID(), string = "String $it", anotherString = "Another $it", number = it, inner = SearchInner("Inner $it"), renamed = "Renamed $it")
    }

    // ============================================================ Marten: DocumentDbTests/Indexes/full_text_index.cs

    @Test
    fun creating_a_full_text_index_should_create_the_index_on_the_table() {
        storeOptions { it.document(SearchTarget::class.java) { m -> m.fullTextIndex() } }

        store.bulkInsert(targets(100))

        assertTrue(existing(SearchTarget::class.java).hasIndex("mt_doc_searchtarget_idx_fts"))
        assertEquals(
            "CREATE INDEX mt_doc_searchtarget_idx_fts ON documents_search_indexes.mt_doc_searchtarget USING gin (to_tsvector('english',data));",
            ddl(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts"))
    }

    @Test
    fun creating_a_full_text_index_with_custom_data_configuration_should_create_the_index_without_regConfig_in_indexname_custom_data_configuration() {
        val dataConfig = "(data ->> 'anotherString' || ' ' || 'test')"
        storeOptions { it.document(SearchTarget::class.java) { m -> m.fullTextIndex { index -> index.documentConfig = dataConfig } } }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts", dataConfig = dataConfig)
    }

    @Test
    fun creating_a_full_text_index_with_custom_data_configuration_and_custom_regConfig_should_create_the_index_with_custom_regConfig_in_indexname_custom_data_configuration() {
        val dataConfig = "(data ->> 'anotherString' || ' ' || 'test')"
        storeOptions {
            it.document(SearchTarget::class.java) { m ->
                m.fullTextIndex { index ->
                    index.regConfig = "french"
                    index.documentConfig = dataConfig
                }
            }
        }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_french_idx_fts", "french", dataConfig)
    }

    @Test
    fun creating_a_full_text_index_with_custom_data_configuration_and_custom_regConfig_custom_indexName_should_create_the_index_with_custom_indexname_custom_data_configuration() {
        val dataConfig = "(data ->> 'anotherString' || ' ' || 'test')"
        storeOptions {
            it.document(SearchTarget::class.java) { m ->
                m.fullTextIndex { index ->
                    index.documentConfig = dataConfig
                    index.regConfig = "french"
                    index.named("custom_index_name")
                }
            }
        }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "custom_index_name", "french", dataConfig)
        assertTrue(existing(SearchTarget::class.java).hasIndex("custom_index_name"))
    }

    @Test
    fun creating_a_full_text_index_with_single_member_should_create_the_index_without_regConfig_in_indexname_and_member_selectors() {
        storeOptions { it.document(SearchTarget::class.java) { m -> m.fullTextIndex(listOf("string")) } }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts", dataConfig = "((data ->> 'string'))")
        assertEquals(
            "CREATE INDEX mt_doc_searchtarget_idx_fts ON documents_search_indexes.mt_doc_searchtarget USING gin (to_tsvector('english',((data ->> 'string'))));",
            ddl(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts"))
    }

    @Test
    fun creating_a_full_text_index_with_multiple_members_should_create_the_index_without_regConfig_in_indexname_and_members_selectors() {
        storeOptions { it.document(SearchTarget::class.java) { m -> m.fullTextIndex(listOf("string", "anotherString")) } }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts",
            dataConfig = "((data ->> 'string') || ' ' || (data ->> 'anotherString'))")
    }

    @Test
    fun creating_a_full_text_index_with_multiple_members_and_custom_configuration_should_create_the_index_with_custom_configuration_and_members_selectors() {
        storeOptions {
            it.document(SearchTarget::class.java) { m ->
                m.fullTextIndex(listOf("anotherString")) { index ->
                    index.named("custom_index_name")
                    index.regConfig = "french"
                }
            }
        }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "custom_index_name", "french", "((data ->> 'anotherString'))")
    }

    @Test
    fun creating_multiple_full_text_index_with_different_regConfigs_and_custom_data_config_should_create_the_indexes_with_different_recConfigs() {
        storeOptions {
            it.document(SearchTarget::class.java) { m ->
                m.fullTextIndex("french", listOf("string")).fullTextIndex("italian", listOf("anotherString"))
            }
        }

        store.bulkInsert(targets(100))

        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_french_idx_fts", "french", "((data ->> 'string'))")
        shouldContainIndexDefinitionFor(SearchTarget::class.java, "mt_doc_searchtarget_italian_idx_fts", "italian", "((data ->> 'anotherString'))")
        val table = existing(SearchTarget::class.java)
        assertTrue(table.hasIndex("mt_doc_searchtarget_french_idx_fts") && table.hasIndex("mt_doc_searchtarget_italian_idx_fts"))
    }

    @Test
    fun using_a_full_text_index_through_attribute_on_class_with_default() {
        storeOptions { it.registerDocumentType(Book::class.java) }

        store.bulkInsert(listOf(Book(UUID.randomUUID(), "test", "test", "test")))

        shouldContainIndexDefinitionFor(Book::class.java, "mt_doc_book_idx_fts")
        assertEquals("documents_search_indexes.mt_doc_book", configured(Book::class.java).identifier.qualifiedName)
    }

    @Test
    fun using_a_single_property_full_text_index_through_attribute_with_default() {
        storeOptions { it.registerDocumentType(UserProfile::class.java) }

        store.bulkInsert(listOf(UserProfile(UUID.randomUUID(), "test")))

        shouldContainIndexDefinitionFor(UserProfile::class.java, "mt_doc_userprofile_idx_fts", dataConfig = "((data ->> 'information'))")
    }

    @Test
    fun using_a_single_property_full_text_index_through_attribute_with_custom_settings() {
        storeOptions { it.registerDocumentType(UserDetails::class.java) }

        store.bulkInsert(listOf(UserDetails(UUID.randomUUID(), "test")))

        shouldContainIndexDefinitionFor(UserDetails::class.java, "mt_custom_user_details_fts_idx", "italian", "((data ->> 'details'))")
        assertTrue(existing(UserDetails::class.java).hasIndex("mt_custom_user_details_fts_idx"))
    }

    @Test
    fun using_multiple_properties_full_text_index_through_attribute_with_default() {
        storeOptions { it.registerDocumentType(Article::class.java) }

        store.bulkInsert(listOf(Article(UUID.randomUUID(), "test", "test")))

        assertEquals(1, fullTextIndexes(Article::class.java).size, "the two members make one index")
        shouldContainIndexDefinitionFor(Article::class.java, "mt_doc_article_idx_fts", dataConfig = "((data ->> 'heading') || ' ' || (data ->> 'text'))")
    }

    @Test
    fun using_multiple_properties_full_text_index_through_attribute_with_custom_settings() {
        storeOptions { it.registerDocumentType(BlogPost::class.java) }

        store.bulkInsert(listOf(BlogPost(UUID.randomUUID(), "test", "test", "test", "test")))

        shouldContainIndexDefinitionFor(BlogPost::class.java, "mt_doc_blogpost_idx_fts", dataConfig = "((data ->> 'englishText'))")
        shouldContainIndexDefinitionFor(BlogPost::class.java, "mt_doc_blogpost_french_idx_fts", "french", "((data ->> 'frenchText'))")
        shouldContainIndexDefinitionFor(BlogPost::class.java, "mt_doc_blogpost_italian_idx_fts", "italian", "((data ->> 'italianText'))")
    }

    @Test
    fun wholedoc_fts_index_comparison_works() {
        storeOptions { it.document(SearchUser::class.java) { m -> m.fullTextIndex() } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
    }

    @Test
    fun fts_index_comparison_must_take_into_account_automatic_cast() {
        storeOptions { it.document(SearchCompany::class.java) { m -> m.fullTextIndex(listOf("name")) } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
    }

    @Test
    fun multifield_fts_index_comparison_must_take_into_account_automatic_cast() {
        storeOptions { it.document(SearchUser::class.java) { m -> m.fullTextIndex(listOf("firstName", "lastName")) } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
    }

    /** Marten reads the drop in the migration's SQL; here the migration is applied and the catalog read. */
    @Test
    fun modified_fts_index_comparison_must_generate_drop() {
        storeOptions { it.document(SearchUser::class.java) { m -> m.fullTextIndex(listOf("firstName")) } }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertFalse(catalogDefinition("mt_doc_searchuser_idx_fts")!!.contains("lastName"))

        storeOptions(false) { it.document(SearchUser::class.java) { m -> m.fullTextIndex(listOf("firstName", "lastName")) } }

        assertEquals(SchemaPatchDifference.UPDATE, store.storage.createMigration().difference)
        store.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(catalogDefinition("mt_doc_searchuser_idx_fts")!!.contains("lastName"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun migration_from_v3_to_v4_should_not_result_in_schema_difference() {
        storeOptions { it.document(SearchUser::class.java) { m -> m.fullTextIndex() } }
        store.storage.applyAllConfiguredChangesToDatabase()

        // the index as Marten 3 wrote it, with no ::regconfig
        execute("DROP INDEX if exists documents_search_indexes.mt_doc_searchuser_idx_fts")
        execute("CREATE INDEX mt_doc_searchuser_idx_fts ON documents_search_indexes.mt_doc_searchuser USING gin (( to_tsvector('english', data) ))")

        val store2 = separateStore { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(SearchUser::class.java) { m -> m.fullTextIndex() } }
        store2.storage.assertDatabaseMatchesConfiguration()
    }

    // ==================================================== Marten: DocumentDbTests/Indexes/weighted_full_text_index.cs

    private fun configureWeightedStore() {
        storeOptions {
            it.document(Achievement::class.java) { m ->
                m.weightedFullTextIndex { idx ->
                    idx.weighted("title", TextSearchWeight.A).weighted("tagline", TextSearchWeight.B).weighted("description", TextSearchWeight.C)
                }
            }
        }
    }

    @Test
    fun the_index_is_built_over_a_pre_weighted_vector() {
        configureWeightedStore()

        val index = fullTextIndexes(Achievement::class.java).single()
        assertEquals(
            "setweight(to_tsvector('english', coalesce(data ->> 'title', '')), 'A') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'tagline', '')), 'B') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'description', '')), 'C')",
            index.tsVectorExpression)
        assertFalse(index.indexedTsVector.startsWith("to_tsvector("))
        assertEquals(
            "CREATE INDEX mt_doc_achievement_idx_fts ON documents_search_indexes.mt_doc_achievement USING gin (" +
                "(setweight(to_tsvector('english', coalesce(data ->> 'title', '')), 'A') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'tagline', '')), 'B') || " +
                "setweight(to_tsvector('english', coalesce(data ->> 'description', '')), 'C')));",
            ddl(Achievement::class.java, "mt_doc_achievement_idx_fts"))
    }

    /** Marten searches with `PlainTextSearch`; here the same row is read by SQL over the indexed vector. */
    @Test
    fun a_document_with_a_null_member_still_indexes_its_other_members() {
        configureWeightedStore()

        val id = UUID.randomUUID()
        store.lightweightSession().use {
            it.store(Achievement(id, "Dragonslayer", null, null))
            it.saveChanges()
        }

        store.querySession().use { query ->
            val found = query.query(Achievement::class.java,
                "where (setweight(to_tsvector('english', coalesce(d.data ->> 'title', '')), 'A') || " +
                    "setweight(to_tsvector('english', coalesce(d.data ->> 'tagline', '')), 'B') || " +
                    "setweight(to_tsvector('english', coalesce(d.data ->> 'description', '')), 'C')) @@ plainto_tsquery('english', ?)",
                "Dragonslayer")
            assertEquals(listOf(id), found.map { it!!.id })
        }
    }

    @Test
    fun the_index_is_actually_created_in_postgresql() {
        configureWeightedStore()
        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(catalogDefinition("mt_doc_achievement_idx_fts")!!.contains("setweight"))
    }

    @Test
    fun a_weighted_index_round_trips_with_no_drift() {
        configureWeightedStore()
        store.storage.applyAllConfiguredChangesToDatabase()

        store.storage.assertDatabaseMatchesConfiguration()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_uniform_weighting_is_refused() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            StoreOptions.builder(TestDataSource()).document(Achievement::class.java) { m ->
                m.weightedFullTextIndex { idx -> idx.weighted("title", TextSearchWeight.A).weighted("description", TextSearchWeight.A) }
            }
        }
        assertTrue(e.message!!.contains("at least two DIFFERENT weights"), e.message)
        // one member is one weight
        assertThrows(IllegalArgumentException::class.java) {
            StoreOptions.builder(TestDataSource()).document(Achievement::class.java) { m -> m.weightedFullTextIndex { idx -> idx.weighted("title", TextSearchWeight.A) } }
        }
    }

    @Test
    fun a_weighted_index_with_no_members_is_refused() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            StoreOptions.builder(TestDataSource()).document(Achievement::class.java) { m -> m.weightedFullTextIndex { } }
        }
        assertTrue(e.message!!.contains("at least two members"), e.message)
    }

    // ================================================================ Marten: the index_regressions and other bug files

    /** CoreTests/Bugs/Indexes/Bug_2893_fulltext_index_creation.cs */
    @Test
    fun can_create_index_and_not_have_to_recreate_every_time() {
        storeOptions { it.document(SearchTarget::class.java) { m -> m.fullTextIndex() } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.bulkInsert(targets(100))

        val other = separateStore { it.document(SearchTarget::class.java) { m -> m.fullTextIndex() } }
        other.storage.assertDatabaseMatchesConfiguration()
    }

    /** CoreTests/Bugs/Indexes/Bug_2914_NGram_index_being_changed_incorrectly.cs */
    @Test
    fun recognize_when_it_is_correct() {
        storeOptions { it.document(NGramDoc::class.java) { m -> m.ngramIndex("nGramString") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        val other = separateStore { it.document(NGramDoc::class.java) { m -> m.ngramIndex("nGramString") } }
        other.storage.assertDatabaseMatchesConfiguration()
    }

    /** DocumentDbTests/Bugs/Indexes/Bug_2914_NGram_index_getting_recreated.cs */
    @Test
    fun do_not_recreate_the_index() {
        storeOptions { it.document(NGramDoc::class.java) { m -> m.ngramIndex("nGramString") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        val store2 = separateStore { it.document(NGramDoc::class.java) { m -> m.ngramIndex("nGramString") } }
        store2.storage.assertDatabaseMatchesConfiguration()
        assertEquals(
            "CREATE INDEX mt_doc_ngramdoc_idx_ngram_ngramstring ON documents_search_indexes.mt_doc_ngramdoc USING gin " +
                "(documents_search_indexes.mt_grams_vector(data ->> 'nGramString',FALSE));",
            ddl(NGramDoc::class.java, "mt_doc_ngramdoc_idx_ngram_ngramstring"))
    }

    /**
     * CoreTests/Bugs/Indexes/Bug_2916_ngram_index_when_multi_tenanted.cs. Marten searches with `NgramSearch`; here the
     * row is read by SQL with the functions the index and the search are built on.
     */
    @Test
    fun can_create_index() {
        storeOptions { it.document(NGramDoc::class.java) { m -> m.ngramIndex("nGramString").multiTenanted() } }

        session.store(NGramDoc(UUID.randomUUID(), arrayListOf("foo", "bar"), "something searchable"))
        session.saveChanges()

        val result = session.query(NGramDoc::class.java,
            "where documents_search_indexes.mt_grams_vector(d.data ->> 'nGramString', false) @@ documents_search_indexes.mt_grams_query(?, false)", "some")
        assertEquals(1, result.size)
        assertTrue(existing(NGramDoc::class.java).hasIndex("mt_doc_ngramdoc_idx_ngram_ngramstring"))
    }

    /** DocumentDbTests/Bugs/Indexes/Bug_3173_fulltextindex_should_map_properties.cs */
    @Test
    fun create_full_text_index_with_property_mapping() {
        storeOptions {
            it.registerDocumentType(FullTextIndexDoc::class.java)
            it.document(FullTextIndexDoc::class.java) { m -> m.fullTextIndex(listOf("value")) }
        }

        session.store(FullTextIndexDoc("Id-1", "Val-1"))
        session.saveChanges()

        val definition = catalogDefinition("mt_doc_fulltextindexdoc_idx_fts")
        assertTrue(definition!!.contains("(data ->> 'value'::text)"), definition)
    }

    /** DocumentDbTests/Bugs/Indexes/Bug_3708_NGram_in_other_schema.cs */
    @Test
    fun default_bug_context_schema() {
        storeOptions { it.document(NGramDifferentSchema::class.java) { m -> m.ngramIndex("name") } }

        session.store(NGramDifferentSchema(UUID.randomUUID(), "This is something i would like to find using NGRAM"))
        session.saveChanges()

        val results = session.query(NGramDifferentSchema::class.java,
            "where documents_search_indexes.mt_grams_vector(d.data ->> 'name', false) @@ documents_search_indexes.mt_grams_query(?, false)", "ing")
        assertTrue(results.isNotEmpty())
    }

    /** DocumentDbTests/Bugs/Indexes/Bug_3708_NGram_in_other_schema.cs: the store's schema is another one. */
    @Test
    fun not_public_schema() {
        TestSchemas.drop(TestDataSource(), OTHER_SCHEMA)
        try {
            val other = StoreOptions.builder(TestDataSource()).databaseSchemaName(OTHER_SCHEMA).autoCreate(AutoCreate.ALL)
                .document(NGramDifferentSchema::class.java) { m -> m.ngramIndex("name") }.buildStore()
            other.use {
                other.lightweightSession().use { s ->
                    s.store(NGramDifferentSchema(UUID.randomUUID(), "This is something i would like to find using NGRAM"))
                    s.saveChanges()
                    val results = s.query(NGramDifferentSchema::class.java,
                        "where documents_search_indexes_other.mt_grams_vector(d.data ->> 'name', false) @@ documents_search_indexes_other.mt_grams_query(?, false)", "ing")
                    assertTrue(results.isNotEmpty())
                }
                val definition = catalogDefinition("mt_doc_ngramdifferentschema_idx_ngram_name", OTHER_SCHEMA)
                assertTrue(definition!!.contains("documents_search_indexes_other.mt_grams_vector("), definition)
            }
        } finally {
            TestSchemas.drop(TestDataSource(), OTHER_SCHEMA)
        }
    }

    /**
     * DocumentDbTests/Bugs/Bug_4367_ngram_index_tracks_versioned_alias.cs. Marten changes the alias of a mapping that
     * already has the index; a JVM mapping is built once, so the alias is given before and the name read after.
     */
    @Test
    fun ngram_index_name_picks_up_alias_mutation_after_construction() {
        storeOptions { it.document(Bug4367Doc::class.java) { m -> m.ngramIndex("name").alias("bug4367doc_2") } }

        val ngram = ngramIndexes(Bug4367Doc::class.java).single()
        assertEquals("mt_doc_bug4367doc_2_idx_ngram_name", ngram.name.value)
    }

    // ============================================== Marten: LinqTests/Bugs/FullText/Bug_5315_ambiguous_full_text_index.cs

    @Test
    fun a_second_index_over_different_members_is_not_silently_discarded() {
        val e = assertThrows(AmbiguousFullTextIndexException::class.java) {
            storeOptions {
                it.autoCreate(AutoCreate.NONE)
                it.document(FtsDoc::class.java) { m -> m.fullTextIndex(listOf("title")).fullTextIndex(listOf("body")) }
            }
            configured(FtsDoc::class.java)
        }
        assertTrue(e.message!!.contains("FtsDoc") && e.message!!.contains("explicit index name"), e.message)
    }

    @Test
    fun configuring_the_same_index_twice_is_still_idempotent() {
        storeOptions {
            it.autoCreate(AutoCreate.NONE)
            it.document(FtsDoc::class.java) { m -> m.fullTextIndex(listOf("title", "body")).fullTextIndex(listOf("title", "body")) }
        }

        assertEquals(1, fullTextIndexes(FtsDoc::class.java).size)
    }

    /** The schema half: both indexes are the table's. That a search under `english` cannot choose between them is the query nodes'. */
    @Test
    fun two_explicitly_named_indexes_sharing_a_regconfig_are_refused_at_query_time() {
        storeOptions {
            it.autoCreate(AutoCreate.NONE)
            it.document(FtsDoc::class.java) { m ->
                m.fullTextIndex(listOf("title")) { i -> i.named("mt_fts_title") }.fullTextIndex(listOf("body")) { i -> i.named("mt_fts_body") }
            }
        }

        assertEquals(listOf("mt_fts_title", "mt_fts_body"), fullTextIndexes(FtsDoc::class.java).map { it.name.value })
    }

    /** The schema half: one index for each configuration, each over its own member. Which one a search reads is the query nodes'. */
    @Test
    fun distinct_reg_configs_disambiguate() {
        storeOptions {
            it.autoCreate(AutoCreate.NONE)
            it.document(FtsDoc::class.java) { m -> m.fullTextIndex("english", listOf("title")).fullTextIndex("simple", listOf("body")) }
        }

        shouldContainIndexDefinitionFor(FtsDoc::class.java, "mt_doc_ftsdoc_idx_fts", "english", "((data ->> 'title'))")
        shouldContainIndexDefinitionFor(FtsDoc::class.java, "mt_doc_ftsdoc_simple_idx_fts", "simple", "((data ->> 'body'))")
    }

    // ======================================= Marten: LinqTests/Bugs/full_text_regconfig_sql_injection.cs, the schema side

    private val injectionPayloads = listOf(
        "english'::text); SELECT pg_sleep(5); --",
        "english'; SELECT version(); --",
        "english'; DROP TABLE mt_doc_article; --",
    )

    /**
     * Marten's theory is over the search operators (the query nodes'). On the schema side a configuration reaches
     * SQL in two places: a weighted index refuses anything but a plain name, as Marten's does, and a plain
     * full-text index writes it as one escaped literal, so the payload stays inside the quotes.
     */
    @Test
    fun rejects_injection_payloads_in_regConfig() {
        for (payload in injectionPayloads) {
            assertThrows(IllegalArgumentException::class.java) {
                StoreOptions.builder(TestDataSource()).document(Achievement::class.java) { m ->
                    m.weightedFullTextIndex({ idx -> idx.weighted("title", TextSearchWeight.A).weighted("tagline", TextSearchWeight.B) }, payload)
                }
            }

            storeOptions {
                it.autoCreate(AutoCreate.NONE)
                it.document(FtsDoc::class.java) { m -> m.fullTextIndex(payload, listOf("title")) }
            }
            val index = fullTextIndexes(FtsDoc::class.java).single()
            val quoted = "'" + payload.replace("'", "''") + "'" // sql-gate: the expected text of an escaped literal, compared and never run
            assertEquals("to_tsvector($quoted,((data ->> 'title')))", index.indexedTsVector) // sql-gate: the expected text of a definition, compared and never run
        }
    }

    @Test
    fun accepts_known_safe_regConfig_values() {
        for (regConfig in listOf("english", "french", "simple", "pg_catalog.english")) {
            storeOptions {
                it.autoCreate(AutoCreate.NONE)
                it.document(Achievement::class.java) { m ->
                    m.weightedFullTextIndex({ idx -> idx.weighted("title", TextSearchWeight.A).weighted("tagline", TextSearchWeight.B) }, regConfig)
                }
            }
            assertTrue(fullTextIndexes(Achievement::class.java).single().tsVectorExpression!!.contains("to_tsvector('$regConfig', ")) // sql-gate: the expected text of a definition, compared and never run
        }
    }

    // ============================================================================================ the JVM's own

    @Test
    fun an_explicit_name_overrides_the_derived_one() {
        storeOptions {
            it.document(SearchTarget::class.java) { m -> m.fullTextIndex("italian") { i -> i.named("mt_custom_italian_fts_idx") } }
            it.document(SearchUser::class.java) { m -> m.ngramIndex("firstName") { i -> i.named("my_ngram") } }
            it.document(Achievement::class.java) { m ->
                m.weightedFullTextIndex({ idx -> idx.weighted("title", TextSearchWeight.A).weighted("tagline", TextSearchWeight.D) }, "italian", "My_Weighted")
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(
            "CREATE INDEX mt_custom_italian_fts_idx ON documents_search_indexes.mt_doc_searchtarget USING gin (to_tsvector('italian',data));",
            ddl(SearchTarget::class.java, "mt_custom_italian_fts_idx"))
        assertEquals(
            "CREATE INDEX my_ngram ON documents_search_indexes.mt_doc_searchuser USING gin (documents_search_indexes.mt_grams_vector(data ->> 'firstName',FALSE));",
            ddl(SearchUser::class.java, "my_ngram"))
        // Marten's weighted index takes its name through Weasel's rule: lower-cased, with mt_ in front
        assertEquals(listOf("mt_my_weighted"), fullTextIndexes(Achievement::class.java).map { it.name.value })
        assertEquals("italian", fullTextIndexes(Achievement::class.java).single().regConfig)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_weighted_index_under_another_configuration_is_named_for_it() {
        storeOptions {
            it.document(Achievement::class.java) { m ->
                m.weightedFullTextIndex({ idx -> idx.weighted("title", TextSearchWeight.A).weighted("tagline") }, "italian")
            }
        }

        val index = fullTextIndexes(Achievement::class.java).single()
        assertEquals("mt_doc_achievement_italian_idx_fts", index.name.value)
        assertEquals(
            "setweight(to_tsvector('italian', coalesce(data ->> 'title', '')), 'A') || setweight(to_tsvector('italian', coalesce(data ->> 'tagline', '')), 'D')",
            index.tsVectorExpression)
    }

    @Test
    fun a_nested_a_renamed_and_a_number_member_are_indexed_through_their_raw_locators() {
        storeOptions {
            it.document(SearchTarget::class.java) { m ->
                m.fullTextIndex("italian", listOf("string", "inner.name"))
                    .fullTextIndex(listOf("renamed", "number"))
                    .ngramIndex("inner.name")
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.bulkInsert(targets(10))

        assertEquals(
            "CREATE INDEX mt_doc_searchtarget_italian_idx_fts ON documents_search_indexes.mt_doc_searchtarget USING gin " +
                "(to_tsvector('italian',((data ->> 'string') || ' ' || (data -> 'inner' ->> 'name'))));",
            ddl(SearchTarget::class.java, "mt_doc_searchtarget_italian_idx_fts"))
        assertEquals(
            "CREATE INDEX mt_doc_searchtarget_idx_fts ON documents_search_indexes.mt_doc_searchtarget USING gin " +
                "(to_tsvector('english',((data ->> 'renamed_member') || ' ' || (data ->> 'number'))));",
            ddl(SearchTarget::class.java, "mt_doc_searchtarget_idx_fts"))
        assertEquals(
            "CREATE INDEX mt_doc_searchtarget_idx_ngram_innername ON documents_search_indexes.mt_doc_searchtarget USING gin " +
                "(documents_search_indexes.mt_grams_vector(data -> 'inner' ->> 'name',FALSE));",
            ddl(SearchTarget::class.java, "mt_doc_searchtarget_idx_ngram_innername"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten writes a search index's expression where it is declared, from the member as it is then. */
    @Test
    fun a_member_duplicated_before_the_search_index_is_indexed_through_its_column_and_one_duplicated_after_is_not() {
        storeOptions {
            it.document(SearchUser::class.java) { m -> m.duplicate("firstName").fullTextIndex(listOf("firstName")).ngramIndex("firstName") }
            it.document(SearchCompany::class.java) { m -> m.fullTextIndex(listOf("name")).ngramIndex("name").duplicate("name") }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(
            "CREATE INDEX mt_doc_searchuser_idx_fts ON documents_search_indexes.mt_doc_searchuser USING gin (to_tsvector('english',((first_name))));",
            ddl(SearchUser::class.java, "mt_doc_searchuser_idx_fts"))
        assertEquals(
            "CREATE INDEX mt_doc_searchuser_idx_ngram_first_name ON documents_search_indexes.mt_doc_searchuser USING gin " +
                "(documents_search_indexes.mt_grams_vector(first_name,FALSE));",
            ddl(SearchUser::class.java, "mt_doc_searchuser_idx_ngram_first_name"))
        assertEquals(
            "CREATE INDEX mt_doc_searchcompany_idx_fts ON documents_search_indexes.mt_doc_searchcompany USING gin (to_tsvector('english',((data ->> 'name'))));",
            ddl(SearchCompany::class.java, "mt_doc_searchcompany_idx_fts"))
        assertEquals(
            "CREATE INDEX mt_doc_searchcompany_idx_ngram_name ON documents_search_indexes.mt_doc_searchcompany USING gin " +
                "(documents_search_indexes.mt_grams_vector(data ->> 'name',FALSE));",
            ddl(SearchCompany::class.java, "mt_doc_searchcompany_idx_ngram_name"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /**
     * A weighted index over a duplicated column of type `varchar`, which a text member's column is unless `pgType` says
     * otherwise: PostgreSQL keeps `COALESCE(first_name, ''::character varying)`, and the comparison (Weasel's, and
     * weasel's after it) reads past `::text` and not past that cast, so the index is read as changed at every
     * migration. Marten 10.7.0 does the same (measured by the interop harness). Over a `text` column it is not.
     */
    @Test
    fun a_weighted_index_over_a_varchar_column_is_read_as_changed_and_over_a_text_column_is_not() {
        storeOptions {
            it.document(Achievement::class.java) { m ->
                m.duplicate("title") { f -> f.pgType("text") }.weightedFullTextIndex { w -> w.weighted("title", TextSearchWeight.A).weighted("tagline") }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(
            "CREATE INDEX mt_doc_achievement_idx_fts ON documents_search_indexes.mt_doc_achievement USING gin " +
                "((setweight(to_tsvector('english', coalesce(title, '')), 'A') || setweight(to_tsvector('english', coalesce(data ->> 'tagline', '')), 'D')));",
            ddl(Achievement::class.java, "mt_doc_achievement_idx_fts"))
        store.storage.assertDatabaseMatchesConfiguration()

        storeOptions {
            it.document(SearchUser::class.java) { m ->
                m.duplicate("firstName").weightedFullTextIndex { w -> w.weighted("firstName", TextSearchWeight.A).weighted("lastName") }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(catalogDefinition("mt_doc_searchuser_idx_fts")!!.contains("''::character varying"), catalogDefinition("mt_doc_searchuser_idx_fts"))
        assertEquals(SchemaPatchDifference.UPDATE, store.storage.createMigration().difference)
    }

    /** Marten's `FullTextIndex(configure, members)`: the index is made under `english` first, and the callback is handed what was kept. */
    @Test
    fun a_callback_on_a_member_index_is_handed_the_index_already_there() {
        storeOptions {
            it.autoCreate(AutoCreate.NONE)
            it.document(FtsDoc::class.java) { m -> m.fullTextIndex(listOf("title")).fullTextIndex(listOf("title")) { i -> i.named("mt_renamed") } }
        }
        assertEquals(listOf("mt_renamed"), fullTextIndexes(FtsDoc::class.java).map { it.name.value })

        // over other members the same call collides under english before the callback can say italian
        assertThrows(AmbiguousFullTextIndexException::class.java) {
            storeOptions {
                it.autoCreate(AutoCreate.NONE)
                it.document(FtsDoc::class.java) { m -> m.fullTextIndex(listOf("title")).fullTextIndex(listOf("body")) { i -> i.regConfig = "italian" } }
            }
            configured(FtsDoc::class.java)
        }
    }

    @Test
    fun the_same_ngram_index_twice_is_one_index_and_two_members_are_two() {
        storeOptions {
            it.document(SearchUser::class.java) { m -> m.ngramIndex("firstName").ngramIndex("firstName").ngramIndex("lastName") }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(listOf("mt_doc_searchuser_idx_ngram_firstname", "mt_doc_searchuser_idx_ngram_lastname"), ngramIndexes(SearchUser::class.java).map { it.name.value })
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten's `NgramIndex(configure)`: over what the callback says, named from it. */
    @Test
    fun an_ngram_index_over_an_expression_of_the_applications_own() {
        storeOptions {
            it.document(SearchUser::class.java) { m -> m.ngramIndex { i -> i.dataConfig = "data ->> 'lastName'" } }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(
            "CREATE INDEX mt_doc_searchuser_idx_ngram_lastname ON documents_search_indexes.mt_doc_searchuser USING gin " +
                "(documents_search_indexes.mt_grams_vector(data ->> 'lastName',FALSE));",
            ddl(SearchUser::class.java, "mt_doc_searchuser_idx_ngram_lastname"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_unaccent_setting_is_the_indexes_second_argument_and_brings_the_extension() {
        storeOptions {
            it.useNGramSearchWithUnaccent(true)
            it.document(SearchUser::class.java) { m -> m.ngramIndex("firstName") }
        }

        assertTrue(store.options.useNGramSearchWithUnaccent)
        assertEquals(listOf("unaccent"), store.options.extendedSchemaObjects.filterIsInstance<Extension>().map { it.extensionName })
        assertEquals(
            "CREATE INDEX mt_doc_searchuser_idx_ngram_firstname ON documents_search_indexes.mt_doc_searchuser USING gin " +
                "(documents_search_indexes.mt_grams_vector(data ->> 'firstName',TRUE));",
            ddl(SearchUser::class.java, "mt_doc_searchuser_idx_ngram_firstname"))

        store.storage.applyAllConfiguredChangesToDatabase()
        session.store(SearchUser(UUID.randomUUID(), "Crème brûlée", "x"))
        session.saveChanges()
        val found = session.query(SearchUser::class.java,
            "where documents_search_indexes.mt_grams_vector(d.data ->> 'firstName', true) @@ documents_search_indexes.mt_grams_query(?, true)", "creme")
        assertEquals(1, found.size, "the accents are taken off on both sides")
        store.storage.assertDatabaseMatchesConfiguration()

        // the options built again carry the setting and one extension, and without the setting none
        val again = store.options.toBuilder().build()
        assertEquals(1, again.extendedSchemaObjects.filterIsInstance<Extension>().size)
        val without = store.options.toBuilder().useNGramSearchWithUnaccent(false).build()
        assertTrue(without.extendedSchemaObjects.none { it is Extension })
        assertFalse(StoreOptions.builder(TestDataSource()).build().useNGramSearchWithUnaccent, "off by default, as in Marten")
    }

    /** Marten's `NgramIndex` writes the function under the document's own schema, where a store's functions are in the store's. */
    @Test
    fun an_ngram_index_of_a_document_in_another_schema_names_that_schemas_function() {
        storeOptions {
            it.autoCreate(AutoCreate.NONE)
            it.document(NgramElsewhere::class.java) { m -> m.ngramIndex("name") }
        }

        assertEquals(
            "CREATE INDEX mt_doc_ngramelsewhere_idx_ngram_name ON documents_search_indexes_other.mt_doc_ngramelsewhere USING gin " +
                "(documents_search_indexes_other.mt_grams_vector(data ->> 'name',FALSE));",
            ddl(NgramElsewhere::class.java, "mt_doc_ngramelsewhere_idx_ngram_name"))
    }

    /** Marten reads a member's `[FullTextIndex]` before any `[DuplicateField]`, and of a member with both only the latter. */
    @Test
    fun the_annotations_group_by_name_or_configuration_and_read_the_document() {
        storeOptions {
            it.registerDocumentType(AnnotatedSearch::class.java)
            it.registerDocumentType(OnlyDuplicatedSearch::class.java)
            it.registerDocumentType(NamedGroupSearch::class.java)
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        shouldContainIndexDefinitionFor(AnnotatedSearch::class.java, "mt_doc_annotatedsearch_idx_fts", dataConfig = "((data ->> 'summary') || ' ' || (data ->> 'title'))")
        assertTrue(fullTextIndexes(OnlyDuplicatedSearch::class.java).isEmpty(), "a member with both annotations adds no index by itself")
        assertTrue(configured(OnlyDuplicatedSearch::class.java).hasIndex("mt_doc_onlyduplicatedsearch_idx_title"))

        shouldContainIndexDefinitionFor(NamedGroupSearch::class.java, "mt_named_group", dataConfig = "((data ->> 'first') || ' ' || (data ->> 'second'))")
        shouldContainIndexDefinitionFor(NamedGroupSearch::class.java, "mt_doc_namedgroupsearch_idx_fts", dataConfig = "((data ->> 'alone'))")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun two_search_indexes_of_one_name_are_refused_when_the_store_is_built() {
        val e = assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.autoCreate(AutoCreate.NONE)
                it.document(FtsDoc::class.java) { m ->
                    m.fullTextIndex(listOf("title")) { i -> i.named("mt_same") }.ngramIndex("body") { i -> i.named("mt_same") }
                }
            }
            configured(FtsDoc::class.java)
        }
        assertTrue(e.message!!.contains("mt_same"), e.message)
    }

    @Test
    fun a_member_that_is_not_there_is_refused_when_the_store_is_built() {
        for (declare in listOf<(net.jasperfx.marten.DocumentMapping.Builder<FtsDoc>) -> Unit>(
            { it.fullTextIndex(listOf("nothing")) },
            { it.ngramIndex("nothing") },
            { it.weightedFullTextIndex { w -> w.weighted("title", TextSearchWeight.A).weighted("nothing") } },
        )) {
            val e = assertThrows(InvalidDocumentException::class.java) {
                storeOptions {
                    it.autoCreate(AutoCreate.NONE)
                    it.document(FtsDoc::class.java) { m -> declare(m) }
                }
                configured(FtsDoc::class.java)
            }
            assertTrue(e.message!!.contains("nothing"), e.message)
        }
    }
}
