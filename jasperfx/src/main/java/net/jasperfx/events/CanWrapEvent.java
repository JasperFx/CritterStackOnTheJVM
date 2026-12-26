package net.jasperfx.events;

/** Something a composite projection's earlier stage recorded, handed to the later stages as an event. */
public interface CanWrapEvent {
    /** This, as the data of an event of its tenant. */
    Event<?> toEvent();
}
