package sample.orders;

import net.jasperfx.marten.CommandPipeline;
import org.springframework.stereotype.Service;

/** The same code in both modes: the pipeline publishes the events it appends, in the transaction that appends them. */
@Service
public class OrderHandler {
    private final CommandPipeline pipeline;
    private final OrderDecider decider = new OrderDecider();

    public OrderHandler(CommandPipeline pipeline) { this.pipeline = pipeline; }

    public void place(PlaceOrder command) { pipeline.handle(decider, command); }
}
