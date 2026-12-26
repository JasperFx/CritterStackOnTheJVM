package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentStore;
import org.springframework.beans.factory.InitializingBean;

/**
 * Applies, or asserts, a store's schema while the application starts. It is a database initializer as Flyway's is:
 * Boot runs it after the Flyway and Liquibase migrations and the SQL scripts, and creates the beans that depend on
 * database initialization (the pipeline, the session, {@code JdbcTemplate}, JPA) after it. Every change goes through
 * the store's own migration.
 */
public class CritterStackSchemaInitializer implements InitializingBean {
    private final DocumentStore store;
    private final SchemaAction action;

    public CritterStackSchemaInitializer(DocumentStore store, SchemaAction action) {
        this.store = store;
        this.action = action;
    }

    @Override
    public void afterPropertiesSet() {
        switch (action) {
            case APPLY -> store.getStorage().applyAllConfiguredChangesToDatabase();
            case ASSERT -> store.getStorage().assertDatabaseMatchesConfiguration();
            case NONE -> { }
        }
    }
}
