package net.jasperfx.critterstack.spring.boot;

import org.springframework.boot.sql.init.dependency.AbstractBeansOfTypeDatabaseInitializerDetector;
import org.springframework.core.Ordered;

import java.util.Set;

/** Tells Boot that {@link CritterStackSchemaInitializer} initializes a database, last of all: after Flyway, Liquibase and the SQL scripts. */
class CritterStackDatabaseInitializerDetector extends AbstractBeansOfTypeDatabaseInitializerDetector {
    @Override
    protected Set<Class<?>> getDatabaseInitializerBeanTypes() {
        return Set.of(CritterStackSchemaInitializer.class);
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10; // the SQL scripts are at LOWEST_PRECEDENCE - 100
    }
}
