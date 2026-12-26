package net.jasperfx.events;

import java.util.Objects;
import net.jasperfx.events.daemon.ActionType;

/**
 * Synthetic event data telling the later stages of a composite projection that an earlier stage stored a
 * document. It is a {@link References}, so a later stage also reads the document as a reference. JasperFx's
 * {@code Updated<T>}.
 */
public final class Updated<T> extends References<T> implements UpdatedEntity {
    private final String tenantId;
    private final ActionType action;

    public Updated(String tenantId, T entity, ActionType action) {
        super(entity);
        this.tenantId = tenantId;
        this.action = Objects.requireNonNull(action, "action");
    }

    public String tenantId() { return tenantId; }

    /** What the earlier stage did with the document. */
    public ActionType action() { return action; }

    @Override
    public Event<Updated<T>> toEvent() {
        return Event.of(this).tenantId(tenantId);
    }

    @Override
    public boolean equals(Object other) {
        return super.equals(other) && Objects.equals(tenantId, ((Updated<?>) other).tenantId) && action == ((Updated<?>) other).action;
    }

    @Override
    public int hashCode() { return Objects.hash(entity(), tenantId, action); }

    @Override
    public String toString() { return "Updated[" + tenantId + ", " + entity() + ", " + action + "]"; }
}
