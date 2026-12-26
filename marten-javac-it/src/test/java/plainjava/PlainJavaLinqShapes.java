package plainjava;

import static net.jasperfx.marten.query.Members.bind;
import static net.jasperfx.marten.query.Members.element;
import static net.jasperfx.marten.query.Members.member;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.query.DocumentQuery;
import net.jasperfx.marten.query.Queries;

/**
 * Every C# query shape of the nine shared {@code Linq*Compliance} suites that has a JVM form, written in the Java
 * form of the API, with javac alone. <b>One shape a line, the id first:</b>
 * {@code docs/spikes/query-dsl/translation/generate.py} reads these lines (and the Kotlin ones in marten's tests) into
 * the translation table, so the table shows code that compiles. A bean's getter is named the same way as a record's
 * accessor here ({@code Doc::getNumber} for {@code Doc::number}); {@link PlainJavaQueryTests} runs beans.
 */
final class PlainJavaLinqShapes {
    private PlainJavaLinqShapes() {}

    // The JVM twins, as far as the shapes need them, of the documents the shared LINQ compliance suites query.

    enum Color { RED, GREEN, BLUE }

    record Inner(int number, String name) {}

    record Grandchild(String name) {}

    record Child(String name, int number, boolean active, List<String> tags, List<Grandchild> grandchildren) {}

    record Doc(
        UUID id, int number, int other, long longNumber, double doubleNumber, BigDecimal decimal, String string, String another, boolean flag,
        Color color, Integer nullableNumber, LocalDateTime date, OffsetDateTime dateOffset, LocalDate day, LocalTime time, Duration duration,
        Inner inner, List<Child> children, List<String> tags, List<Integer> numbers, List<List<Integer>> grid) {}

    record Customer(UUID id, String name, String region) {}

    record Order(UUID id, UUID customerId, UUID parentId, int number, BigDecimal total, String status) {}

    record NameAndNumber(String name, int number) {}

    record ColorStats(Color color, long count, int total) {}

    record OrderLine(int number, String customer) {}

    /** What a shape is written over: a query of each document type. */
    static final class Sources {
        final DocumentQuery<Doc> targets;
        final DocumentQuery<Order> orders;
        final DocumentQuery<Customer> customers;

        Sources(QuerySession session) {
            targets = Queries.query(session, Doc.class);
            orders = Queries.query(session, Order.class);
            customers = Queries.query(session, Customer.class);
        }
    }

    enum State { BUILT, OUTSIDE_SLICE, PROPOSED }

    record Shape(String id, State state, Function<Sources, Object> write) {}

    private static Shape built(String id, Function<Sources, Object> write) {
        return new Shape(id, State.BUILT, write);
    }

    private static Shape outside(String id, Function<Sources, Object> write) {
        return new Shape(id, State.OUTSIDE_SLICE, write);
    }

    private static Shape proposed(String id, Function<Sources, Object> write) {
        return new Shape(id, State.PROPOSED, write);
    }

    private static final LocalDateTime PIVOT = LocalDateTime.of(2026, 1, 4, 10, 0);
    private static final OffsetDateTime BOUNDARY = OffsetDateTime.of(2026, 8, 1, 13, 0, 0, 0, ZoneOffset.UTC);
    private static final LocalDate SOME_DAY = LocalDate.of(2026, 1, 8);
    private static final UUID SOME_ID = new UUID(0, 3);

    static final List<Shape> ALL = List.of(
        built("W01", q -> q.targets.where(member(Doc::number).gt(5))),
        built("W02", q -> q.targets.where(member(Doc::string).eq("a"))),
        built("W03", q -> q.targets.where(member(Doc::string).gt("a"))),
        built("W04", q -> q.targets.where(member(Doc::flag).isTrue())),
        built("W05", q -> q.targets.where(member(Doc::flag).isTrue().not())),
        built("W06", q -> q.targets.where(member(Doc::flag).eq(true))),
        built("W07", q -> q.targets.where(member(Doc::color).eq(Color.BLUE))),
        built("W08", q -> q.targets.where(member(Doc::id).eq(SOME_ID))),
        built("W09", q -> q.targets.where(member(Doc::inner).then(Inner::number).gt(5))),
        built("W10", q -> q.targets.where(member(Doc::number).gt(2).and(member(Doc::string).eq("a").or(member(Doc::string).eq("b"))))),
        built("W11", q -> q.targets.where(member(Doc::number).gt(3).and(member(Doc::flag).isTrue()).not())),
        built("W12", q -> q.targets.where(member(Doc::nullableNumber).isNull())),
        built("W13", q -> q.targets.where(member(Doc::nullableNumber).isNotNull())),
        built("W14", q -> q.targets.where(member(Doc::nullableNumber).gt(5))),
        built("W15", q -> q.targets.where(member(Doc::inner).isNull())),
        built("W16", q -> q.targets.where(member(Doc::number).isOneOf(List.of(1, 3, 5)))),
        built("W17", q -> q.targets.where(member(Doc::number).isOneOf(List.of(1, 3, 5)).not())),
        outside("W18", q -> q.targets.where(member(Doc::color).isOneOf(List.of(Color.RED, Color.BLUE)))),
        built("W19", q -> q.targets.where(member(Doc::number).gt(2)).where(member(Doc::string).eq("a"))),
        built("W22", q -> q.orders.where(member(Order::customerId).lt(SOME_ID))),
        proposed("W20", q -> q.targets.where(member(Doc::number).eqMember(member(Doc::other)))),
        proposed("W21", q -> q.targets.where(member(Doc::number).mod(2).eq(0))),

        built("S01", q -> q.targets.where(member(Doc::string).startsWith("a"))),
        built("S02", q -> q.targets.where(member(Doc::string).contains("a").not())),
        proposed("S03", q -> q.targets.where(member(Doc::string).startsWith("a", true))),
        proposed("S04", q -> q.targets.where(member(Doc::string).eqIgnoreCase("a"))),
        proposed("S05", q -> q.targets.where(member(Doc::string).trim().lower().eq("a"))),
        proposed("S06", q -> q.targets.where(member(Doc::string).length().gt(3))),
        proposed("S07", q -> q.targets.where(member(Doc::string).isNullOrEmpty())),
        proposed("S08", q -> q.targets.where(member(Doc::string).isNullOrBlank())),
        proposed("S09", q -> q.targets.where(member(Doc::string).eqMember(member(Doc::another)))),
        proposed("S10", q -> q.targets.orderBy(member(Doc::string).concat("-", member(Doc::number)).asc())),

        built("C01", q -> q.targets.where(member(Doc::tags).contains("c"))),
        built("C02", q -> q.targets.where(member(Doc::children).isNotEmpty())),
        built("C03", q -> q.targets.where(member(Doc::children).isNotEmpty().not())),
        built("C04", q -> q.targets.where(member(Doc::children).any(member(Child::number).gt(5)))),
        built("C05", q -> q.targets.where(member(Doc::children).any(member(Child::number).eq(6).and(member(Child::name).eq("a"))))),
        built("C06", q -> q.targets.where(member(Doc::children).any(member(Child::number).eq(6)).not())),
        proposed("C07", q -> q.targets.where(member(Doc::numbers).any(element(Integer.class).gt(3)))),
        proposed("C08", q -> q.targets.where(member(Doc::children).all(member(Child::number).gt(3)))),
        proposed("C09", q -> q.targets.where(member(Doc::tags).size().eq(3))),
        proposed("C10", q -> q.targets.where(member(Doc::children).count(member(Child::active).isTrue()).eq(3))),
        outside("C11", q -> q.targets.where(member(Doc::children).any(member(Child::tags).contains("fuel")))),
        outside("C12", q -> q.targets.where(member(Doc::children).any(member(Child::grandchildren).any(member(Grandchild::name).eq("bill"))))),
        proposed("C13", q -> q.targets.where(member(Doc::numbers).valueAt(0).eq(3))),
        proposed("C14", q -> q.targets.where(member(Doc::children).at(1).then(Child::number).gt(2))),

        built("D01", q -> q.targets.where(member(Doc::dateOffset).ge(BOUNDARY))),
        built("D02", q -> q.targets.where(member(Doc::date).gt(PIVOT))),
        built("D03", q -> q.targets.where(member(Doc::day).ge(SOME_DAY))),
        proposed("D04", q -> q.targets.where(member(Doc::date).year().eq(2025))),
        proposed("D05", q -> q.targets.orderBy(member(Doc::date).year().desc()).select(member(Doc::date).year())),
        outside("D06", q -> q.targets.select(member(Doc::day))),

        built("O01", q -> q.targets.orderBy(member(Doc::string).asc(), member(Doc::number).desc())),
        built("O02", q -> q.targets.orderBy(member(Doc::inner).then(Inner::number).asc())),
        built("O03", q -> q.targets.orderBy(member(Doc::number).asc()).skip(2).take(3)),
        proposed("O04", q -> q.targets.orderBy(member(Doc::number).mod(3).asc(), member(Doc::number).negated().asc(), member(Doc::string).length().desc())),
        proposed("O05", q -> q.targets.orderBy(member(Doc::number).asc()).take(5).asSource().where(member(Doc::number).gt(3))),
        proposed("O06", q -> q.targets.orderBy(member(Doc::number).asc()).take(5).asSource().orderBy(member(Doc::string).desc())),

        built("P01", q -> q.targets.select(member(Doc::number))),
        built("P02", q -> q.targets.select(member(Doc::inner).then(Inner::number))),
        built("P03", q -> q.targets.select(NameAndNumber.class, bind(NameAndNumber::name, member(Doc::string)), bind(NameAndNumber::number, member(Doc::number)))),
        built("P04", q -> q.targets.select(NameAndNumber.class, bind(NameAndNumber::name, member(Doc::inner).then(Inner::name)), bind(NameAndNumber::number, member(Doc::inner).then(Inner::number)))),
        outside("P05", q -> q.targets.select(member(Doc::inner))),
        proposed("P06", q -> q.targets.select(member(Doc::number).mod(3))),
        proposed("P07", q -> q.targets.select(member(Doc::number)).distinct()),
        proposed("P08", q -> q.targets.distinctBy(member(Doc::string))),
        proposed("P09", q -> q.targets.selectMany(member(Doc::children)).where(member(Child::number).gt(3)).orderBy(member(Child::name).asc())),
        proposed("P10", q -> q.targets.selectMany(member(Doc::numbers)).count()),
        proposed("P11", q -> q.targets.orderBy(member(Doc::number).asc()).select(member(Doc::number)).first()),

        proposed("A01", q -> q.targets.count()),
        proposed("A02", q -> q.targets.count(member(Doc::number).gt(3))),
        proposed("A03", q -> q.targets.any(member(Doc::number).eq(2))),
        proposed("A04", q -> q.targets.orderBy(member(Doc::number).asc()).firstOrNull()),
        proposed("A05", q -> q.targets.where(member(Doc::number).eq(3)).single()),
        proposed("A06", q -> q.targets.orderBy(member(Doc::number).asc()).last()),
        proposed("A07", q -> q.targets.sum(member(Doc::number))),
        proposed("A08", q -> q.targets.sum(member(Doc::number).mod(3))),
        proposed("A09", q -> q.targets.orderBy(member(Doc::number).asc()).take(3).asSource().sum(member(Doc::number))),

        proposed("G01", q -> q.targets.groupBy(member(Doc::color)).select(ColorStats.class, g -> List.of(bind(ColorStats::color, member(Doc::color)), bind(ColorStats::count, g.count()), bind(ColorStats::total, g.sum(member(Doc::number)))))),
        proposed("G02", q -> q.targets.groupBy(member(Doc::color), member(Doc::string)).select(ColorStats.class, g -> List.of(bind(ColorStats::color, member(Doc::color)), bind(ColorStats::count, g.count())))),
        proposed("G03", q -> q.targets.groupBy(member(Doc::color)).select(member(Doc::color))),
        proposed("G04", q -> q.targets.groupBy(member(Doc::color)).having(g -> g.count().gt(1L)).select(member(Doc::color))),
        proposed("G05", q -> q.targets.groupBy(member(Doc::color)).select(g -> g.count(member(Doc::number).gt(3)))),
        proposed("G06", q -> q.targets.groupBy(member(Doc::color)).orderBy(g -> List.of(g.sum(member(Doc::number)).desc())).skip(1).take(2).select(member(Doc::color))),
        proposed("G07", q -> q.targets.groupBy(member(Doc::color)).select(member(Doc::color)).count()),

        proposed("J01", q -> q.orders.join(q.customers, member(Order::customerId), member(Customer::id)).select(OrderLine.class, j -> List.of(bind(OrderLine::number, j.left(member(Order::number))), bind(OrderLine::customer, j.right(member(Customer::name)))))),
        proposed("J02", q -> q.orders.leftJoin(q.customers, member(Order::customerId), member(Customer::id)).select(OrderLine.class, j -> List.of(bind(OrderLine::number, j.left(member(Order::number))), bind(OrderLine::customer, j.right(member(Customer::name)))))),
        proposed("J03", q -> q.orders.rightJoin(q.customers, member(Order::customerId), member(Customer::id)).select(j -> j.right(member(Customer::name)))),
        proposed("J04", q -> q.orders.join(q.customers.where(member(Customer::region).eq("west")), member(Order::customerId), member(Customer::id)).count()),
        proposed("J05", q -> q.orders.join(q.customers, member(Order::customerId), member(Customer::id)).where(j -> j.right(member(Customer::name)).eq("a")).toList()),
        proposed("J06", q -> q.orders.join(q.customers, member(Order::customerId), member(Customer::id)).orderBy(j -> List.of(j.left(member(Order::number)).desc())).skip(1).take(2).toList()),
        proposed("J07", q -> q.orders.join(q.customers, member(Order::customerId), member(Customer::id)).toList()),
        proposed("J08", q -> q.orders.join(q.customers, member(Order::customerId), member(Customer::id)).sum(j -> j.left(member(Order::total)))),
        proposed("J09", q -> q.orders.leftJoin(q.orders, member(Order::parentId), member(Order::id)).toList())
    );
}
