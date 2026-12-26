package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;

/** The health contributor {@code critterstack}; off with {@code management.health.critterstack.enabled=false}. */
@AutoConfiguration(after = CritterStackAutoConfiguration.class)
@ConditionalOnClass({ HealthIndicator.class, ConditionalOnEnabledHealthIndicator.class })
@ConditionalOnSingleCandidate(DocumentStore.class)
@ConditionalOnEnabledHealthIndicator("critterstack")
public final class CritterStackHealthContributorAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(name = "critterstackHealthIndicator")
    DocumentStoreHealthIndicator critterstackHealthIndicator(DocumentStore store) {
        return new DocumentStoreHealthIndicator(store);
    }
}
