package sample.inventory;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;
import sample.orders.OrderPlaced;

/** Told of each placed order after its commit, on another thread and in a transaction of its own. Modulith keeps the publication until this returns. */
@Component
public class Reservations {
    private final JdbcTemplate jdbc;

    public Reservations(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @ApplicationModuleListener
    public void on(OrderPlaced event) {
        if (event.quantity() > 100) throw new IllegalStateException("not that many in stock");
        jdbc.update("insert into shop.reservation (order_id, quantity) values (?, ?)", event.orderId(), event.quantity());
    }
}
