@file:OptIn(ProposedQueryApi::class)

package net.jasperfx.marten.query.shapes

import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.query.*
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// The JVM twins, as far as the shapes need them, of the documents the shared LINQ compliance suites query
// (JasperFx.Events.ComplianceTests, `LinqComplianceDocuments.cs`).

enum class Color { RED, GREEN, BLUE }

class Inner(var number: Int = 0, var name: String = "")

class Grandchild(var name: String = "")

class Child(
    var name: String = "", var number: Int = 0, var active: Boolean = false,
    var tags: List<String> = emptyList(), var grandchildren: List<Grandchild> = emptyList(),
)

class Doc(
    var id: UUID = UUID(0, 0), var number: Int = 0, var other: Int = 0, var long: Long = 0, var double: Double = 0.0,
    var decimal: BigDecimal = BigDecimal.ZERO, var string: String? = null, var another: String? = null, var flag: Boolean = false,
    var color: Color = Color.RED, var nullableNumber: Int? = null,
    var date: LocalDateTime = LocalDateTime.MIN, var dateOffset: OffsetDateTime = OffsetDateTime.MIN, var day: LocalDate = LocalDate.MIN,
    var time: LocalTime = LocalTime.MIN, var duration: Duration = Duration.ZERO,
    var inner: Inner? = null, var children: List<Child> = emptyList(), var tags: List<String> = emptyList(),
    var numbers: List<Int> = emptyList(), var grid: List<List<Int>> = emptyList(),
)

class Customer(var id: UUID = UUID(0, 0), var name: String = "", var region: String = "")

class Order(
    var id: UUID = UUID(0, 0), var customerId: UUID = UUID(0, 0), var parentId: UUID? = null, var number: Int = 0,
    var total: BigDecimal = BigDecimal.ZERO, var status: String = "",
)

class NameAndNumber(var name: String? = null, var number: Int = 0)

class ColorStats(var color: Color? = null, var count: Long = 0, var total: Int = 0)

class OrderLine(var number: Int = 0, var customer: String? = null)

/** What a shape is written over: a query of each document type. */
class Sources(session: QuerySession) {
    val targets: DocumentQuery<Doc> = session.query<Doc>()
    val orders: DocumentQuery<Order> = session.query<Order>()
    val customers: DocumentQuery<Customer> = session.query<Customer>()
}

/** What became of a shape: see `docs/spikes/query-dsl/LINQ_TRANSLATION.md`. */
enum class ShapeState {
    /** In the spike's slice: it builds a statement. */
    BUILT,

    /** A form the built API has, on a member kind or a combination the slice's compiler refuses. */
    OUTSIDE_SLICE,

    /** A form the spike proposes and did not build ([ProposedQueryApi]): refused at the call. */
    PROPOSED,
}

class LinqShape(val id: String, val state: ShapeState, val write: (Sources) -> Any?)

private fun built(id: String, write: Sources.() -> Any?) = LinqShape(id, ShapeState.BUILT, write)

private fun outside(id: String, write: Sources.() -> Any?) = LinqShape(id, ShapeState.OUTSIDE_SLICE, write)

private fun proposed(id: String, write: Sources.() -> Any?) = LinqShape(id, ShapeState.PROPOSED, write)

/**
 * Every C# query shape of the nine shared `Linq*Compliance` suites that has a JVM form, written in the Kotlin form
 * of the API. **One shape a line, the id first:** `docs/spikes/query-dsl/translation/generate.py` reads these lines
 * (and the Java ones in `marten-javac-it`) into the translation table, so the table shows code that compiles.
 */
object KotlinLinqShapes {
    private val pivot = LocalDateTime.of(2026, 1, 4, 10, 0)
    private val boundary = OffsetDateTime.of(2026, 8, 1, 13, 0, 0, 0, ZoneOffset.UTC)
    private val someDay = LocalDate.of(2026, 1, 8)
    private val someId = UUID(0, 3)

    val all: List<LinqShape> = listOf(
        built("W01") { targets.where(Doc::number gt 5) },
        built("W02") { targets.where(Doc::string eq "a") },
        built("W03") { targets.where(Doc::string gt "a") },
        built("W04") { targets.where(Doc::flag.isTrue()) },
        built("W05") { targets.where(!Doc::flag.isTrue()) },
        built("W06") { targets.where(Doc::flag eq true) },
        built("W07") { targets.where(Doc::color eq Color.BLUE) },
        built("W08") { targets.where(Doc::id eq someId) },
        built("W09") { targets.where(Doc::inner / Inner::number gt 5) },
        built("W10") { targets.where((Doc::number gt 2) and ((Doc::string eq "a") or (Doc::string eq "b"))) },
        built("W11") { targets.where(!((Doc::number gt 3) and Doc::flag.isTrue())) },
        built("W12") { targets.where(Doc::nullableNumber.isNull()) },
        built("W13") { targets.where(Doc::nullableNumber.isNotNull()) },
        built("W14") { targets.where(Doc::nullableNumber gt 5) },
        built("W15") { targets.where(Doc::inner.isNull()) },
        built("W16") { targets.where(Doc::number isOneOf listOf(1, 3, 5)) },
        built("W17") { targets.where(!(Doc::number isOneOf listOf(1, 3, 5))) },
        outside("W18") { targets.where(Doc::color isOneOf listOf(Color.RED, Color.BLUE)) },
        built("W19") { targets.where(Doc::number gt 2).where(Doc::string eq "a") },
        built("W22") { orders.where(Order::customerId lt someId) },
        proposed("W20") { targets.where(Doc::number eqMember Doc::other) },
        proposed("W21") { targets.where((Doc::number % 2) eq 0) },

        built("S01") { targets.where(Doc::string startsWith "a") },
        built("S02") { targets.where(!(Doc::string contains "a")) },
        proposed("S03") { targets.where(Doc::string.startsWith("a", ignoreCase = true)) },
        proposed("S04") { targets.where(Doc::string eqIgnoreCase "a") },
        proposed("S05") { targets.where(Doc::string.trim().lower() eq "a") },
        proposed("S06") { targets.where(Doc::string.length gt 3) },
        proposed("S07") { targets.where(Doc::string.isNullOrEmpty()) },
        proposed("S08") { targets.where(Doc::string.isNullOrBlank()) },
        proposed("S09") { targets.where(Doc::string eqMember Doc::another) },
        proposed("S10") { targets.orderBy(concat<Doc>(Doc::string, "-", Doc::number).asc()) },

        built("C01") { targets.where(Doc::tags contains "c") },
        built("C02") { targets.where(Doc::children.isNotEmpty()) },
        built("C03") { targets.where(!Doc::children.isNotEmpty()) },
        built("C04") { targets.where(Doc::children any (Child::number gt 5)) },
        built("C05") { targets.where(Doc::children any ((Child::number eq 6) and (Child::name eq "a"))) },
        built("C06") { targets.where(!(Doc::children any (Child::number eq 6))) },
        proposed("C07") { targets.where(Doc::numbers any (element<Int>() gt 3)) },
        proposed("C08") { targets.where(Doc::children all (Child::number gt 3)) },
        proposed("C09") { targets.where(Doc::tags.size eq 3) },
        proposed("C10") { targets.where(Doc::children.count(Child::active.isTrue()) eq 3) },
        outside("C11") { targets.where(Doc::children any (Child::tags contains "fuel")) },
        outside("C12") { targets.where(Doc::children any (Child::grandchildren any (Grandchild::name eq "bill"))) },
        proposed("C13") { targets.where(Doc::numbers[0] eq 3) },
        proposed("C14") { targets.where(Doc::children[1] / Child::number gt 2) },
        proposed("C15") { targets.where(Doc::grid[0][1] eq 3) },

        built("D01") { targets.where(Doc::dateOffset ge boundary) },
        built("D02") { targets.where(Doc::date gt pivot) },
        built("D03") { targets.where(Doc::day ge someDay) },
        proposed("D04") { targets.where(Doc::date.year eq 2025) },
        proposed("D05") { targets.orderBy(Doc::date.year.desc()).select(Doc::date.year) },
        outside("D06") { targets.select(Doc::day) },

        built("O01") { targets.orderBy(Doc::string.asc(), Doc::number.desc()) },
        built("O02") { targets.orderBy((Doc::inner / Inner::number).asc()) },
        built("O03") { targets.orderBy(Doc::number.asc()).skip(2).take(3) },
        proposed("O04") { targets.orderBy((Doc::number % 3).asc(), (-Doc::number).asc(), Doc::string.length.desc()) },
        proposed("O05") { targets.orderBy(Doc::number.asc()).take(5).asSource().where(Doc::number gt 3) },
        proposed("O06") { targets.orderBy(Doc::number.asc()).take(5).asSource().orderBy(Doc::string.desc()) },

        built("P01") { targets.select(Doc::number) },
        built("P02") { targets.select(Doc::inner / Inner::number) },
        built("P03") { targets.select(NameAndNumber::class.java, NameAndNumber::name from Doc::string, NameAndNumber::number from Doc::number) },
        built("P04") { targets.select(NameAndNumber::class.java, NameAndNumber::name from (Doc::inner / Inner::name), NameAndNumber::number from (Doc::inner / Inner::number)) },
        outside("P05") { targets.select(Doc::inner) },
        proposed("P06") { targets.select(Doc::number % 3) },
        proposed("P07") { targets.select(Doc::number).distinct() },
        proposed("P08") { targets.distinctBy(Doc::string) },
        proposed("P09") { targets.selectMany(Doc::children).where(Child::number gt 3).orderBy(Child::name.asc()) },
        proposed("P10") { targets.selectMany(Doc::numbers).count() },
        proposed("P11") { targets.orderBy(Doc::number.asc()).select(Doc::number).first() },

        proposed("A01") { targets.count() },
        proposed("A02") { targets.count(Doc::number gt 3) },
        proposed("A03") { targets.any(Doc::number eq 2) },
        proposed("A04") { targets.orderBy(Doc::number.asc()).firstOrNull() },
        proposed("A05") { targets.where(Doc::number eq 3).single() },
        proposed("A06") { targets.orderBy(Doc::number.asc()).last() },
        proposed("A07") { targets.sum(Doc::number) },
        proposed("A08") { targets.sum(Doc::number % 3) },
        proposed("A09") { targets.orderBy(Doc::number.asc()).take(3).asSource().sum(Doc::number) },

        proposed("G01") { targets.groupBy(Doc::color).select(ColorStats::class.java) { listOf(ColorStats::color from Doc::color, ColorStats::count from it.count(), ColorStats::total from it.sum(Doc::number)) } },
        proposed("G02") { targets.groupBy(Doc::color, Doc::string).select(ColorStats::class.java) { listOf(ColorStats::color from Doc::color, ColorStats::count from it.count()) } },
        proposed("G03") { targets.groupBy(Doc::color).select(Doc::color) },
        proposed("G04") { targets.groupBy(Doc::color).having { it.count() gt 1L }.select(Doc::color) },
        proposed("G05") { targets.groupBy(Doc::color).select { it.count(Doc::number gt 3) } },
        proposed("G06") { targets.groupBy(Doc::color).orderBy { listOf(it.sum(Doc::number).desc()) }.skip(1).take(2).select(Doc::color) },
        proposed("G07") { targets.groupBy(Doc::color).select(Doc::color).count() },

        proposed("J01") { orders.join(customers, Order::customerId, Customer::id).select(OrderLine::class.java) { listOf(OrderLine::number from it.left(Order::number), OrderLine::customer from it.right(Customer::name)) } },
        proposed("J02") { orders.leftJoin(customers, Order::customerId, Customer::id).select(OrderLine::class.java) { listOf(OrderLine::number from it.left(Order::number), OrderLine::customer from it.right(Customer::name)) } },
        proposed("J03") { orders.rightJoin(customers, Order::customerId, Customer::id).select { it.right(Customer::name) } },
        proposed("J04") { orders.join(customers.where(Customer::region eq "west"), Order::customerId, Customer::id).count() },
        proposed("J05") { orders.join(customers, Order::customerId, Customer::id).where { it.right(Customer::name) eq "a" }.toList() },
        proposed("J06") { orders.join(customers, Order::customerId, Customer::id).orderBy { listOf(it.left(Order::number).desc()) }.skip(1).take(2).toList() },
        proposed("J07") { orders.join(customers, Order::customerId, Customer::id).toList() },
        proposed("J08") { orders.join(customers, Order::customerId, Customer::id).sum { it.left(Order::total) } },
        proposed("J09") { orders.leftJoin(orders, Order::parentId, Order::id).toList() },
    )
}
