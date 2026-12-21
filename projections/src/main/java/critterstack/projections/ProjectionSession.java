package critterstack.projections;

/**
 * What an async evolve may read while it projects (the JVM counterpart of Marten's {@code IQuerySession} parameter).
 * The spike only needs it as a type a method can declare; the store supplies the implementation.
 */
public interface ProjectionSession {
    <T> T load(Class<T> type, Object id);
}
