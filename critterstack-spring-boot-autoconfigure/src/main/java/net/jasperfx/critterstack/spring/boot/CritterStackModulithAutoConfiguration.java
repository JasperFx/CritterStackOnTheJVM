package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.critterstack.spring.modulith.PublicationFoldIn;
import net.jasperfx.critterstack.spring.modulith.PublishIncomingEventsBeforeCommit;
import net.jasperfx.marten.DocumentStore;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.modulith.events.core.EventPublicationRepository;
import org.springframework.modulith.events.core.EventSerializer;
import org.springframework.modulith.events.jdbc.JdbcRepositorySettings;

/**
 * The store's events for Spring Modulith (#13): the session listener {@link PublishIncomingEventsBeforeCommit}, which
 * {@link StoreConfigurations} adds to the sessions of the command pipeline and to the injected one, and, with
 * Modulith's JDBC registry, the {@link PublicationFoldIn} that puts Modulith's inserts into the store's own round trip.
 * In the transaction modes {@code spring-started} and {@code joined}; {@link StoreTransactions} refuses the listener in
 * the mode {@code owned}.
 */
@AutoConfiguration(after = { CritterStackAutoConfiguration.class, CritterStackEventSerializerAutoConfiguration.class },
    afterName = "org.springframework.modulith.events.jdbc.JdbcEventPublicationAutoConfiguration")
@ConditionalOnClass({ PublishIncomingEventsBeforeCommit.class, EventPublicationRepository.class })
@ConditionalOnSingleCandidate(DocumentStore.class)
public final class CritterStackModulithAutoConfiguration {
    /** Beside any other listener: a second outbox is a second {@code DocumentSessionListener} bean. */
    @Bean
    @ConditionalOnMissingBean
    PublishIncomingEventsBeforeCommit critterStackPublishIncomingEvents(ApplicationEventPublisher publisher, DocumentStore store, StoreTransactions transactions,
                                                                        ObjectProvider<PublicationFoldIn> foldIn, ListableBeanFactory beans) {
        if (transactions.mode() != TransactionMode.OWNED) ModulithRegistry.requireInTheStoresTransactions(beans, store);
        return new PublishIncomingEventsBeforeCommit(publisher, foldIn.getIfAvailable());
    }

    /** Modulith's JDBC registry, by the name of its repository: the only one whose insert the store can write. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(JdbcRepositorySettings.class)
    @ConditionalOnBean(name = ModulithRegistry.JDBC_REPOSITORY, value = JdbcRepositorySettings.class)
    @ConditionalOnProperty(name = ModulithRegistry.FOLD_IN, havingValue = "true", matchIfMissing = true)
    static class FoldIn {
        @Bean
        @ConditionalOnMissingBean
        PublicationFoldIn critterStackPublicationFoldIn(EventSerializer serializer, JdbcRepositorySettings settings, Environment environment) {
            return new PublicationFoldIn(serializer, ModulithRegistry.schemaToFoldInto(settings, environment));
        }

        /** In front of Modulith's repository in place: a second repository bean would be one too many for Modulith, and hide a registry too many. */
        @Bean
        static BeanPostProcessor critterStackPublicationFoldInPostProcessor(ObjectProvider<PublicationFoldIn> foldIn) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return name.equals(ModulithRegistry.JDBC_REPOSITORY) && bean instanceof EventPublicationRepository repository
                        ? foldIn.getObject().wrap(repository) : bean;
                }
            };
        }
    }
}
