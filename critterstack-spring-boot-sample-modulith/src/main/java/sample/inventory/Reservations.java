package sample.inventory;

import net.jasperfx.critterstack.spring.modulith.StreamEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Told of each event after its commit, on another thread and in a transaction of its own. Modulith keeps the publication until this returns. */
@Component
public class Reservations {
    private final JsonMapper json = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;

    public Reservations(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @ApplicationModuleListener
    public void on(StreamEvent event) {
        if (!event.getType().equals("order_placed")) return;
        int quantity = json.readTree(event.getJson()).path("quantity").asInt();
        if (quantity > 100) throw new IllegalStateException("not that many in stock");
        jdbc.update("insert into shop.reservation (order_id, quantity) values (?, ?)", event.getStream(), quantity);
    }
}
