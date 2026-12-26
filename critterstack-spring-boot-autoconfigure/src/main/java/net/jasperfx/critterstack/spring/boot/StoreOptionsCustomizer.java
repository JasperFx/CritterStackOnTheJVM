package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.StoreOptions;

/**
 * Configures the store the starter builds: document types, events, projections, JSON settings, everything
 * {@link StoreOptions.Builder} has. Declare any number of beans; they are called in {@code @Order}, after the
 * {@code critterstack.*} properties were applied, so a customizer wins over a property.
 *
 * <pre>{@code
 * @Bean
 * StoreOptionsCustomizer orders() {
 *     return options -> options
 *         .document(Order.class, m -> m.useOptimisticConcurrency(true))
 *         .events(e -> e.streamIdentity(StreamIdentity.AS_STRING));
 * }
 * }</pre>
 *
 * It is not called for a {@code DocumentStore} the application builds itself.
 */
@FunctionalInterface
public interface StoreOptionsCustomizer {
    void customize(StoreOptions.Builder options);
}
