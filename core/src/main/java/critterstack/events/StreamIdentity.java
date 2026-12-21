package critterstack.events;

/** How event streams are identified. JasperFx's {@code StreamIdentity}. */
public enum StreamIdentity {
    /** Streams are identified by a {@link java.util.UUID}: {@link EventEnvelope#streamId()}. */
    AS_GUID,
    /** Streams are identified by a user supplied string: {@link EventEnvelope#streamKey()}. */
    AS_STRING
}
