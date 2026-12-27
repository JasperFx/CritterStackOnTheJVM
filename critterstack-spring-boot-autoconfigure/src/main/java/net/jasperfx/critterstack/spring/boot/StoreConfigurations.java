package net.jasperfx.critterstack.spring.boot;

import com.zaxxer.hikari.HikariDataSource;
import net.jasperfx.critterstack.spring.TransactionBoundSession;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.CorrelationSource;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentSessionListener;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.SessionOptions;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.weasel.StoreObserver;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;

/**
 * What {@link CritterStackAutoConfiguration} imports, in this order. Not nested in it: Spring processes the nested
 * classes of a configuration in no promised order, and the conditions on the services have to see the store.
 */
abstract class StoreConfigurations {
    /** The name of the bean that is the store's own connection pool, where {@code critterstack.datasource.url} is set. */
    static final String OWN_POOL = "critterStackDataSource";

    private static DocumentStore buildStore(CritterStackProperties properties, DataSource dataSource, ObjectProvider<StoreObserver> observer,
                                            ObjectProvider<CorrelationSource> correlationSource, ObjectProvider<StoreOptionsCustomizer> customizers) {
        StoreOptions.Builder options = StoreOptions.builder(dataSource)
            .storeName(properties.getStoreName())
            .databaseSchemaName(properties.getDatabaseSchemaName())
            .commandTimeout(properties.getCommandTimeout())
            .autoCreate(properties.getSchema().getAutoCreate())
            .resilience(r -> r.writeRetryRules(properties.getWriteRetryRules()));
        observer.ifAvailable(options::observer);
        correlationSource.ifAvailable(options::correlationSource);
        customizers.orderedStream().forEach(customizer -> customizer.customize(options));
        return options.buildStore();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty("critterstack.datasource.url")
    @ConditionalOnClass(HikariDataSource.class)
    @ConditionalOnMissingBean(DocumentStore.class)
    static class StoreOnItsOwnPool {
        /** Not a default candidate: the application's own {@code DataSource} and Boot's conditions on it never see this one. */
        @Bean(name = OWN_POOL, defaultCandidate = false)
        @ConfigurationProperties("critterstack.datasource.hikari")
        HikariDataSource critterStackDataSource(CritterStackProperties properties) {
            CritterStackProperties.Datasource settings = properties.getDatasource();
            HikariDataSource pool = DataSourceBuilder.create().type(HikariDataSource.class)
                .url(settings.getUrl()).username(settings.getUsername()).password(settings.getPassword()).build();
            pool.setPoolName(properties.getStoreName());
            return pool;
        }

        @Bean
        DocumentStore documentStore(CritterStackProperties properties, @Qualifier(OWN_POOL) DataSource dataSource, ObjectProvider<StoreObserver> observer,
                                    ObjectProvider<CorrelationSource> correlationSource, ObjectProvider<StoreOptionsCustomizer> customizers) {
            return buildStore(properties, dataSource, observer, correlationSource, customizers);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnSingleCandidate(DataSource.class)
    @ConditionalOnMissingBean(DocumentStore.class)
    static class StoreOnTheApplicationsDataSource {
        @Bean
        DocumentStore documentStore(CritterStackProperties properties, DataSource dataSource, ObjectProvider<StoreObserver> observer,
                                    ObjectProvider<CorrelationSource> correlationSource, ObjectProvider<StoreOptionsCustomizer> customizers) {
            if (StringUtils.hasText(properties.getDatasource().getUrl())) {
                // the configuration above stepped aside: never use another database than the one that was asked for
                throw new CritterStackConfigurationException(
                    "critterstack.datasource.url asks for a connection pool of the store's own, and HikariCP is not on the classpath.",
                    "Add com.zaxxer:HikariCP, or remove critterstack.datasource.url so that the store uses the application's DataSource.");
            }
            return buildStore(properties, dataSource, observer, correlationSource, customizers);
        }
    }

    /** What works with the application's one store, whoever built it. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnSingleCandidate(DocumentStore.class)
    static class StoreServices {
        @Bean
        @ConditionalOnMissingBean
        CritterStackSchemaInitializer critterStackSchemaInitializer(DocumentStore store, CritterStackProperties properties) {
            return new CritterStackSchemaInitializer(store, properties.getSchema().startupAction());
        }

        @Bean
        StoreTransactions critterStackTransactions(DocumentStore store, CritterStackProperties properties, ListableBeanFactory beans) {
            return new StoreTransactions(store, properties, beans);
        }

        @Bean
        @ConditionalOnMissingBean
        CommandPipeline commandPipeline(StoreTransactions transactions, ObjectProvider<DocumentSessionListener> listeners) {
            return transactions.pipeline(sessions(listeners));
        }

        /** Mode C's session (#11). In the other modes a session belongs to whoever opens it, and there is none to inject. */
        @Bean
        @ConditionalOnProperty(name = "critterstack.transactions.mode", havingValue = "joined")
        @ConditionalOnMissingBean(DocumentSession.class)
        TransactionBoundSession documentSession(DocumentStore store, ObjectProvider<DocumentSessionListener> listeners) {
            return new TransactionBoundSession(store, sessions(listeners));
        }

        /**
         * The options of the sessions the starter opens, with the application's {@link DocumentSessionListener} beans in
         * their order. A session the application opens from the store has none of them: a listener of every session is
         * the store's ({@code StoreOptions.Builder.listener}, in a {@link StoreOptionsCustomizer}).
         */
        private static SessionOptions sessions(ObjectProvider<DocumentSessionListener> listeners) {
            SessionOptions.Builder options = SessionOptions.builder();
            listeners.orderedStream().forEach(options::listener);
            return options.build();
        }
    }
}
