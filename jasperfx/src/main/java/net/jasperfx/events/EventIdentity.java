package net.jasperfx.events;

import java.util.function.Function;

/** The identity of an event's stream, typed: JasperFx's {@code EventIdentity.IdentityFor<T>}. Sources are cached per type. */
public final class EventIdentity {
    // shared-state: derived from the event class alone, so the same for every store; a ClassValue is collected with its class
    private static final ClassValue<Function<EventEnvelope<?>, ?>> SOURCES = new ClassValue<>() {
        @Override
        protected Function<EventEnvelope<?>, ?> computeValue(Class<?> type) {
            return IdentitySource.forEvents(type);
        }
    };

    private EventIdentity() {}

    public static <ID> ID identityFor(Class<ID> identityType, EventEnvelope<?> event) {
        return identityType.cast(SOURCES.get(identityType).apply(event));
    }
}
