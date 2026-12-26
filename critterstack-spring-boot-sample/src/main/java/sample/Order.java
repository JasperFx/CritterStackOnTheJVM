package sample;

import java.util.UUID;

/** A document: one row of {@code mt_doc_order}. */
public class Order {
    public UUID id = UUID.randomUUID();
    public String customer = "";
    public int quantity;

    public static Order of(String customer, int quantity) {
        Order order = new Order();
        order.customer = customer;
        order.quantity = quantity;
        return order;
    }
}
