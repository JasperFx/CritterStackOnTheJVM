package sample;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import sample.orders.OrderHandler;
import sample.orders.PlaceOrder;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the sample does in either transaction mode; one sub-class for each. */
@SpringBootTest
@Import(PostgresContainer.class)
abstract class ModeTests {
    @Autowired OrderHandler handler;
    @Autowired JdbcTemplate jdbc;
    @Autowired FailedEventPublications failed;

    /** A command as its caller calls it: in the mode joined the caller has the transaction. */
    void place(UUID order, int quantity) { handler.place(new PlaceOrder(order, quantity)); }

    long events(UUID order) { return jdbc.queryForObject("select count(*) from shop.mt_events where stream_id = ?", Long.class, order); }

    long reservations(UUID order) { return jdbc.queryForObject("select count(*) from shop.reservation where order_id = ?", Long.class, order); }

    long publications(UUID order, String status) {
        return jdbc.queryForObject("select count(*) from modulith.event_publication where serialized_event like ? and status = ?", Long.class, "%" + order + "%", status);
    }

    long publications(UUID order) { return jdbc.queryForObject("select count(*) from modulith.event_publication where serialized_event like ?", Long.class, "%" + order + "%"); }

    static void eventually(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("within 10 seconds").isLessThan(deadline);
            try { Thread.sleep(20); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }
    }

    @Test
    void the_other_module_hears_of_a_placed_order() {
        UUID order = UUID.randomUUID();
        place(order, 3);
        eventually(() -> publications(order, "COMPLETED") == 1);
        assertThat(events(order)).isEqualTo(1);
        assertThat(reservations(order)).isEqualTo(1);
        place(order, 3); // nothing appended, nothing published
        assertThat(publications(order)).isEqualTo(1);
    }

    @Test
    void a_refused_command_leaves_no_event_and_no_publication() {
        UUID order = UUID.randomUUID();
        assertThatThrownBy(() -> place(order, 0)).hasStackTraceContaining("an order needs a quantity");
        assertThat(events(order)).isZero();
        assertThat(publications(order)).isZero();
    }

    @Test
    void a_listener_that_fails_leaves_the_publication_to_submit_again() {
        UUID order = UUID.randomUUID();
        place(order, 101);
        eventually(() -> publications(order, "FAILED") == 1);
        assertThat(events(order)).isEqualTo(1);
        failed.resubmit(ResubmissionOptions.defaults());
        eventually(() -> jdbc.queryForObject("select count(*) from modulith.event_publication where serialized_event like ? and completion_attempts = 2 and status = 'FAILED'",
            Long.class, "%" + order + "%") == 1);
        assertThat(reservations(order)).isZero();
    }
}
