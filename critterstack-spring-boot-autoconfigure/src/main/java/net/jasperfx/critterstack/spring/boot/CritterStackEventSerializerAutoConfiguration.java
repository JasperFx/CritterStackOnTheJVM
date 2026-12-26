package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.critterstack.spring.modulith.StoreEventSerializer;
import net.jasperfx.marten.DocumentStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;
import org.springframework.modulith.events.core.EventSerializer;
import tools.jackson.databind.JacksonModule;

/**
 * Spring Modulith's {@link EventSerializer} on the store's JSON (#13), with the {@link JacksonModule} beans of the
 * context, as Modulith's own takes them. Before Modulith's two Jackson configurations, which back off for it, and
 * behind an {@code EventSerializer} of the application's.
 */
@AutoConfiguration(after = CritterStackAutoConfiguration.class, beforeName = {
    "org.springframework.modulith.events.jackson.JacksonEventSerializationConfiguration",
    "org.springframework.modulith.events.jackson2.Jackson2EventSerializationConfiguration" })
@ConditionalOnClass({ StoreEventSerializer.class, EventSerializer.class })
@ConditionalOnSingleCandidate(DocumentStore.class)
public final class CritterStackEventSerializerAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(EventSerializer.class)
    StoreEventSerializer critterStackEventSerializer(DocumentStore store, ObjectProvider<JacksonModule> modules) {
        return new StoreEventSerializer(store.getSerializer(), modules.orderedStream().toList());
    }
}
