package net.jasperfx.events.upcasting;

/** An upcast could not be done. JasperFx's {@code UpcastingException}. */
public class UpcastingException extends RuntimeException {
    public UpcastingException(String message) {
        super(message);
    }

    public UpcastingException(String message, Throwable cause) {
        super(message, cause);
    }
}
