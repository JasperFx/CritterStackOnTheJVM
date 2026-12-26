package net.jasperfx.events;

import java.util.Objects;

/**
 * An earlier stage of a composite projection deleted the document of this type and identity. JasperFx's
 * {@code ProjectionDeleted<TDoc, TId>}.
 *
 * @param documentType the type of the deleted document, which .NET carries as a type argument
 */
public record ProjectionDeleted<S, ID>(Class<S> documentType, ID identity, String tenantId)
    implements CanWrapEvent, ProjectionDeletion, DeletedIdentity<ID> {

    public ProjectionDeleted {
        Objects.requireNonNull(documentType, "documentType");
    }

    @Override
    public Event<ProjectionDeleted<S, ID>> toEvent() {
        return Event.of(tenantId, this);
    }
}
