package sample.orders;

import java.util.UUID;

/** An event: stored in the order's stream, and what the other modules listen to. */
public record OrderPlaced(UUID orderId, int quantity) { }
