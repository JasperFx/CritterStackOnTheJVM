package sample;

import net.jasperfx.marten.DocumentSession;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** The mode joined: the injected session is the one of the current transaction, saved once when it commits. */
@Service
@ConditionalOnProperty(name = "critterstack.transactions.mode", havingValue = "joined")
public class JoinedOrderService {
    private final DocumentSession session;
    private final JdbcTemplate jdbc;
    private final OrderHandler handler;

    public JoinedOrderService(DocumentSession session, JdbcTemplate jdbc, OrderHandler handler) {
        this.session = session;
        this.jdbc = jdbc;
        this.handler = handler;
    }

    /** One transaction: the document, the event and the row of the application's own. */
    @Transactional
    public void place(Order order, boolean fail) {
        session.store(order);
        session.getEvents().startStream(Order.class, order.id, OrderPlaced.of(order));
        jdbc.update("insert into orders.audit (order_id, note) values (?, ?)", order.id, "placed");
        if (fail) throw new IllegalStateException("changed our mind");
    }

    /** Two commands of the pipeline's in the caller's one transaction. */
    @Transactional
    public void placeBoth(Order first, Order second) {
        handler.place(first);
        handler.place(second);
    }

    public Order findOutsideATransaction(UUID id) { return session.load(Order.class, id); }
}
