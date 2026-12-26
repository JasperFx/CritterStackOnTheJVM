package net.jasperfx.events;

/**
 * Where the messages a projection publishes from its side effects go: the outbox of whatever messaging the
 * application runs. JasperFx's {@code IMessageSink}, blocking.
 */
public interface MessageSink {
    void publish(Object message, String tenantId);

    /** Publishes with metadata. A sink that carries none publishes with the tenant alone. */
    default void publish(Object message, MessageMetadata metadata) {
        publish(message, metadata.tenantId());
    }
}
