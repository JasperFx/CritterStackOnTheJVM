package sample;

import net.jasperfx.marten.DocumentSession;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import sample.orders.OrderPlaced;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode C. */
@TestPropertySource(properties = "critterstack.transactions.mode=joined")
class JoinedModeTests extends ModeTests {
    @Autowired TransactionTemplate transactions;
    @Autowired DocumentSession session;

    @Override
    void place(UUID order, int quantity) { transactions.executeWithoutResult(status -> super.place(order, quantity)); }

    /** The injected session belongs to the caller's transaction, and publishes what it appends as a command does. */
    @Test
    void the_other_module_hears_of_an_event_of_the_injected_session() {
        UUID order = UUID.randomUUID();
        transactions.executeWithoutResult(status -> session.getEvents().startStream(order, new OrderPlaced(order, 4)));
        eventually(() -> publications(order, "COMPLETED") == 1);
        assertThat(reservations(order)).isEqualTo(1);
    }

    @Test
    void a_caller_that_rolls_back_leaves_no_publication() {
        UUID order = UUID.randomUUID();
        transactions.executeWithoutResult(status -> { super.place(order, 3); status.setRollbackOnly(); });
        assertThat(events(order)).isZero();
        assertThat(publications(order)).isZero();
    }
}
