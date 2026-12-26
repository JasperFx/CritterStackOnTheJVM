package net.jasperfx.events;

/** The identity of a document an earlier stage deleted. JasperFx's {@code DeletedIdentity<TId>}. */
public interface DeletedIdentity<ID> {
    ID identity();
}
