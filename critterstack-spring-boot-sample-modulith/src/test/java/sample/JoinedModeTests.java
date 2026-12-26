package sample;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode C. */
@TestPropertySource(properties = "critterstack.transactions.mode=joined")
class JoinedModeTests extends ModeTests {
    @Autowired TransactionTemplate transactions;

    @Override
    void place(UUID order, int quantity) { transactions.executeWithoutResult(status -> super.place(order, quantity)); }

    @Test
    void a_caller_that_rolls_back_leaves_no_publication() {
        UUID order = UUID.randomUUID();
        transactions.executeWithoutResult(status -> { super.place(order, 3); status.setRollbackOnly(); });
        assertThat(events(order)).isZero();
        assertThat(publications(order)).isZero();
    }
}
