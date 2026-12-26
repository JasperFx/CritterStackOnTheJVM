package net.jasperfx.projections;

/**
 * Something a rebuild removes before it replays a projection. JasperFx's {@code IProjectionCleanupActions},
 * with its two cases.
 */
public sealed interface ProjectionCleanupAction {
    /** Every document of a type goes. JasperFx's {@code DeleteDocuments}. */
    record DeleteDocuments(Class<?> documentType) implements ProjectionCleanupAction {
    }

    /** Every row of a table goes. JasperFx's {@code DeleteTableData}; the identifier is the table as the store names it. */
    record DeleteTableData(String tableIdentifier) implements ProjectionCleanupAction {
    }
}
