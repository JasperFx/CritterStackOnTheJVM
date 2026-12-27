package sample.orders;

import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentSession;
import org.springframework.stereotype.Service;

/** The same code in both modes: the events a command appends are published in the transaction that stores them. */
@Service
public class OrderHandler {
    private final CommandPipeline pipeline;

    public OrderHandler(CommandPipeline pipeline) { this.pipeline = pipeline; }

    /** An order is placed once. */
    public void place(PlaceOrder command) { pipeline.execute(command, OrderHandler::handle); }

    private static boolean handle(PlaceOrder command, DocumentSession session) {
        if (session.getEvents().fetchStreamState(command.orderId()) != null) return false;
        if (command.quantity() < 1) throw new IllegalArgumentException("an order needs a quantity");
        session.getEvents().startStream(command.orderId(), new OrderPlaced(command.orderId(), command.quantity()));
        return true;
    }
}
