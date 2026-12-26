package sample.orders;

import net.jasperfx.marten.Decider;
import net.jasperfx.marten.NewEvent;

import java.util.List;
import java.util.UUID;

/** An order is placed once. The state is whether it was. */
class OrderDecider implements Decider<PlaceOrder, Boolean> {
    @Override
    public UUID streamId(PlaceOrder command) { return command.orderId(); }

    @Override
    public Boolean initial() { return false; }

    @Override
    public Boolean evolve(Boolean placed, String type, String json) { return placed || type.equals("order_placed"); }

    @Override
    public List<NewEvent> decide(PlaceOrder command, Boolean placed) {
        if (placed) return List.of();
        if (command.quantity() < 1) throw new IllegalArgumentException("an order needs a quantity");
        return List.of(new NewEvent("order_placed", "{\"quantity\": " + command.quantity() + "}"));
    }
}
