package plainjava;

import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.test.MartenTest;
import net.jasperfx.marten.test.OneOffConfigurationsContext;
import net.jasperfx.marten.test.SessionRequests;
import net.jasperfx.marten.test.StoreContext;
import net.jasperfx.marten.test.StoreFixture;
import net.jasperfx.marten.test.TestDatabase;
import net.jasperfx.marten.test.TestSqlLogger;
import net.jasperfx.marten.test.WireCounter;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #35, the Java path: an application's tests written with `marten-test` in plain Java (javac, no Kotlin compiler).
 * The annotation form on a fixture of the application's own, the two base contexts, the SQL logger and the wire
 * counter. Documents are written here with `queueSqlCommand`, as before the public `store` call existed; that call,
 * the initial data and the reset from Java are `PlainJavaDocumentCallsTests` (#36).
 */
class PlainJavaTestSupportTests {
    public record Bill(UUID id, String customer, int total) {}
    public record Receipt(UUID id, int total) {}

    /** The application's shared store: Marten.Testing's `StoreFixture`. */
    public static final class BillingFixture extends StoreFixture {
        public BillingFixture() { super("plain_java_test_support"); }

        @Override
        protected void configure(StoreOptions.Builder options) {
            options.document(Bill.class, mapping -> mapping.alias("bill"));
            options.document(Receipt.class, mapping -> mapping.alias("receipt"));
        }

        @Override
        protected void initialize(DocumentStore store) {
            store.getAdvanced().getClean().completelyRemoveAll();
            // The tests write rows with plain SQL, which does not create a table as the store's own writes do.
            store.getStorage().applyAllConfiguredChangesToDatabase();
        }
    }

    private static void write(DocumentSession session, DocumentStore store, Bill bill) {
        session.queueSqlCommand("insert into plain_java_test_support.mt_doc_bill (id, data) values (?, ?::jsonb)",
            bill.id(), store.getSerializer().toJson(bill));
    }

    private static void write(DocumentSession session, DocumentStore store, Receipt receipt) {
        session.queueSqlCommand("insert into plain_java_test_support.mt_doc_receipt (id, data) values (?, ?::jsonb)",
            receipt.id(), store.getSerializer().toJson(receipt));
    }

    private static final UUID BILL = UUID.randomUUID();
    private static final UUID RECEIPT = UUID.randomUUID();

    @Test
    void the_applications_test_database_is_the_one_its_service_file_names() {
        assertInstanceOf(PlainJavaTestDatabase.class, TestDatabase.current());
    }

    /** The annotation form: Marten.Testing's `StoreContext<T>` with `ClearedBeforeEachTest`, and no base class. */
    @Nested
    @MartenTest(fixture = BillingFixture.class, clearedBeforeEachTest = Bill.class)
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    class OnASharedStore {
        @Test
        @Order(1)
        void a_test_is_handed_the_store_a_session_and_the_sql_logger(DocumentStore store, DocumentSession session, TestSqlLogger sql, BillingFixture fixture) {
            assertSame(fixture.getStore(), store);
            write(session, store, new Bill(BILL, "ada", 12));
            write(session, store, new Receipt(RECEIPT, 12));
            session.saveChanges();

            assertEquals(new Bill(BILL, "ada", 12), session.load(Bill.class, BILL));
            assertEquals(2, sql.statements().size(), sql.executedSql());
            assertFalse(sql.executedSql().contains("ada"), "the logger never writes a bound value");
        }

        @Test
        @Order(2)
        void the_declared_type_is_emptied_before_each_test_and_the_other_is_left_alone(QuerySession query) {
            assertNull(query.load(Bill.class, BILL));
            assertEquals(new Receipt(RECEIPT, 12), query.load(Receipt.class, RECEIPT));
        }
    }

    /** The base-class form on the same fixture: Marten.Testing's `StoreContext<T>`. */
    @Nested
    class OnAStoreContext extends StoreContext<BillingFixture> {
        OnAStoreContext() { super(BillingFixture.class); }

        @Override
        protected List<Class<?>> clearedBeforeEachTest() { return List.of(Bill.class, Receipt.class); }

        @Test
        void the_context_gives_the_store_and_a_session_and_counts_requests_and_round_trips() {
            DocumentSession session = getSession();
            write(session, getStore(), new Bill(UUID.randomUUID(), "bob", 3));
            session.saveChanges(); // the first save of the run may check the schema: count after it

            UUID id = UUID.randomUUID();
            write(session, getStore(), new Bill(id, "cy", 4));
            int requests = SessionRequests.during(session, session::saveChanges);
            assertEquals(1, requests, "one save is one request");

            try (WireCounter wire = new WireCounter()) {
                session.load(Bill.class, id);
                assertTrue(wire.roundTrips() >= 1, "a load is a round trip; over a pool the pool's own traffic is counted too");
            }
            assertTrue(getSql().statements().size() >= 3, getSql().executedSql());
        }
    }

    /** Stores built from the test's own settings: Marten.Testing's `OneOffConfigurationsContext`. */
    @Nested
    class WithItsOwnSettings extends OneOffConfigurationsContext {
        WithItsOwnSettings() { super("plain_java_one_off"); }

        @Test
        void the_store_is_built_from_the_tests_settings_in_the_tests_own_schema() {
            DocumentStore store = storeOptions(options -> options.document(Bill.class, mapping -> mapping.alias("bill").useNumericRevisions(true)));
            assertEquals("plain_java_one_off", store.getOptions().getDatabaseSchemaName());
            assertSame(store, getStore());
            assertTrue(store.mappingFor(Bill.class).getUseNumericRevisions());
            store.getStorage().applyAllConfiguredChangesToDatabase();

            UUID id = UUID.randomUUID();
            getSession().queueSqlCommand("insert into plain_java_one_off.mt_doc_bill (id, data, mt_version) values (?, ?::jsonb, 1)",
                id, store.getSerializer().toJson(new Bill(id, "dee", 5)));
            getSession().saveChanges();
            assertEquals(new Bill(id, "dee", 5), getSession().load(Bill.class, id));

            store.getAdvanced().getClean().deleteAllDocuments();
            assertNull(getSession().load(Bill.class, id));
        }
    }
}
