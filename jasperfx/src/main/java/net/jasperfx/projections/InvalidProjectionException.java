package net.jasperfx.projections;

import java.util.List;

/** A projection breaks a rule of its configuration: JasperFx's {@code InvalidProjectionException}. Thrown when the store is built. */
public class InvalidProjectionException extends RuntimeException {
    private final List<String> messages;

    public InvalidProjectionException(String message) {
        super(message);
        this.messages = List.of(message);
    }

    /** Every rule broken, one to a line. */
    public InvalidProjectionException(List<String> messages) {
        super(String.join(System.lineSeparator(), messages));
        this.messages = List.copyOf(messages);
    }

    /** The rules broken, one message each. */
    public List<String> messages() { return messages; }
}
