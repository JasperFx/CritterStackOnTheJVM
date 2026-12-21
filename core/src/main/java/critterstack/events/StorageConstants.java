package critterstack.events;

/** Constants shared by every store. JasperFx's {@code StorageConstants}. */
public final class StorageConstants {
    /** The tenant id of a store, or a session, that is not multi-tenanted. Written to the tenant columns as is. */
    public static final String DEFAULT_TENANT_ID = "*DEFAULT*";

    private StorageConstants() {}
}
