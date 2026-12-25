package net.jasperfx.events;

/**
 * The event a store writes in the place of an event whose save failed after its sequence number was drawn:
 * JasperFx's {@code Tombstone}. A sequence is not transactional, so the number a rolled-back event took is gone,
 * and a reader that walks the events in sequence order would wait at the hole. A tombstone fills it. It carries
 * nothing: its data is {@code {}}.
 *
 * <p>Tombstones live in a stream of their own, apart from every stream of the application: under string stream
 * keys that is {@link #STREAM_KEY}; under Guid stream ids each store has an id of its own, picked when the store is
 * built, as each .NET process has one.
 *
 * <p>It is a JasperFx type that both runtimes have, so its stored names are the .NET ones: the {@code type} column
 * holds {@link #NAME}, and {@code mt_dotnet_type} holds {@link #DOTNET_TYPE_NAME}, where an application's own event
 * has its Java class name. A row either runtime wrote is read as this class by the other.
 */
public final class Tombstone {
    /** The alias in the {@code type} column under the classic and the smarter naming style. */
    public static final String NAME = "tombstone";

    /** The alias under the full naming style: the .NET type's full name. */
    public static final String FULL_NAME = "JasperFx.Events.Tombstone";

    /** The key of the tombstone stream of a store with string stream keys. */
    public static final String STREAM_KEY = "mt_tombstone";

    /** What {@code mt_dotnet_type} holds for a tombstone, whichever runtime wrote it. */
    public static final String DOTNET_TYPE_NAME = "JasperFx.Events.Tombstone, JasperFx.Events";

    /**
     * True for a stored type name that means this class: one whose type part, before any assembly, ends in
     * {@code .Tombstone}. Marten's rule ({@code EventGraph.LoadEventType}), which also takes the names older
     * versions wrote.
     */
    public static boolean isStoredTypeName(String storedTypeName) {
        if (storedTypeName == null) return false;
        var comma = storedTypeName.indexOf(',');
        var typeName = (comma < 0 ? storedTypeName : storedTypeName.substring(0, comma)).trim();
        return typeName.endsWith(".Tombstone");
    }

    @Override
    public boolean equals(Object other) { return other instanceof Tombstone; }

    @Override
    public int hashCode() { return Tombstone.class.hashCode(); }

    @Override
    public String toString() { return "Tombstone"; }
}
