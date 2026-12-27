package net.jasperfx.marten.testing.queries

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.query.DocumentQuery
import net.jasperfx.marten.query.ProjectedQuery
import net.jasperfx.marten.query.QueryCommand
import net.jasperfx.marten.query.any
import net.jasperfx.marten.query.asc
import net.jasperfx.marten.query.contains
import net.jasperfx.marten.query.desc
import net.jasperfx.marten.query.div
import net.jasperfx.marten.query.endsWith
import net.jasperfx.marten.query.eq
import net.jasperfx.marten.query.from
import net.jasperfx.marten.query.ge
import net.jasperfx.marten.query.gt
import net.jasperfx.marten.query.isFalse
import net.jasperfx.marten.query.isNotEmpty
import net.jasperfx.marten.query.isNotNull
import net.jasperfx.marten.query.isNull
import net.jasperfx.marten.query.isOneOf
import net.jasperfx.marten.query.isTrue
import net.jasperfx.marten.query.le
import net.jasperfx.marten.query.lt
import net.jasperfx.marten.query.ne
import net.jasperfx.marten.query.query
import net.jasperfx.marten.query.startsWith
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// The documents of the query DSL spike (#28): the JVM twins of the interop console's InteropQuery* classes
// (interop/dotnet/MartenInterop/Program.Linq.cs). The stored names are the JVM's default names, which are the names
// the .NET store writes under Casing.CamelCase; one member of the document and one of its nested object are
// renamed, on both sides.

private val NO_ID = UUID(0L, 0L)

enum class InteropQueryColor { Red, Green, Blue }

class InteropQueryDeeper(var level: Int = 0)

class InteropQueryInner(
    var number: Int = 0,
    var name: String = "",
    @JsonProperty("zip_code") var zip: String = "",
    var deeper: InteropQueryDeeper = InteropQueryDeeper(),
)

class InteropQueryChild(
    var number: Int = 0,
    var name: String = "",
    var color: InteropQueryColor = InteropQueryColor.Red,
    var flag: Boolean = false,
)

class InteropQueryTarget(
    var id: UUID = NO_ID,
    var number: Int = 0,
    var long: Long = 0L,
    var ratio: Double = 0.0,
    var amount: BigDecimal = BigDecimal.ZERO,
    var flag: Boolean = false,
    var nullableFlag: Boolean? = null,
    var name: String = "",
    var nickname: String? = null,
    @JsonProperty("display_name") var title: String = "",
    var color: InteropQueryColor = InteropQueryColor.Red,
    var nullableNumber: Int? = null,
    var otherId: UUID = NO_ID,
    var happenedAt: OffsetDateTime = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
    var inner: InteropQueryInner = InteropQueryInner(),
    var spare: InteropQueryInner? = null,
    var children: List<InteropQueryChild> = emptyList(),
    var tags: List<String> = emptyList(),
    var numbers: List<Int> = emptyList(),
)

/** What the flat projection is read into. */
class InteropQuerySummary(var name: String = "", var number: Int = 0)

/** A projection of a renamed member, a renamed nested member and a member three levels down. */
class InteropQueryLabel(var title: String = "", var zip: String = "", var level: Int = 0)

/** A projection with two members that may be null and one that may not. */
class InteropQueryNullable(var nickname: String? = null, var nullableNumber: Int? = null, var number: Int = 0)

/** Conjoined tenancy. */
class InteropQueryTenanted(var id: UUID = NO_ID, var number: Int = 0)

/** Soft-deleted. */
class InteropQueryArchived(var id: UUID = NO_ID, var number: Int = 0)

/** A hierarchy. */
open class InteropQueryAnimal(var id: UUID = NO_ID, var legs: Int = 0)

class InteropQueryDog(id: UUID = NO_ID, legs: Int = 0, var name: String = "") : InteropQueryAnimal(id, legs)

/** Conjoined tenancy and soft-deleted at once. */
class InteropQueryBoth(var id: UUID = NO_ID, var number: Int = 0)

/** A hierarchy under conjoined tenancy and soft deletes. */
open class InteropQueryShape(var id: UUID = NO_ID, var sides: Int = 0)

class InteropQueryCircle(id: UUID = NO_ID, sides: Int = 0, var radius: Int = 0) : InteropQueryShape(id, sides)

private typealias T = InteropQueryTarget
private typealias C = InteropQueryChild
private typealias I = InteropQueryInner

/** What a query of the catalogue answers, whichever kind it is. */
class QueryAnswer(val command: QueryCommand, val rows: List<Any?>)

object QueryFixtures {
    /** The document types, with the mappings the console's `OpenQueryStore` gives them. */
    @JvmStatic
    fun configure(options: StoreOptions.Builder): StoreOptions.Builder = options
        .registerDocumentType(InteropQueryTarget::class.java)
        .document(InteropQueryTenanted::class.java) { it.multiTenanted() }
        .document(InteropQueryArchived::class.java) { it.softDeleted() }
        .document(InteropQueryAnimal::class.java) { it.addSubClass(InteropQueryDog::class.java) }
        .document(InteropQueryBoth::class.java) { it.multiTenanted().softDeleted() }
        .document(InteropQueryShape::class.java) { it.multiTenanted().softDeleted().addSubClass(InteropQueryCircle::class.java) }

    /** Document [i] of the eight: the console's `LinqTarget(i)`. */
    @JvmStatic
    fun target(i: Int): InteropQueryTarget = InteropQueryTarget(
        id = UUID.fromString("10000000-0000-0000-0000-00000000000$i"),
        number = i,
        long = i * 1_000_000_000L,
        ratio = i * 1.5,
        amount = BigDecimal("2.5").multiply(BigDecimal(i)),
        flag = i % 3 != 0,
        nullableFlag = if (i % 3 == 0) null else i % 2 == 0,
        name = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel")[i - 1],
        nickname = if (i % 2 == 0) null else "nick $i",
        title = "Title $i",
        color = InteropQueryColor.entries[i % 3],
        nullableNumber = if (i % 3 == 0) null else i * 10,
        otherId = UUID.fromString("00000000-0000-0000-0000-00000000000$i"),
        happenedAt = OffsetDateTime.of(2026, i, 15, 12, 0, 0, 0, ZoneOffset.UTC),
        inner = InteropQueryInner(i + 2, "inner $i", "zip-$i", InteropQueryDeeper(i * 2)),
        spare = if (i % 4 == 0) InteropQueryInner(i, "spare $i", "spare-$i") else null,
        children = (0 until i % 4).map { c -> InteropQueryChild(i + c, "child ${i + c}", InteropQueryColor.entries[(i + c) % 3], (i + c) % 2 == 0) },
        tags = (0 until i % 3).map { t -> "tag-${i + t}" },
        numbers = listOf(i, i * 2, 7 - i),
    )

    /** The documents every query of the catalogue runs over: the console's `LinqSeed`, written by the JVM's storage. */
    @JvmStatic
    fun seed(store: DocumentStore) {
        store.lightweightSession().use { session ->
            for (i in 1..8) session.store(target(i))
            for (i in 1..4) session.store(InteropQueryArchived(UUID.fromString("30000000-0000-0000-0000-00000000000$i"), i))
            session.store(InteropQueryAnimal(UUID.fromString("40000000-0000-0000-0000-000000000001"), 2))
            session.store(InteropQueryAnimal(UUID.fromString("40000000-0000-0000-0000-000000000002"), 6))
            session.store(InteropQueryDog(UUID.fromString("40000000-0000-0000-0000-000000000003"), 4, "Rex"))
            session.store(InteropQueryDog(UUID.fromString("40000000-0000-0000-0000-000000000004"), 3, "Tripod"))
            session.saveChanges()
            session.delete(InteropQueryArchived::class.java, UUID.fromString("30000000-0000-0000-0000-000000000003"))
            session.saveChanges()
        }
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { session ->
            val offset = if (tenant == "red") 0 else 10
            for (i in 1..3) session.store(InteropQueryTenanted(UUID.fromString("20000000-0000-0000-0000-00000000000$i"), i + offset))
            for (i in 1..4) session.store(InteropQueryBoth(UUID.fromString("50000000-0000-0000-0000-00000000000$i"), i + offset))
            session.store(InteropQueryShape(UUID.fromString("60000000-0000-0000-0000-000000000001"), 3 + offset))
            session.store(InteropQueryShape(UUID.fromString("60000000-0000-0000-0000-000000000002"), 4 + offset))
            for (i in 3..5) session.store(InteropQueryCircle(UUID.fromString("60000000-0000-0000-0000-00000000000$i"), offset, i + offset))
            session.saveChanges()
            session.delete(InteropQueryBoth::class.java, UUID.fromString("50000000-0000-0000-0000-000000000003"))
            session.delete(InteropQueryShape::class.java, UUID.fromString("60000000-0000-0000-0000-000000000002"))
            session.delete(InteropQueryShape::class.java, UUID.fromString("60000000-0000-0000-0000-000000000005"))
            session.saveChanges()
        }
    }

    /** The tenant the queries on the conjoined types run under. */
    const val TENANT = "red"

    /** True for a query over a conjoined type, which runs in [TENANT]; every other runs in the default tenant. */
    @JvmStatic
    fun inTenant(name: String): Boolean = name.startsWith("tenanted-") || name.startsWith("both-") || name.startsWith("shape-") || name.startsWith("circle-")

    /** True when the rows of the query [name] come in an order the query asks for. */
    @JvmStatic
    fun ordered(name: String): Boolean = name.startsWith("order-by") || name == "take" || name == "where-order-take-skip"

    /** Runs [query], a [DocumentQuery] or a [ProjectedQuery]: its statement and its rows. */
    @JvmStatic
    fun answer(query: Any): QueryAnswer = when (query) {
        is DocumentQuery<*> -> QueryAnswer(query.toCommand(), query.toList())
        is ProjectedQuery<*> -> QueryAnswer(query.toCommand(), query.toList())
        else -> throw IllegalArgumentException("Not a query: ${query.javaClass.name}")
    }

    private fun q(build: (QuerySession) -> Any): (QuerySession) -> Any = build

    /**
     * The queries of the spike by name, in the Kotlin form: the names are the keys of the console's `LinqQueries`,
     * each the same query in C#. A new map each call.
     */
    @JvmStatic
    fun queries(): Map<String, (QuerySession) -> Any> = linkedMapOf(
        // the three canonical queries
        "nested-gt" to q { s -> s.query<T>().where(T::inner / I::number gt 5) },
        "any-gt" to q { s -> s.query<T>().where(T::children any (C::number gt 5)) },
        "select-flat" to q { s -> s.query<T>().select(InteropQuerySummary::class.java, InteropQuerySummary::name from T::name, InteropQuerySummary::number from T::number) },

        // no filter at all
        "all" to q { s -> s.query<T>() },

        // comparisons on each kind of member
        "int-eq" to q { s -> s.query<T>().where(T::number eq 3) },
        "int-ne" to q { s -> s.query<T>().where(T::number ne 3) },
        "int-ge" to q { s -> s.query<T>().where(T::number ge 3) },
        "int-lt" to q { s -> s.query<T>().where(T::number lt 3) },
        "int-le" to q { s -> s.query<T>().where(T::number le 3) },
        "long-gt" to q { s -> s.query<T>().where(T::long gt 3000000000L) },
        "double-gt" to q { s -> s.query<T>().where(T::ratio gt 2.5) },
        "decimal-gt" to q { s -> s.query<T>().where(T::amount gt BigDecimal("7.5")) },
        "string-eq" to q { s -> s.query<T>().where(T::name eq "charlie") },
        "string-ne" to q { s -> s.query<T>().where(T::name ne "charlie") },
        "string-gt" to q { s -> s.query<T>().where(T::name gt "charlie") },
        "bool-member" to q { s -> s.query<T>().where(T::flag.isTrue()) },
        "bool-not" to q { s -> s.query<T>().where(!T::flag.isTrue()) },
        "bool-eq-true" to q { s -> s.query<T>().where(T::flag eq true) },
        "bool-eq-false" to q { s -> s.query<T>().where(T::flag eq false) },
        "nullable-bool-eq-true" to q { s -> s.query<T>().where(T::nullableFlag eq true) },
        "nullable-bool-ne-true" to q { s -> s.query<T>().where(T::nullableFlag ne true) },
        "enum-eq" to q { s -> s.query<T>().where(T::color eq InteropQueryColor.Green) },
        "enum-ne" to q { s -> s.query<T>().where(T::color ne InteropQueryColor.Green) },
        "guid-eq" to q { s -> s.query<T>().where(T::otherId eq UUID.fromString("00000000-0000-0000-0000-000000000003")) },
        "id-eq" to q { s -> s.query<T>().where(T::id eq UUID.fromString("10000000-0000-0000-0000-000000000003")) },
        "date-gt" to q { s -> s.query<T>().where(T::happenedAt gt OffsetDateTime.of(2026, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC)) },
        "null-eq" to q { s -> s.query<T>().where(T::nullableNumber.isNull()) },
        "null-ne" to q { s -> s.query<T>().where(T::nullableNumber.isNotNull()) },
        "nullable-gt" to q { s -> s.query<T>().where(T::nullableNumber gt 20) },
        "string-null" to q { s -> s.query<T>().where(T::nickname eq null) },
        "child-document-null" to q { s -> s.query<T>().where(T::spare.isNull()) },
        "child-document-not-null" to q { s -> s.query<T>().where(T::spare.isNotNull()) },

        // naming: a renamed member, a nested member, a renamed nested member, three levels
        "renamed-eq" to q { s -> s.query<T>().where(T::title eq "Title 3") },
        "nested-string-eq" to q { s -> s.query<T>().where(T::inner / I::name eq "inner 3") },
        "nested-renamed-eq" to q { s -> s.query<T>().where(T::inner / I::zip eq "zip-3") },
        "three-levels-ge" to q { s -> s.query<T>().where(T::inner / I::deeper / InteropQueryDeeper::level ge 6) },

        // boolean logic
        "and" to q { s -> s.query<T>().where((T::number gt 2) and (T::name eq "charlie")) },
        "or" to q { s -> s.query<T>().where((T::number gt 6) or (T::name eq "charlie")) },
        "and-or" to q { s -> s.query<T>().where((T::number gt 2) and ((T::name eq "charlie") or (T::name eq "delta"))) },
        "and-three" to q { s -> s.query<T>().where((T::number gt 2) and (T::number lt 7) and T::flag.isTrue()) },
        "not-compare" to q { s -> s.query<T>().where(!(T::number gt 3)) },
        "not-and" to q { s -> s.query<T>().where(!((T::number gt 3) and T::flag.isTrue())) },
        "two-wheres" to q { s -> s.query<T>().where(T::number gt 2).where(T::name eq "charlie") },

        // membership
        "is-one-of" to q { s -> s.query<T>().where(T::number isOneOf listOf(1, 3, 5)) },
        "string-is-one-of" to q { s -> s.query<T>().where(T::name isOneOf listOf("alpha", "charlie")) },

        // strings
        "starts-with" to q { s -> s.query<T>().where(T::name startsWith "ch") },
        "ends-with" to q { s -> s.query<T>().where(T::name endsWith "lie") },
        "contains" to q { s -> s.query<T>().where(T::name contains "arl") },

        // child collections: each strategy of Marten's ChildCollectionWhereClause
        "any-eq" to q { s -> s.query<T>().where(T::children any (C::number eq 5)) },
        "any-eq-string" to q { s -> s.query<T>().where(T::children any (C::name eq "child 5")) },
        "any-and-eq" to q { s -> s.query<T>().where(T::children any ((C::number eq 5) and (C::name eq "child 5"))) },
        "any-mixed-and" to q { s -> s.query<T>().where(T::children any ((C::number gt 4) and (C::name eq "child 5"))) },
        "any-or-eq" to q { s -> s.query<T>().where(T::children any ((C::number eq 5) or (C::name eq "child 2"))) },
        "any-or-mixed" to q { s -> s.query<T>().where(T::children any ((C::number gt 7) or (C::name eq "child 2"))) },
        "any-ge-and-lt" to q { s -> s.query<T>().where(T::children any ((C::number ge 5) and (C::number lt 7))) },
        "any-enum-eq" to q { s -> s.query<T>().where(T::children any (C::color eq InteropQueryColor.Blue)) },
        "any-bool" to q { s -> s.query<T>().where(T::children any C::flag.isTrue()) },
        "any-ne" to q { s -> s.query<T>().where(T::children any (C::number ne 5)) },
        "any-no-predicate" to q { s -> s.query<T>().where(T::children.isNotEmpty()) },
        "any-and-outer" to q { s -> s.query<T>().where((T::number gt 2) and (T::children any (C::number gt 5))) },
        "not-any-gt" to q { s -> s.query<T>().where(!(T::children any (C::number gt 5))) },
        "not-any-eq" to q { s -> s.query<T>().where(!(T::children any (C::number eq 5))) },

        // value collections
        "tags-contains" to q { s -> s.query<T>().where(T::tags contains "tag-3") },
        "numbers-contains" to q { s -> s.query<T>().where(T::numbers contains 6) },

        // projections
        "select-flat-where" to q { s ->
            s.query<T>().where(T::number gt 3)
                .select(InteropQuerySummary::class.java, InteropQuerySummary::name from T::name, InteropQuerySummary::number from T::number)
        },
        "select-renamed-nested" to q { s ->
            s.query<T>().select(InteropQueryLabel::class.java, InteropQueryLabel::title from T::title, InteropQueryLabel::zip from (T::inner / I::zip),
                InteropQueryLabel::level from (T::inner / I::deeper / InteropQueryDeeper::level))
        },
        "select-nullable" to q { s ->
            s.query<T>().select(InteropQueryNullable::class.java, InteropQueryNullable::nickname from T::nickname,
                InteropQueryNullable::nullableNumber from T::nullableNumber, InteropQueryNullable::number from T::number)
        },
        "select-scalar-string" to q { s -> s.query<T>().select(T::name) },
        "select-scalar-int" to q { s -> s.query<T>().select(T::number) },
        "select-scalar-nested" to q { s -> s.query<T>().select(T::inner / I::number) },

        // ordering and paging
        "order-by" to q { s -> s.query<T>().orderBy(T::number.asc()) },
        "order-by-desc" to q { s -> s.query<T>().orderBy(T::number.desc()) },
        "order-by-string" to q { s -> s.query<T>().orderBy(T::name.asc()) },
        "order-by-nested-then" to q { s -> s.query<T>().orderBy((T::inner / I::number).asc(), T::name.desc()) },
        "where-order-take-skip" to q { s -> s.query<T>().where(T::number gt 1).orderBy(T::number.asc()).skip(2).take(3) },
        "take" to q { s -> s.query<T>().orderBy(T::number.asc()).take(2) },

        // the filters Marten adds: tenancy, soft deletes, a hierarchy
        "tenanted-all" to q { s -> s.query<InteropQueryTenanted>() },
        "tenanted-where" to q { s -> s.query<InteropQueryTenanted>().where(InteropQueryTenanted::number gt 1) },
        "tenanted-and" to q { s -> s.query<InteropQueryTenanted>().where((InteropQueryTenanted::number gt 1) and (InteropQueryTenanted::number lt 3)) },
        "archived-all" to q { s -> s.query<InteropQueryArchived>() },
        "archived-where" to q { s -> s.query<InteropQueryArchived>().where(InteropQueryArchived::number gt 1) },
        "archived-or" to q { s -> s.query<InteropQueryArchived>().where((InteropQueryArchived::number gt 5) or (InteropQueryArchived::number lt 2)) },
        "archived-and" to q { s -> s.query<InteropQueryArchived>().where((InteropQueryArchived::number gt 1) and (InteropQueryArchived::number lt 4)) },
        "animal-all" to q { s -> s.query<InteropQueryAnimal>() },
        "animal-where" to q { s -> s.query<InteropQueryAnimal>().where(InteropQueryAnimal::legs gt 2) },
        "dog-all" to q { s -> s.query<InteropQueryDog>() },
        "dog-where" to q { s -> s.query<InteropQueryDog>().where(InteropQueryDog::name eq "Rex") },
        "dog-and" to q { s -> s.query<InteropQueryDog>().where((InteropQueryDog::name eq "Rex") and (InteropQueryDog::legs gt 3)) },
        "dog-or" to q { s -> s.query<InteropQueryDog>().where((InteropQueryDog::name eq "Rex") or (InteropQueryDog::legs gt 3)) },
        "both-all" to q { s -> s.query<InteropQueryBoth>() },
        "both-where" to q { s -> s.query<InteropQueryBoth>().where(InteropQueryBoth::number gt 1) },
        "both-and" to q { s -> s.query<InteropQueryBoth>().where((InteropQueryBoth::number gt 1) and (InteropQueryBoth::number lt 4)) },
        "both-or" to q { s -> s.query<InteropQueryBoth>().where((InteropQueryBoth::number gt 3) or (InteropQueryBoth::number lt 2)) },
        "shape-all" to q { s -> s.query<InteropQueryShape>() },
        "shape-where" to q { s -> s.query<InteropQueryShape>().where(InteropQueryShape::sides gt 1) },
        "circle-all" to q { s -> s.query<InteropQueryCircle>() },
        "circle-where" to q { s -> s.query<InteropQueryCircle>().where(InteropQueryCircle::radius gt 3) },
        "circle-and" to q { s -> s.query<InteropQueryCircle>().where((InteropQueryCircle::radius gt 3) and (InteropQueryCircle::radius lt 9)) },
        "circle-or" to q { s -> s.query<InteropQueryCircle>().where((InteropQueryCircle::radius gt 3) or (InteropQueryCircle::sides gt 5)) },
    )
}
