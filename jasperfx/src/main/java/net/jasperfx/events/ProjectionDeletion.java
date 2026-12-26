package net.jasperfx.events;

/**
 * Synthetic event data telling the later stages of a composite projection that an earlier stage deleted a
 * document. JasperFx's {@code ProjectionDeleted} and {@code ProjectionDeleted<TDoc>}: with type arguments erased,
 * the document type is a member.
 */
public interface ProjectionDeletion extends SyntheticEvent {
    /** The type of the deleted document. */
    Class<?> documentType();
}
