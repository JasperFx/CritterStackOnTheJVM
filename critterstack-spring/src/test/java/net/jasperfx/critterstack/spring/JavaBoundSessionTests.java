package net.jasperfx.critterstack.spring;

import com.zaxxer.hikari.HikariDataSource;
import net.jasperfx.marten.DocumentAlias;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.SessionOptions;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.WriteRetryRuleSet;
import net.jasperfx.marten.test.TestDatabase;
import net.jasperfx.marten.test.TestSchemas;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Mode C as a Java application writes it: a {@code DocumentSession} injected into a singleton service. */
class JavaBoundSessionTests {
    static final String SCHEMA = "spring_bound_java";

    @DocumentAlias("shipment")
    public static class Shipment {
        public UUID id = UUID.randomUUID();
        public String carrier = "";
    }

    public static class ShipmentBooked {
        public String carrier = "";
    }

    static class ShippingService {
        private final DocumentSession session;
        private final JdbcTemplate jdbc;

        ShippingService(DocumentSession session, JdbcTemplate jdbc) {
            this.session = session;
            this.jdbc = jdbc;
        }

        @Transactional
        public UUID book(String carrier, boolean fail) {
            Shipment shipment = new Shipment();
            shipment.carrier = carrier;
            session.store(shipment);
            ShipmentBooked booked = new ShipmentBooked();
            booked.carrier = carrier;
            session.getEvents().startStream(shipment.id, booked);
            session.saveChanges(); // so that the plain SQL below sees the row
            assertEquals(1L, jdbc.queryForObject("select count(*) from spring_bound_java.mt_doc_shipment where id = ?", Long.class, shipment.id));
            if (fail) throw new IllegalStateException(shipment.id.toString());
            return shipment.id;
        }

        @Transactional(readOnly = true)
        public Shipment find(UUID id) {
            return session.load(Shipment.class, id);
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Application {
        @Bean(destroyMethod = "close") HikariDataSource dataSource() { return Db.INSTANCE.dataSource(false, 4, java.util.Map.of(), 2_000L); }
        @Bean JdbcTransactionManager transactionManager(DataSource dataSource) { return new JdbcTransactionManager(dataSource); }
        @Bean JdbcTemplate jdbcTemplate(DataSource dataSource) { return new JdbcTemplate(dataSource); }

        @Bean(destroyMethod = "close") DocumentStore documentStore(DataSource dataSource) {
            return StoreOptions.builder(dataSource).databaseSchemaName(SCHEMA)
                .resilience(resilience -> resilience.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY))
                .buildStore();
        }

        @Bean DocumentSession documentSession(DocumentStore store) {
            return new TransactionBoundSession(store, SessionOptions.builder().build());
        }

        @Bean ShippingService shippingService(DocumentSession session, JdbcTemplate jdbc) { return new ShippingService(session, jdbc); }
    }

    @Test
    void a_java_service_uses_an_injected_session() {
        TestSchemas.drop(TestDatabase.current().dataSource(), SCHEMA);
        try (var context = new AnnotationConfigApplicationContext(Application.class)) {
            context.getBean(DocumentStore.class).getStorage().applyAllConfiguredChangesToDatabase();
            ShippingService service = context.getBean(ShippingService.class);
            UUID booked = service.book("ups", false);
            assertEquals("ups", service.find(booked).carrier);
            var failure = assertThrows(IllegalStateException.class, () -> service.book("dhl", true));
            assertNull(service.find(UUID.fromString(failure.getMessage())));
            DocumentSession session = context.getBean(DocumentSession.class);
            assertNotNull(session.getStore());
            assertThrows(IllegalTransactionStateException.class, () -> session.load(Shipment.class, booked));
        }
    }
}
