package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentStore;
import org.springframework.boot.actuate.autoconfigure.endpoint.condition.ConditionalOnAvailableEndpoint;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;

/** The Actuator endpoint {@code critterstack}, once it is exposed. */
@AutoConfiguration(after = CritterStackAutoConfiguration.class)
@ConditionalOnClass({ Endpoint.class, ConditionalOnAvailableEndpoint.class })
@ConditionalOnAvailableEndpoint(CritterStackEndpoint.class)
@ConditionalOnSingleCandidate(DocumentStore.class)
public final class CritterStackEndpointAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    CritterStackEndpoint critterStackEndpoint(DocumentStore store, CritterStackProperties properties) {
        return new CritterStackEndpoint(store, properties.getTransactions().getMode());
    }
}
