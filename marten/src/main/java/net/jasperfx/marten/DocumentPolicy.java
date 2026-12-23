package net.jasperfx.marten;

/**
 * A convention for the mapping of every document type of a store: Marten's {@code IDocumentPolicy}. Registered with
 * {@link StoreOptions.Builder#documentPolicy(DocumentPolicy)}, or as a lambda with
 * {@link StoreOptions.Builder#forAllDocuments(java.util.function.Consumer)}.
 *
 * <p>A policy is applied to each type's mapping before the type's own annotations and before the application's
 * {@code document(type, ...)} settings, so either of those wins over it. It is applied to the types the application
 * registered and to the ones mapped at their first use alike, and may be applied more than once to the same type:
 * it sets values, and keeps no state of its own about the types it has seen.
 */
@FunctionalInterface
public interface DocumentPolicy {
    /**
     * Change {@code mapping}, the settings of {@link DocumentMapping.Builder#getDocumentType()}.
     */
    void apply(DocumentMapping.Builder<?> mapping);
}
