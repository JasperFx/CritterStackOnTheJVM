package critterstack.events;

import java.util.Objects;

/**
 * A strong-typed identifier carried by an event, for Dynamic Consistency Boundary support. JasperFx's {@code EventTag}.
 * The model only carries tags; tag registration and queries belong to the store.
 */
public record EventTag(Class<?> tagType, Object value) {
    public EventTag {
        Objects.requireNonNull(tagType, "tagType");
        Objects.requireNonNull(value, "value");
    }
}
