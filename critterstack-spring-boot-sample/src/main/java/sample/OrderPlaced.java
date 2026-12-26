package sample;

/** An event. */
public class OrderPlaced {
    public String customer = "";
    public int quantity;

    public static OrderPlaced of(Order order) {
        OrderPlaced placed = new OrderPlaced();
        placed.customer = order.customer;
        placed.quantity = order.quantity;
        return placed;
    }
}
