package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.critterstack.spring.TransactionBoundSession;
import net.jasperfx.marten.CommandPipeline;
import org.springframework.boot.sql.init.dependency.AbstractBeansOfTypeDependsOnDatabaseInitializationDetector;

import java.util.Set;

/**
 * Tells Boot which beans need an initialized database: the pipeline and the session. Not the store, which the schema
 * initializer itself needs; a bean that uses the store while it is created asks for
 * {@code @DependsOnDatabaseInitialization} itself.
 */
class CritterStackDependsOnDatabaseInitializationDetector extends AbstractBeansOfTypeDependsOnDatabaseInitializationDetector {
    @Override
    protected Set<Class<?>> getDependsOnDatabaseInitializationBeanTypes() {
        return Set.of(CommandPipeline.class, TransactionBoundSession.class);
    }
}
