package net.jasperfx.events;

/** A stream cannot be started without events. JasperFx's {@code EmptyEventStreamException}. */
public class EmptyEventStreamException extends RuntimeException {
    public static final String MESSAGE_TEMPLATE = "A new event stream ('%s') cannot be started without any events";

    public EmptyEventStreamException(Object streamIdOrKey) {
        super(String.format(MESSAGE_TEMPLATE, streamIdOrKey));
    }
}
