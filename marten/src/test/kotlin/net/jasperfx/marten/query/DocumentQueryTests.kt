package net.jasperfx.marten.query

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.Casing
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.queries.InteropQueryAnimal
import net.jasperfx.marten.testing.queries.InteropQueryArchived
import net.jasperfx.marten.testing.queries.InteropQueryChild
import net.jasperfx.marten.testing.queries.InteropQueryColor
import net.jasperfx.marten.testing.queries.InteropQueryDeeper
import net.jasperfx.marten.testing.queries.InteropQueryDog
import net.jasperfx.marten.testing.queries.InteropQueryInner
import net.jasperfx.marten.testing.queries.InteropQuerySummary
import net.jasperfx.marten.testing.queries.InteropQueryTarget
import net.jasperfx.marten.testing.queries.InteropQueryTenanted
import net.jasperfx.marten.testing.queries.MartenLinqAnswers
import net.jasperfx.marten.testing.queries.QueryComparison
import net.jasperfx.marten.testing.queries.QueryFixtures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

private typealias T = InteropQueryTarget
private typealias C = InteropQueryChild
private typealias I = InteropQueryInner

/** A document whose stored member names need escaping in a statement. */
internal class QueryOddNames(
    var id: UUID = UUID(0L, 0L),
    @JsonProperty("it's") var quoted: String = "",
    @JsonProperty("back\\slash") var slashed: String = "",
    var plain: Int = 0,
)

/** Declared in snake case by the store's casing: the stored names are not the declared ones. */
internal class QueryCased(var id: UUID = UUID(0L, 0L), var firstName: String = "", var homeAddress: QueryCasedAddress = QueryCasedAddress())
internal class QueryCasedAddress(var postalCode: String = "", var streetNumber: Int = 0)

/**
 * The query DSL spike (issue #28): the spike's slice of Marten's LINQ, on documents the existing storage writes.
 *
 * The statements are compared with **Marten 10.7.0's own**, kept under `marten-10-linq/queries.json` as the interop
 * console printed them (`QueryDslInteropTests` in `interop` compares both runtimes live and checks that the kept
 * answers are current). What is brought together before the comparison is said on [QueryComparison].
 */
class DocumentQueryTests : OneOffConfigurationsContext("documents_query") {
    private fun seeded(): DocumentStore = storeOptions { QueryFixtures.configure(it) }.also { QueryFixtures.seed(it) }

    private fun numbers(documents: List<T>): List<Int> = documents.map { it.number }.sorted()

    // ================================================================ against Marten's kept answers

    @Test
    fun every_query_of_the_catalogue_is_the_statement_and_the_rows_marten_10_7_0_answered() {
        val store = seeded()
        val kept = MartenLinqAnswers.kept()
        val differences = ArrayList<String>()
        for ((name, query) in QueryFixtures.queries()) {
            val theirs = kept.getValue(name)
            val session = if (QueryFixtures.inTenant(name)) store.querySession(QueryFixtures.TENANT) else store.querySession()
            val ours = session.use { QueryFixtures.answer(query(it)) }

            // the kept answers hold a document as its id; whole documents are compared by the interop harness
            differences += QueryComparison.differences(name, theirs, schemaName, ours, store.serializer, idsOnly = true)
            if (ours.rows.isEmpty()) differences += "$name found nothing, which compares nothing"
        }
        assertEquals(emptyList<String>(), differences)
        assertTrue(kept.size >= 80, "the catalogue is the spike's evidence: ${kept.size} queries")
    }

    // ================================================================ the three canonical queries

    @Test
    fun a_nested_member_comparison() {
        seeded()
        val query = session.query<T>().where(T::inner / I::number gt 5)

        val expected = "select d.data from $schemaName.mt_doc_interopquerytarget as d where CAST(d.data -> 'inner' ->> 'number' as integer) > ?" // sql-gate: the expected text, compared and never run
        assertEquals(expected, query.toCommand().sql)
        assertEquals(listOf<Any?>(5), query.toCommand().parameters)
        assertEquals(listOf(4, 5, 6, 7, 8), numbers(query.toList()))
    }

    @Test
    fun a_child_collection_any() {
        seeded()
        val query = session.query<T>().where(T::children any (C::number gt 5))

        val expected = "select d.data from $schemaName.mt_doc_interopquerytarget as d where " + // sql-gate: the expected text, compared and never run
            "jsonb_path_exists(d.data, '$.children[*] ? (@.number > \$val1)', ?)"
        assertEquals(expected, query.toCommand().sql)
        assertEquals(listOf<Any?>("""{"val1":5}"""), query.toCommand().parameters)
        assertEquals(listOf(6, 7), numbers(query.toList()))
    }

    @Test
    fun a_flat_select_projection() {
        seeded()
        val query = session.query<T>().select(InteropQuerySummary::class.java, InteropQuerySummary::name from T::name, InteropQuerySummary::number from T::number)

        assertEquals("select  (jsonb_build_object('name', d.data ->> 'name') || jsonb_strip_nulls(jsonb_build_object('number', CAST(d.data ->> 'number' as integer))))  " +
            "as data from $schemaName.mt_doc_interopquerytarget as d", query.toCommand().sql)
        val rows = query.toList().map { it!! }.sortedBy { it.number }
        assertEquals(listOf("alpha" to 1, "bravo" to 2, "charlie" to 3, "delta" to 4, "echo" to 5, "foxtrot" to 6, "golf" to 7, "hotel" to 8), rows.map { it.name to it.number })
    }

    // ================================================================ naming

    /** The path a caller writes is of the names the classes declare; the statement has the stored names. */
    @Test
    fun a_renamed_member_and_a_nested_renamed_member_are_read_under_their_stored_names() {
        val store = seeded()
        assertEquals("display_name", store.serializer.jsonNames(T::class.java)["title"])
        assertEquals("zip_code", store.serializer.jsonNames(I::class.java)["zip"])

        val renamed = session.query<T>().where(T::title eq "Title 3")
        assertTrue(renamed.toCommand().sql.endsWith(" where d.data ->> 'display_name' = ?"), renamed.toCommand().sql)
        assertEquals(listOf(3), numbers(renamed.toList()))

        val nested = session.query<T>().where(T::inner / I::zip eq "zip-3")
        assertTrue(nested.toCommand().sql.endsWith(" where d.data -> 'inner' ->> 'zip_code' = ?"), nested.toCommand().sql)
        assertEquals(listOf(3), numbers(nested.toList()))

        val deep = session.query<T>().where(T::inner / I::deeper / InteropQueryDeeper::level ge 6)
        assertTrue(deep.toCommand().sql.endsWith(" where CAST(d.data -> 'inner' -> 'deeper' ->> 'level' as integer) >= ?"), deep.toCommand().sql)
    }

    /** The same paths under another casing of the store: the caller's code does not change, the statement does. */
    @Test
    fun the_stored_names_follow_the_stores_casing() {
        storeOptions { it.serialization { s -> s.casing(Casing.SNAKE_CASE) } }
        val id = UUID.randomUUID()
        session.store(QueryCased(id, "Ada", QueryCasedAddress("AB1", 7)))
        session.saveChanges()

        val byName = session.query<QueryCased>().where(QueryCased::firstName eq "Ada")
        assertTrue(byName.toCommand().sql.endsWith(" where d.data ->> 'first_name' = ?"), byName.toCommand().sql)
        assertEquals(listOf(id), byName.toList().map { it.id })

        val nested = session.query<QueryCased>().where(QueryCased::homeAddress / QueryCasedAddress::streetNumber gt 5)
        assertTrue(nested.toCommand().sql.endsWith(" where CAST(d.data -> 'home_address' ->> 'street_number' as integer) > ?"), nested.toCommand().sql)
        assertEquals(listOf(id), nested.toList().map { it.id })
    }

    /** The string form names the same member: a path of declared names, as a mapping takes for an index. */
    @Test
    fun a_member_named_by_a_string_path_is_the_same_statement() {
        seeded()
        val typed = session.query<T>().where(T::inner / I::zip eq "zip-3").toCommand()
        val byString = session.query<T>().where(Members.string(T::class.java, "inner.zip").eq("zip-3")).toCommand()
        assertEquals(typed.sql, byString.sql)
        assertEquals(typed.parameters, byString.parameters)

        val number = session.query<T>().where(Members.comparable(T::class.java, "inner.number", Int::class.javaObjectType).gt(5))
        assertEquals(listOf(4, 5, 6, 7, 8), numbers(number.toList()))

        val any = session.query<T>().where(
            Members.collection(T::class.java, "children", C::class.java).any(Members.comparable(C::class.java, "number", Int::class.javaObjectType).gt(5)))
        assertEquals(listOf(6, 7), numbers(any.toList()))
    }

    @Test
    fun a_path_that_names_no_member_is_refused_with_the_names_the_class_declares() {
        seeded()
        val e = assertThrows(InvalidDocumentException::class.java) {
            session.query<T>().where(Members.string(T::class.java, "inner.postcode").eq("x")).toCommand()
        }
        assertTrue(e.message!!.contains("has no member 'postcode' (it has deeper, name, number, zip)"), e.message)
    }

    // ================================================================ values

    /** A value never reaches the statement's text: it is bound. */
    @Test
    fun a_value_is_a_bound_parameter_whatever_it_holds() {
        seeded()
        val hostile = "x' or 1=1 --"
        val query = session.query<T>().where(T::name eq hostile)
        assertFalse(query.toCommand().sql.contains("1=1"), query.toCommand().sql)
        assertEquals(listOf<Any?>(hostile), query.toCommand().parameters)
        assertEquals(emptyList<T>(), query.toList())

        val inAny = session.query<T>().where(T::children any (C::name eq "x\"}] or 1=1"))
        assertFalse(inAny.toCommand().sql.contains("1=1"), inAny.toCommand().sql)
        assertEquals(emptyList<T>(), inAny.toList())

        val inPath = session.query<T>().where(T::children any ((C::number gt 0) or (C::name eq "') || true || ('")))
        assertFalse(inPath.toCommand().sql.contains("true"), inPath.toCommand().sql)
        assertEquals(listOf(1, 2, 3, 5, 6, 7), numbers(inPath.toList()))
    }

    /** A stored name is written as an escaped literal. */
    @Test
    fun a_stored_name_with_a_quote_or_a_backslash_is_escaped() {
        storeOptions { it.registerDocumentType(QueryOddNames::class.java) }
        val id = UUID.randomUUID()
        session.store(QueryOddNames(id, "q", "s", 1), QueryOddNames(UUID.randomUUID(), "other", "other", 2))
        session.saveChanges()

        val quoted = session.query<QueryOddNames>().where(QueryOddNames::quoted eq "q")
        assertTrue(quoted.toCommand().sql.endsWith(" where d.data ->> 'it''s' = ?"), quoted.toCommand().sql)
        assertEquals(listOf(id), quoted.toList().map { it.id })

        val slashed = session.query<QueryOddNames>().where(QueryOddNames::slashed eq "s")
        assertEquals(listOf(id), slashed.toList().map { it.id })
    }

    /** The wildcards of a LIKE in the caller's text are text: Marten's `EscapeValue`. */
    @Test
    fun the_text_of_a_like_is_escaped() {
        seeded()
        assertEquals(listOf<Any?>("100\\%\\_%"), session.query<T>().where(T::name startsWith "100%_").toCommand().parameters)
        assertEquals(emptyList<T>(), session.query<T>().where(T::name contains "%").toList())
        assertEquals(listOf(3), numbers(session.query<T>().where(T::name contains "arl").toList()))
    }

    /**
     * Kotlin's `eq` takes any value, because a property reference is covariant in its type; the value is checked
     * against the member when the query is built, and the message names types, never the value.
     */
    @Test
    fun a_value_of_another_type_than_the_member_is_refused_when_the_query_is_built() {
        seeded()
        val wrong: Any = "not a number, and secret"
        val e = assertThrows(IllegalArgumentException::class.java) { session.query<T>().where(T::number eq wrong).toCommand() }
        assertTrue(e.message!!.contains("number") && e.message!!.contains("String"), e.message)
        assertFalse(e.message!!.contains("secret"), e.message)

        assertThrows(IllegalArgumentException::class.java) { session.query<T>().where(T::children any (C::number eq wrong)).toCommand() }
        assertThrows(IllegalArgumentException::class.java) { session.query<T>().where(T::number isOneOf listOf(1, "two")).toCommand() }
    }

    @Test
    fun an_int_is_taken_for_a_long_a_double_and_a_decimal_member() {
        seeded()
        assertEquals(listOf(4, 5, 6, 7, 8), numbers(session.query<T>().where(Members.path(T::class.java, "long", Any::class.java).eq(4_000_000_000L).or(T::long gt 4_000_000_000L)).toList()))
        assertEquals(listOf(2), numbers(session.query<T>().where(Members.path(T::class.java, "ratio", Any::class.java).eq(3)).toList()))
        assertEquals(listOf(2), numbers(session.query<T>().where(Members.path(T::class.java, "amount", Any::class.java).eq(5)).toList()))
    }

    // ================================================================ the Java front door, from Kotlin

    /**
     * The method-reference factory is Java's. A Kotlin lambda or a Kotlin reference handed to it names a method the
     * Kotlin compiler made; it is refused when the query is built, never read as a member of that name.
     */
    @Test
    fun a_lambda_or_a_kotlin_reference_handed_to_the_java_factory_is_refused() {
        seeded()
        val lambda = Members.member(StringGetter<T> { it.name })
        val e = assertThrows(IllegalArgumentException::class.java) { session.query<T>().where(lambda.eq("alpha")).toCommand() }
        assertTrue(e.message!!.contains("method reference"), e.message)

        val reference = Members.member(StringGetter(T::name))
        assertThrows(IllegalArgumentException::class.java) { session.query<T>().where(reference.eq("alpha")).toCommand() }
    }

    // ================================================================ what the slice leaves out is refused, not guessed

    @Test
    fun a_shape_outside_the_slice_is_refused_and_never_written_as_sql_nobody_compared() {
        seeded()
        val nestedAny = assertThrows(UnsupportedOperationException::class.java) {
            session.query<T>().where(T::children any (C::name startsWith "child")).toCommand()
        }
        assertTrue(nestedAny.message!!.contains("FINDINGS"), nestedAny.message)
        assertThrows(UnsupportedOperationException::class.java) { session.query<T>().select(T::children).toCommand() }
        assertThrows(IllegalArgumentException::class.java) { session.query<T>().orderBy(T::children.asc()).toCommand() }
    }

    // ================================================================ a query is a value

    @Test
    fun a_query_is_immutable_and_runs_again() {
        seeded()
        val base = session.query<T>().where(T::number gt 2)
        val narrowed = base.where(T::name eq "charlie")
        assertEquals(listOf(3, 4, 5, 6, 7, 8), numbers(base.toList()))
        assertEquals(listOf(3), numbers(narrowed.toList()))
        assertEquals(listOf(3, 4, 5, 6, 7, 8), numbers(base.toList()))
        assertEquals(listOf(3, 4), base.orderBy(T::number.asc()).take(2).toList().map { it.number })
        assertEquals(listOf(8, 7), base.orderBy(T::number.desc()).take(2).toList().map { it.number })
        assertEquals(listOf(6, 5), base.orderBy(T::number.desc()).skip(2).take(2).toList().map { it.number })
    }

    // ================================================================ documents are read as a load reads them

    @Test
    fun a_query_in_an_identity_session_answers_the_document_the_session_holds() {
        val store = seeded()
        store.identitySession().use { identity ->
            val loaded = identity.load(T::class.java, UUID.fromString("10000000-0000-0000-0000-000000000003"))
            val found = identity.query<T>().where(T::number eq 3).toList().single()
            assertSame(loaded, found)
        }
        store.lightweightSession().use { lightweight ->
            val first = lightweight.query<T>().where(T::number eq 3).toList().single()
            val second = lightweight.query<T>().where(T::number eq 3).toList().single()
            assertTrue(first !== second)
        }
    }

    @Test
    fun a_query_reads_only_the_sessions_tenant() {
        val store = seeded()
        store.querySession("red").use { red -> assertEquals(listOf(1, 2, 3), red.query<InteropQueryTenanted>().toList().map { it.number }.sorted()) }
        store.querySession("blue").use { blue ->
            assertEquals(listOf(11, 12, 13), blue.query<InteropQueryTenanted>().toList().map { it.number }.sorted())
            assertEquals(listOf(12, 13), blue.query<InteropQueryTenanted>().where(InteropQueryTenanted::number gt 11).toList().map { it.number }.sorted())
        }
        assertEquals(emptyList<InteropQueryTenanted>(), session.query<InteropQueryTenanted>().toList(), "the default tenant has none")
    }

    @Test
    fun a_query_leaves_out_the_soft_deleted_and_reads_each_class_of_a_hierarchy() {
        seeded()
        assertEquals(listOf(1, 2, 4), session.query<InteropQueryArchived>().toList().map { it.number }.sorted())

        val animals = session.query<InteropQueryAnimal>().toList()
        assertEquals(listOf(InteropQueryAnimal::class.java, InteropQueryAnimal::class.java, InteropQueryDog::class.java, InteropQueryDog::class.java),
            animals.sortedBy { it.id.toString() }.map { it.javaClass })
        val dogs: List<InteropQueryDog> = session.query<InteropQueryDog>().where(InteropQueryDog::legs gt 3).toList()
        assertEquals(listOf("Rex"), dogs.map { it.name })
    }

    // ================================================================ enums

    @Test
    fun an_enum_is_compared_as_the_store_keeps_it() {
        storeOptions { QueryFixtures.configure(it).serialization { s -> s.enumStorage(EnumStorage.AS_STRING) } }.also { QueryFixtures.seed(it) }
        val query = session.query<T>().where(T::color eq InteropQueryColor.Green)
        assertTrue(query.toCommand().sql.endsWith(" where d.data ->> 'color' = ?"), query.toCommand().sql)
        assertEquals(listOf<Any?>("Green"), query.toCommand().parameters)
        assertEquals(listOf(1, 4, 7), numbers(query.toList()))
        assertEquals(listOf(2, 3, 5, 7), numbers(session.query<T>().where(T::children any (C::color eq InteropQueryColor.Blue)).toList()))
    }
}
