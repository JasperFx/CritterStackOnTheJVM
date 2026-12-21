package critterstack.events;

/** How an event type's alias (the {@code type} column) is derived from its class. JasperFx's {@code EventNamingStyle}. */
public enum EventNamingStyle {
    /** The default: just the class's simple name, snake cased ({@code InvoiceIssued} → {@code invoice_issued}). */
    CLASSIC_TYPE_NAME,
    /** Like the classic name, but a nested class is prefixed by its outer class: {@code group_events.created}. */
    SMARTER_TYPE_NAME,
    /** The class's canonical name. Brittle if event types move between packages. */
    FULL_TYPE_NAME
}
