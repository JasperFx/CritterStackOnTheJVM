package sample;

import net.jasperfx.marten.CommandPipeline;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Commands through the pipeline: the same code in every mode. The pipeline opens the session, saves it and, in the
 * modes that own their transaction, runs the command again when that is safe.
 */
@Service
public class OrderHandler {
    private final CommandPipeline pipeline;
    private final JdbcTemplate jdbc;

    public OrderHandler(CommandPipeline pipeline, JdbcTemplate jdbc) {
        this.pipeline = pipeline;
        this.jdbc = jdbc;
    }

    public void place(Order order) {
        pipeline.execute(order, (command, session) -> {
            session.store(command);
            session.getEvents().startStream(Order.class, command.id, OrderPlaced.of(command));
            // JdbcTemplate shares the transaction where Spring knows of it: spring-started and joined
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                jdbc.update("insert into orders.audit (order_id, note) values (?, ?)", command.id, "placed");
            }
            if (command.quantity < 1) throw new IllegalArgumentException("an order needs a quantity");
            return null;
        });
    }
}
