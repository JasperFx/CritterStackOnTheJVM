package net.jasperfx.marten;

/**
 * Where a new session's correlation and causation ids come from: asked once when the session is opened
 * ({@code StoreOptions.Builder.correlationSource}). A tracing integration returns the current trace and span here;
 * the store itself depends on no tracing library.
 *
 * <p>Both default to nothing. A value set on the session afterwards replaces what the source returned.
 */
public interface CorrelationSource {
    /** Returns nothing: the default. */
    CorrelationSource NONE = new CorrelationSource() { };

    /** The correlation id a new session starts with, or null for none. */
    default String correlationId() {
        return null;
    }

    /** The causation id a new session starts with, or null for none. */
    default String causationId() {
        return null;
    }
}
