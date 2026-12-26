package net.jasperfx.projections;

/** Reads and writes the identity of a projected document. JasperFx's {@code IIdentitySetter<T, TId>}. */
public interface IdentitySetter<S, ID> {
    void setIdentity(S document, ID identity);

    ID identity(S document);
}
