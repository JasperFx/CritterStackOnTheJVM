package sample;

import net.jasperfx.critterstack.spring.boot.StoreOptionsCustomizer;
import net.jasperfx.weasel.DbObjectName;
import net.jasperfx.weasel.tables.Table;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/** An order service: orders are documents, and what happens to them is kept as events. */
@SpringBootApplication
public class OrdersApplication {
    public static void main(String[] args) { SpringApplication.run(OrdersApplication.class, args); }

    /** What the store has to know about the application. The connection, the schema's name and the mode are properties. */
    @Bean
    StoreOptionsCustomizer orders() {
        // a table of the application's own, created and migrated with the store's
        Table audit = new Table(new DbObjectName("orders", "audit"));
        audit.addColumn("order_id", "uuid").asPrimaryKey();
        audit.addColumn("note", "varchar");

        return options -> options
            .registerDocumentType(Order.class)
            .events(events -> events.addEventType(OrderPlaced.class))
            .addSchemaObject(audit);
    }
}
