package net.jasperfx.projections.flattened;

/** Where a flat table's schema comes from. Marten's {@code SchemaNameSource}. */
public enum SchemaNameSource {
    /** The projection names the schema itself. */
    EXPLICIT,
    /** The table is in the store's document schema. */
    DOCUMENT_SCHEMA,
    /** The table is in the schema of the store's events. */
    EVENT_SCHEMA
}
