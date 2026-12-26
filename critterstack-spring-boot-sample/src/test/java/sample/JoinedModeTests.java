package sample;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Mode C. */
@TestPropertySource(properties = "critterstack.transactions.mode=joined")
class JoinedModeTests extends ModeTests {
    @Autowired JoinedOrderService service;
    @Autowired TransactionTemplate transactions;

    @Override
    boolean springKnowsTheTransaction() { return true; }

    @Override
    void place(Order order) { transactions.executeWithoutResult(status -> super.place(order)); }

    @Test
    void the_injected_session_is_saved_when_the_method_commits() {
        Order order = Order.of("Knight", 1);
        service.place(order, false);
        assertThat(queries.find(order.id)).isNotNull();
        assertThat(queries.history(order.id)).hasSize(1);
        assertThat(auditRows(order.id)).isEqualTo(1);
    }

    @Test
    void a_method_that_fails_leaves_nothing() {
        Order order = Order.of("Bishop", 1);
        assertThatThrownBy(() -> service.place(order, true)).hasMessage("changed our mind");
        assertThat(queries.find(order.id)).isNull();
        assertThat(queries.history(order.id)).isEmpty();
        assertThat(auditRows(order.id)).isZero();
    }

    @Test
    void two_commands_share_the_callers_transaction() {
        Order good = Order.of("Queen", 1); Order bad = Order.of("King", 0);
        assertThatThrownBy(() -> service.placeBoth(good, bad)).hasStackTraceContaining("an order needs a quantity");
        assertThat(queries.find(good.id)).isNull();
        service.placeBoth(good, Order.of("King", 1));
        assertThat(queries.find(good.id)).isNotNull();
    }

    @Test
    void outside_a_transaction_the_session_throws() {
        assertThatThrownBy(() -> service.findOutsideATransaction(java.util.UUID.randomUUID())).isInstanceOf(IllegalTransactionStateException.class);
    }
}
