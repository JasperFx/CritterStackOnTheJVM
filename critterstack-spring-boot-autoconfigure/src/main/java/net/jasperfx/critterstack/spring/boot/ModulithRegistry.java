package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.critterstack.spring.modulith.PublicationFoldIn;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.weasel.Identifier;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.core.EventPublicationRepository;
import org.springframework.modulith.events.jdbc.JdbcRepositorySettings;

/** What the startup asks of Spring Modulith's event publication registry (#13). */
abstract class ModulithRegistry {
    static final String FOLD_IN = "critterstack.modulith.fold-in";
    static final String JDBC_REPOSITORY = "jdbcEventPublicationRepository";
    private static final String SCHEMA = "spring.modulith.events.jdbc.schema";
    private static final String LEGACY = "spring.modulith.events.jdbc.use-legacy-structure";
    private static final String OWN_LISTENER = "declare the listener yourself, @Bean PublishIncomingEventsBeforeCommit events(ApplicationEventPublisher publisher), and accept that";

    private ModulithRegistry() { }

    /**
     * Refuses a registry whose publications cannot be part of the store's transaction: a command that is run again
     * would leave publications of events that were never stored, which is why the mode {@code owned} is refused too.
     * The JPA registry writes through the transaction manager {@link StoreTransactions} has checked. With no registry
     * the listeners are told in memory, as in any application of Modulith's without one.
     */
    static void requireInTheStoresTransactions(ListableBeanFactory beans, DocumentStore store) {
        for (String name : beans.getBeanNamesForType(EventPublicationRepository.class)) {
            if (name.equals(JDBC_REPOSITORY)) {
                JdbcTemplate jdbc = beans.getBeanProvider(JdbcTemplate.class).getIfUnique();
                if (jdbc != null && jdbc.getDataSource() != null && StoreTransactions.unwrap(jdbc.getDataSource()) != StoreTransactions.unwrap(store.getOptions().getDataSource())) {
                    throw new CritterStackConfigurationException(
                        "Spring Modulith's JDBC registry writes its publications to another DataSource than the store's, so they would not be part of the store's transactions.",
                        "Give Modulith the store's DataSource (its JdbcTemplate is the application's primary one), or " + OWN_LISTENER + ".");
                }
            } else {
                String type = AopUtils.getTargetClass(beans.getBean(name)).getName();
                String database = type.startsWith("org.springframework.modulith.events.mongodb.") ? "MongoDB" : type.startsWith("org.springframework.modulith.events.neo4j.") ? "Neo4j" : null;
                if (database != null) {
                    throw new CritterStackConfigurationException(
                        "Spring Modulith's event publication registry is the one for " + database + ", so its publications would not be part of the store's transactions.",
                        "Use Modulith's JDBC registry (spring-modulith-events-jdbc) on the store's DataSource, or " + OWN_LISTENER + ".");
                }
            }
        }
    }

    /** The schema of Modulith's table, or null for the search path's. Refuses what the store's insert cannot follow. */
    static Identifier schemaToFoldInto(JdbcRepositorySettings settings, Environment environment) {
        if (Binder.get(environment).bind(LEGACY, Boolean.class).orElse(false)) {
            throw new CritterStackConfigurationException(
                LEGACY + " is true, and " + FOLD_IN + " is on. The store writes Modulith's publications in its own round trip, in Modulith's current table structure and not in the legacy one.",
                "Set " + FOLD_IN + "=false to keep the legacy table, with one more round trip for each publication, or move the table to Modulith's current structure and remove " + LEGACY + ".");
        }
        try {
            return PublicationFoldIn.schemaOf(settings.getSchema());
        } catch (IllegalArgumentException e) {
            throw new CritterStackConfigurationException(
                SCHEMA + " is '" + settings.getSchema() + "', which is not the name of one schema, and " + FOLD_IN + " is on.",
                "Set " + SCHEMA + " to a schema's name, in double quotes when it has upper-case letters or other characters, or set " + FOLD_IN + "=false.");
        }
    }
}
