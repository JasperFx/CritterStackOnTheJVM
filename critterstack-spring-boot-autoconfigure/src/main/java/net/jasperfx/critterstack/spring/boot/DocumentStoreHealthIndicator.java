package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentStore;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;

import java.sql.Connection;

/**
 * Up while the store's {@code DataSource} hands out a connection the server answers on. One round trip; it reads no
 * table, so it says nothing about the schema, which is checked at startup.
 */
class DocumentStoreHealthIndicator extends AbstractHealthIndicator {
    private final DocumentStore store;

    DocumentStoreHealthIndicator(DocumentStore store) {
        super("The document store's database cannot be reached");
        this.store = store;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) throws Exception {
        builder.withDetail("storeName", store.getStoreName()).withDetail("databaseSchemaName", store.getOptions().getDatabaseSchemaName());
        int seconds = (int) Math.max(1, store.getOptions().getCommandTimeout().toSeconds());
        try (Connection connection = store.getOptions().getDataSource().getConnection()) {
            if (connection.isValid(seconds)) builder.up();
            else builder.down().withDetail("error", "the server did not answer within " + seconds + " s");
        }
    }
}
