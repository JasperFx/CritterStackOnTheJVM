package sample;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the sample does whatever the transaction mode; one sub-class for each. */
@SpringBootTest
@Import(PostgresContainer.class)
abstract class ModeTests {
    @Autowired OrderHandler handler;
    @Autowired OrderQueries queries;
    @Autowired JdbcTemplate jdbc;
    @Autowired HealthEndpoint health;

    /** Whether work of JdbcTemplate's is part of a command's transaction. */
    abstract boolean springKnowsTheTransaction();

    /** A command as its caller calls it: in the mode joined the caller has the transaction. */
    void place(Order order) { handler.place(order); }

    long auditRows(UUID id) { return jdbc.queryForObject("select count(*) from orders.audit where order_id = ?", Long.class, id); }

    @Test
    void a_command_stores_the_document_and_the_event() {
        Order order = Order.of("Rook", 3);
        place(order);
        assertThat(queries.find(order.id).customer).isEqualTo("Rook");
        assertThat(queries.history(order.id)).singleElement().satisfies(event -> assertThat(((OrderPlaced) event.data()).quantity).isEqualTo(3));
        assertThat(auditRows(order.id)).isEqualTo(springKnowsTheTransaction() ? 1 : 0);
    }

    @Test
    void a_command_that_fails_leaves_nothing() {
        Order order = Order.of("Pawn", 0);
        assertThatThrownBy(() -> place(order)).hasStackTraceContaining("an order needs a quantity");
        assertThat(queries.find(order.id)).isNull();
        assertThat(queries.history(order.id)).isEmpty();
        assertThat(auditRows(order.id)).isZero();
    }

    @Test
    void the_application_is_healthy() { assertThat(health.healthForPath("critterstack").getStatus()).isEqualTo(Status.UP); }
}
