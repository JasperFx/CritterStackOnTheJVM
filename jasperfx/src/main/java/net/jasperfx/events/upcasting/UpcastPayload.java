package net.jasperfx.events.upcasting;

/**
 * The stored body of an event that is about to be upcast, as the store read it. JasperFx's
 * {@code IUpcastPayload}.
 *
 * <p>A store implements it over its own serializer. {@link #as} reads the body as a type with that serializer,
 * which may be an old event class, or the serializer's own tree type where the store documents one.
 * {@link #json} is the body as stored, for a transformation that reads it itself.
 *
 * <p>JasperFx has a second, asynchronous form of each member. The JVM port's calls block, so there is one form.
 */
public interface UpcastPayload {
    /** The stored body deserialized as the type by the store's serializer. */
    <T> T as(Class<T> type);

    /** The stored body as JSON text. */
    String json();
}
