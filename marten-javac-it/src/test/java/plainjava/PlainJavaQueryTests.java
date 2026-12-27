package plainjava;

import com.fasterxml.jackson.annotation.JsonProperty;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.query.DocumentQuery;
import net.jasperfx.marten.query.Filter;
import net.jasperfx.marten.query.ProjectedQuery;
import net.jasperfx.marten.query.Queries;
import net.jasperfx.marten.query.StringPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import static net.jasperfx.marten.query.Members.bind;
import static net.jasperfx.marten.query.Members.member;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The query DSL spike (#28), the Java path: plain Java (javac, no Kotlin compiler) names a member by a method
 * reference to its getter, for a bean ({@code Order::getNumber}, {@code Order::isPaid}) and for a record
 * ({@code Shipment::weight}). One factory, {@code member(…)}, overloaded by what the getter answers: javac picks
 * the overload from the reference's return type, so a number has {@code gt} and a string {@code startsWith} and
 * neither has the other's. The statements are the ones the Kotlin form gives, which the interop harness compares
 * with Marten's.
 */
class PlainJavaQueryTests {
    private static final String SCHEMA = "plain_java_query";
    private static DocumentStore store;

    public enum Status { OPEN, SHIPPED, CLOSED }

    public static class Address {
        private String city;
        @JsonProperty("zip_code") private String zip;
        public Address() { }
        public Address(String city, String zip) { this.city = city; this.zip = zip; }
        public String getCity() { return city; }
        public void setCity(String city) { this.city = city; }
        public String getZip() { return zip; }
        public void setZip(String zip) { this.zip = zip; }
    }

    public static class Line {
        private String sku;
        private int quantity;
        private boolean gift;
        public Line() { }
        public Line(String sku, int quantity, boolean gift) { this.sku = sku; this.quantity = quantity; this.gift = gift; }
        public String getSku() { return sku; }
        public void setSku(String sku) { this.sku = sku; }
        public int getQuantity() { return quantity; }
        public void setQuantity(int quantity) { this.quantity = quantity; }
        public boolean isGift() { return gift; }
        public void setGift(boolean gift) { this.gift = gift; }
    }

    /** A bean: private fields, getters and setters. */
    public static class Order {
        private UUID id;
        private int number;
        private long total;
        private BigDecimal amount = BigDecimal.ZERO;
        private String customer;
        private String note;
        private boolean paid;
        private Status status = Status.OPEN;
        private LocalDate placedOn;
        private Address address = new Address();
        private List<Line> lines = new ArrayList<>();
        private List<String> tags = new ArrayList<>();
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public int getNumber() { return number; }
        public void setNumber(int number) { this.number = number; }
        public long getTotal() { return total; }
        public void setTotal(long total) { this.total = total; }
        public BigDecimal getAmount() { return amount; }
        public void setAmount(BigDecimal amount) { this.amount = amount; }
        public String getCustomer() { return customer; }
        public void setCustomer(String customer) { this.customer = customer; }
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }
        public boolean isPaid() { return paid; }
        public void setPaid(boolean paid) { this.paid = paid; }
        public Status getStatus() { return status; }
        public void setStatus(Status status) { this.status = status; }
        public LocalDate getPlacedOn() { return placedOn; }
        public void setPlacedOn(LocalDate placedOn) { this.placedOn = placedOn; }
        public Address getAddress() { return address; }
        public void setAddress(Address address) { this.address = address; }
        public List<Line> getLines() { return lines; }
        public void setLines(List<Line> lines) { this.lines = lines; }
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags; }
    }

    /** What a projection is read into. */
    public static class OrderSummary {
        private String customer;
        private int number;
        public String getCustomer() { return customer; }
        public void setCustomer(String customer) { this.customer = customer; }
        public int getNumber() { return number; }
        public void setNumber(int number) { this.number = number; }
    }

    /** A record: its accessors carry the members' names. */
    public record Shipment(UUID id, String carrier, int weight, Address destination, List<Line> lines) { }

    private static PGSimpleDataSource dataSource() {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String database = System.getenv("SPIKE_DATABASE") == null || System.getenv("SPIKE_DATABASE").isBlank() ? "spike" : System.getenv("SPIKE_DATABASE");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000");
        return ds;
    }

    private static Order order(int i) {
        Order order = new Order();
        order.setId(UUID.fromString("50000000-0000-0000-0000-00000000000" + i));
        order.setNumber(i);
        order.setTotal(i * 1_000_000_000L);
        order.setAmount(new BigDecimal("2.5").multiply(new BigDecimal(i)));
        order.setCustomer(List.of("ada", "brian", "carla", "dev", "edsger", "fran").get(i - 1));
        order.setNote(i % 2 == 0 ? null : "note " + i);
        order.setPaid(i % 2 == 0);
        order.setStatus(Status.values()[i % 3]);
        order.setPlacedOn(LocalDate.of(2026, i, 10));
        order.setAddress(new Address("city " + i, "zip-" + i));
        List<Line> lines = new ArrayList<>();
        for (int l = 0; l < i % 3; l++) lines.add(new Line("sku-" + (i + l), i + l, l == 1));
        order.setLines(lines);
        order.setTags(i % 2 == 0 ? List.of("even", "tag-" + i) : List.of("odd"));
        return order;
    }

    @BeforeAll
    static void buildTheStore() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_query cascade");
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .registerDocumentType(Order.class)
            .registerDocumentType(Shipment.class)
            .buildStore();
        try (DocumentSession session = store.lightweightSession()) {
            for (int i = 1; i <= 6; i++) session.store(order(i));
            session.store(new Shipment(UUID.fromString("60000000-0000-0000-0000-000000000001"), "post", 12, new Address("north", "N1"), List.of(new Line("sku-1", 1, false))));
            session.store(new Shipment(UUID.fromString("60000000-0000-0000-0000-000000000002"), "rail", 700, new Address("south", "S2"), List.of(new Line("sku-9", 9, true))));
            session.saveChanges();
        }
    }

    @AfterAll
    static void closeTheStore() {
        store.close();
    }

    private static List<Integer> numbers(DocumentQuery<Order> query) {
        return query.toList().stream().map(Order::getNumber).sorted().collect(Collectors.toList());
    }

    private static String where(DocumentQuery<?> query) {
        String sql = query.toCommand().getSql();
        return sql.substring(sql.indexOf(" where ") + " where ".length());
    }

    // ---------------------------------------------------------------- the three canonical queries, in Java

    @Test
    void a_nested_member_comparison() {
        try (QuerySession session = store.querySession()) {
            DocumentQuery<Order> query = Queries.query(session, Order.class)
                .where(member(Order::getAddress).then(Address::getZip).eq("zip-3"));
            assertEquals("d.data -> 'address' ->> 'zip_code' = ?", where(query));
            assertEquals(List.of(3), numbers(query));
        }
    }

    @Test
    void a_child_collection_any() {
        try (QuerySession session = store.querySession()) {
            DocumentQuery<Order> query = Queries.query(session, Order.class)
                .where(member(Order::getLines).any(member(Line::getQuantity).gt(5)));
            assertEquals("jsonb_path_exists(d.data, '$.lines[*] ? (@.quantity > $val1)', ?)", where(query));
            assertEquals(List.of("{\"val1\":5}"), query.toCommand().getParameters());
            assertEquals(List.of(5), numbers(query));
        }
    }

    @Test
    void a_flat_select_projection() {
        try (QuerySession session = store.querySession()) {
            ProjectedQuery<OrderSummary> query = Queries.query(session, Order.class)
                .where(member(Order::getNumber).le(2))
                .select(OrderSummary.class, bind(OrderSummary::getCustomer, member(Order::getCustomer)), bind(OrderSummary::getNumber, member(Order::getNumber)));
            assertTrue(query.toCommand().getSql().startsWith(
                "select  (jsonb_build_object('customer', d.data ->> 'customer') || jsonb_strip_nulls(jsonb_build_object('number', CAST(d.data ->> 'number' as integer))))  as data from "),
                query.toCommand().getSql());
            List<String> rows = query.toList().stream().filter(Objects::nonNull).map(s -> s.getCustomer() + ":" + s.getNumber()).sorted().collect(Collectors.toList());
            assertEquals(List.of("ada:1", "brian:2"), rows);
        }
    }

    // ---------------------------------------------------------------- one factory, an overload for each kind of member

    @Test
    void each_kind_of_getter_gives_the_operators_of_its_type() {
        try (QuerySession session = store.querySession()) {
            DocumentQuery<Order> orders = Queries.query(session, Order.class);
            // int, long, BigDecimal, LocalDate: comparable
            assertEquals(List.of(5, 6), numbers(orders.where(member(Order::getNumber).gt(4))));
            assertEquals(List.of(1, 2), numbers(orders.where(member(Order::getTotal).lt(3_000_000_000L))));
            assertEquals(List.of(5, 6), numbers(orders.where(member(Order::getAmount).ge(new BigDecimal("12.5")))));
            assertEquals(List.of(1, 2), numbers(orders.where(member(Order::getPlacedOn).lt(LocalDate.of(2026, 3, 1)))));
            assertEquals(List.of(1, 3, 5), numbers(orders.where(member(Order::getNumber).isOneOf(List.of(1, 3, 5)))));
            // String
            StringPath<Order> customer = member(Order::getCustomer);
            assertEquals(List.of(3), numbers(orders.where(customer.startsWith("ca"))));
            assertEquals(List.of(1, 3), numbers(orders.where(customer.endsWith("a"))));
            assertEquals(List.of(2, 6), numbers(orders.where(customer.contains("r").and(member(Order::isPaid).isTrue()))));
            assertEquals(List.of(2, 4, 6), numbers(orders.where(member(Order::getNote).isNull())));
            // boolean, by its is-getter
            assertEquals(List.of(2, 4, 6), numbers(orders.where(member(Order::isPaid).isTrue())));
            assertEquals(List.of(1, 3, 5), numbers(orders.where(member(Order::isPaid).isFalse())));
            // an enum and a UUID
            assertEquals(List.of(1, 4), numbers(orders.where(member(Order::getStatus).eq(Status.SHIPPED))));
            assertEquals(List.of(4), numbers(orders.where(member(Order::getId).eq(UUID.fromString("50000000-0000-0000-0000-000000000004")))));
            // a list of values and a list of objects
            assertEquals(List.of(2, 4, 6), numbers(orders.where(member(Order::getTags).contains("even"))));
            assertEquals(List.of(1, 2, 4, 5), numbers(orders.where(member(Order::getLines).isNotEmpty())));
            assertEquals(List.of(2, 5), numbers(orders.where(member(Order::getLines).any(member(Line::isGift).isTrue()))));
        }
    }

    @Test
    void filters_combine_and_a_query_orders_and_pages() {
        try (QuerySession session = store.querySession()) {
            Filter<Order> filter = member(Order::getNumber).gt(1).and(member(Order::getCustomer).ne("dev").or(member(Order::isPaid).isFalse())).and(member(Order::getNumber).lt(6).not().not());
            DocumentQuery<Order> query = Queries.query(session, Order.class).where(filter)
                .orderBy(member(Order::getAddress).then(Address::getCity).desc(), member(Order::getNumber).asc())
                .skip(1).take(2);
            assertEquals(List.of(3, 2), query.toList().stream().map(Order::getNumber).collect(Collectors.toList()));
            assertTrue(query.toCommand().getSql().endsWith(" order by d.data -> 'address' ->> 'city' desc, CAST(d.data ->> 'number' as integer) OFFSET ? LIMIT ?"), query.toCommand().getSql());
        }
    }

    // ---------------------------------------------------------------- a record's accessors

    @Test
    void a_record_is_queried_by_its_accessors() {
        try (QuerySession session = store.querySession()) {
            List<Shipment> heavy = Queries.query(session, Shipment.class).where(member(Shipment::weight).gt(100)).toList();
            assertEquals(List.of("rail"), heavy.stream().map(Shipment::carrier).collect(Collectors.toList()));

            DocumentQuery<Shipment> south = Queries.query(session, Shipment.class).where(member(Shipment::destination).then(Address::getZip).eq("S2"));
            assertEquals("d.data -> 'destination' ->> 'zip_code' = ?", where(south));
            assertEquals(1, south.toList().size());

            List<String> carriers = Queries.query(session, Shipment.class).orderBy(member(Shipment::carrier).asc()).select(member(Shipment::carrier)).toList();
            assertEquals(List.of("post", "rail"), carriers);
            assertEquals(List.of("post"), Queries.query(session, Shipment.class).where(member(Shipment::lines).any(member(Line::getSku).eq("sku-1"))).toList()
                .stream().map(Shipment::carrier).collect(Collectors.toList()));
        }
    }

    // ---------------------------------------------------------------- what is not a member is refused

    @Test
    void a_lambda_with_a_body_is_refused_when_the_query_is_built() {
        try (QuerySession session = store.querySession()) {
            StringPath<Order> lambda = member((Order o) -> o.getCustomer());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Queries.query(session, Order.class).where(lambda.eq("ada")).toCommand());
            assertTrue(e.getMessage().contains("method reference"), e.getMessage());
        }
    }

    @Test
    void a_method_that_is_no_stored_member_is_refused_with_its_name() {
        try (QuerySession session = store.querySession()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Queries.query(session, Order.class).where(member(Order::toString).eq("x")).toCommand());
            assertTrue(e.getMessage().contains("toString"), e.getMessage());
        }
    }
}
