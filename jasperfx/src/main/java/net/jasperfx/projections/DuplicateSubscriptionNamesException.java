package net.jasperfx.projections;

/** Two projections or subscriptions of one store have the same name. JasperFx's exception of the same name. */
public class DuplicateSubscriptionNamesException extends RuntimeException {
    public DuplicateSubscriptionNamesException(String message) {
        super(message);
    }
}
