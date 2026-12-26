package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.critterstack.spring.JoinedTransactions;
import net.jasperfx.critterstack.spring.SpringStartedTransactions;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.SessionOptions;
import net.jasperfx.weasel.TransactionStrategy;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.ResourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.Arrays;

/**
 * The transaction mode of the store, checked when the application starts: the transaction manager of the modes that
 * have one, and that it manages the store's {@code DataSource}. Mode B in a JPA application with open-in-view on is
 * accepted with a warning.
 */
class StoreTransactions {
    private static final String MODE = "critterstack.transactions.mode";
    private static final String MANAGER = "critterstack.transactions.transaction-manager";
    private static final boolean JPA = ClassUtils.isPresent("org.springframework.orm.jpa.JpaTransactionManager", StoreTransactions.class.getClassLoader());
    private static final boolean MODULITH = ClassUtils.isPresent("net.jasperfx.critterstack.spring.modulith.PublishIncomingEventsBeforeCommit", StoreTransactions.class.getClassLoader());

    private final DocumentStore store;
    private final TransactionMode mode;
    private final PlatformTransactionManager transactionManager;

    StoreTransactions(DocumentStore store, CritterStackProperties properties, ListableBeanFactory beans) {
        this.store = store;
        this.mode = properties.getTransactions().getMode();
        if (mode != TransactionMode.OWNED && StringUtils.hasText(properties.getDatasource().getUrl())) {
            throw new CritterStackConfigurationException(
                "The store has a connection pool of its own (critterstack.datasource.url), and " + MODE + " is '" + text(mode) + "'. "
                    + "No Spring transaction can include work done on that pool.",
                "Remove critterstack.datasource.url so that the store uses the application's DataSource, or set " + MODE + "=owned.");
        }
        this.transactionManager = mode == TransactionMode.OWNED ? null : findTransactionManager(properties.getTransactions().getTransactionManager(), beans);
    }

    TransactionMode mode() { return mode; }

    /** The pipeline's strategy, or null for the pipeline's own default: transactions it owns. */
    private TransactionStrategy strategy() {
        DataSource dataSource = store.getOptions().getDataSource();
        return switch (mode) {
            case OWNED -> null;
            case SPRING_STARTED -> new SpringStartedTransactions(transactionManager, dataSource, store.getOptions().getResilience().pipelineOptions().getIsolation());
            case JOINED -> new JoinedTransactions(dataSource);
        };
    }

    /** The pipeline of the mode, with these options for its sessions. */
    CommandPipeline pipeline(SessionOptions sessions) {
        if (mode == TransactionMode.OWNED && MODULITH && ModulithListener.isIn(sessions)) {
            throw new CritterStackConfigurationException(
                "The application publishes the store's events to Spring Modulith (a PublishIncomingEventsBeforeCommit bean), and " + MODE + " is 'owned'. The store then commits "
                    + "transactions Spring knows nothing about: Modulith would write its publications outside them, and a command that is run again would leave publications of events that were never stored.",
                "Set " + MODE + "=spring-started, or " + MODE + "=joined to join the transaction of the calling @Transactional method.");
        }
        CommandPipeline.Builder builder = CommandPipeline.builder(store).sessionOptions(sessions);
        TransactionStrategy strategy = strategy();
        if (strategy != null) builder.transactionStrategy(strategy);
        return builder.build();
    }

    private PlatformTransactionManager findTransactionManager(String name, ListableBeanFactory beans) {
        String[] names = beans.getBeanNamesForType(PlatformTransactionManager.class);
        if (names.length == 0) {
            throw new CritterStackConfigurationException(
                MODE + " is '" + text(mode) + "', and the application has no transaction manager.",
                "Add one for the store's DataSource (Boot creates it with the application's single DataSource), or set " + MODE + "=owned.");
        }
        if (!StringUtils.hasText(name) && names.length > 1) {
            throw new CritterStackConfigurationException(
                MODE + " is '" + text(mode) + "', and the application has " + names.length + " transaction managers: " + String.join(", ", names) + ".",
                "Name the one that manages the store's DataSource with " + MANAGER + ".");
        }
        if (StringUtils.hasText(name) && !Arrays.asList(names).contains(name)) {
            throw new CritterStackConfigurationException(
                MANAGER + " is '" + name + "', and no transaction manager has that name.",
                "Use one of: " + String.join(", ", names) + ".");
        }
        String chosen = StringUtils.hasText(name) ? name : names[0];
        PlatformTransactionManager manager = beans.getBean(chosen, PlatformTransactionManager.class);
        DataSource managed = dataSourceOf(manager);
        if (managed != null && unwrap(managed) != unwrap(store.getOptions().getDataSource())) {
            throw new CritterStackConfigurationException(
                "The transaction manager '" + chosen + "' manages another DataSource than the store's, so the store's work would not be part of its transactions.",
                names.length > 1 ? "Name the one that manages the store's DataSource with " + MANAGER + ", or set " + MODE + "=owned."
                    : "Give the store the transaction manager's DataSource, or set " + MODE + "=owned.");
        }
        if (mode == TransactionMode.SPRING_STARTED && JPA && JpaManager.is(manager) && isOpenInView(beans)) {
            LogFactory.getLog(StoreTransactions.class).warn(
                MODE + " is '" + text(mode) + "', and this JPA application has open-in-view on, which Spring Boot does by default in a web application. "
                    + "A web request then keeps one database connection for every attempt of its commands. When that connection dies, the command cannot be run again: "
                    + "all its attempts fail on the dead connection, and the caller waits for each of them. Nothing is stored in part. Set spring.jpa.open-in-view=false.");
        }
        return manager;
    }

    /**
     * Whether an {@code EntityManager}, and with it its connection, stays open for a whole web request: Boot's interceptor,
     * or one or a filter of the application's own. Asked of the beans and not of {@code spring.jpa.open-in-view}, which
     * is on in every application and does something in a servlet application only.
     */
    private static boolean isOpenInView(ListableBeanFactory beans) {
        for (String name : new String[] { "OpenEntityManagerInViewInterceptor", "OpenEntityManagerInViewFilter" }) {
            Class<?> type;
            try {
                type = ClassUtils.forName("org.springframework.orm.jpa.support." + name, StoreTransactions.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                continue; // both need a web API that a JPA application without a web layer does not have
            }
            if (beans.getBeanNamesForType(type, true, false).length > 0) return true;
        }
        return false;
    }

    /** The DataSource a transaction manager says it manages; null when it does not say. A wrong one is then refused when a transaction is used. */
    private static DataSource dataSourceOf(PlatformTransactionManager manager) {
        if (JPA && JpaManager.is(manager)) return JpaManager.dataSourceOf(manager);
        return manager instanceof ResourceTransactionManager resources && resources.getResourceFactory() instanceof DataSource dataSource ? dataSource : null;
    }

    /** As Spring compares the keys of its transaction resources. */
    static Object unwrap(DataSource dataSource) { return TransactionSynchronizationUtils.unwrapResourceIfNecessary(dataSource); }

    static String text(TransactionMode mode) { return mode.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'); }

    /** Loaded only where spring-orm is present. */
    private static class JpaManager {
        static boolean is(PlatformTransactionManager manager) { return manager instanceof org.springframework.orm.jpa.JpaTransactionManager; }

        static DataSource dataSourceOf(PlatformTransactionManager manager) { return ((org.springframework.orm.jpa.JpaTransactionManager) manager).getDataSource(); }
    }

    /** Loaded only where critterstack-spring-modulith is present. */
    private static class ModulithListener {
        static boolean isIn(SessionOptions sessions) {
            return sessions.getListeners().stream().anyMatch(net.jasperfx.critterstack.spring.modulith.PublishIncomingEventsBeforeCommit.class::isInstance);
        }
    }
}
