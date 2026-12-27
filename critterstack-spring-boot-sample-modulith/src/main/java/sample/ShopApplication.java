package sample;

import net.jasperfx.critterstack.spring.boot.StoreOptionsCustomizer;
import net.jasperfx.weasel.DbObjectName;
import net.jasperfx.weasel.tables.Table;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/** Two modules: {@code orders} appends events, and {@code inventory} is told of them after the commit. */
@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) { SpringApplication.run(ShopApplication.class, args); }

    /** The inventory's table, created and migrated with the store's own. The publication table is Modulith's. */
    @Bean
    StoreOptionsCustomizer inventory() {
        Table reservation = new Table(new DbObjectName("shop", "reservation"));
        reservation.addColumn("order_id", "uuid").asPrimaryKey();
        reservation.addColumn("quantity", "integer");
        return options -> options.addSchemaObject(reservation);
    }
}
