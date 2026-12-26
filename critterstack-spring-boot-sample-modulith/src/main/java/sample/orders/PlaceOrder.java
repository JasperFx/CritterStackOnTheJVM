package sample.orders;

import java.util.UUID;

/** A command. */
public record PlaceOrder(UUID orderId, int quantity) { }
