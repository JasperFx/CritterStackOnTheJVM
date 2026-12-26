package net.jasperfx.events;

/** A projected document an earlier stage of a composite projection stored. JasperFx's {@code IUpdatedEntity}. */
public interface UpdatedEntity extends CanWrapEvent {
    /** The document as it was stored. */
    Object entity();
}
