package net.jasperfx.projections;

/**
 * An aggregate has no way to begin with the event that came first for it. JasperFx's
 * {@code InvalidEventToStartAggregateException}; the message names the JVM's ways to begin an aggregate where
 * JasperFx's names .NET's constructors and {@code Create} methods.
 *
 * <p>It is never a transient failure: the same event gives the same answer on every attempt.
 */
public class InvalidEventToStartAggregateException extends RuntimeException {
    public InvalidEventToStartAggregateException(Class<?> aggregateType, Class<?> projectionType, Class<?> eventType) {
        super(toMessage(aggregateType, projectionType, eventType));
    }

    /** The message; {@code projectionType} may be null for an aggregate with no projection class of its own. */
    public static String toMessage(Class<?> aggregateType, Class<?> projectionType, Class<?> eventType) {
        var aggregate = aggregateType.getSimpleName();
        var event = eventType.getSimpleName();
        var text = new StringBuilder();
        text.append("An aggregation projection for aggregate type ").append(aggregateType.getName())
            .append(" cannot be created by event type ").append(eventType.getName()).append('\n');
        text.append("This error usually occurs when an unexpected event type is the first event encountered for this type of projected aggregate\n");
        text.append("The valid options for starting a new projected aggregate for the event type would be:\n");
        if (projectionType != null) {
            text.append(projectionType.getName()).append(".evolve returning a ").append(aggregate)
                .append(" for a null snapshot and a ").append(event).append('\n');
        }
        text.append("A constructor of ").append(aggregate).append(" with no parameters, or a create(").append(event)
            .append(") method, for an aggregate with conventional methods\n");
        return text.toString();
    }
}
