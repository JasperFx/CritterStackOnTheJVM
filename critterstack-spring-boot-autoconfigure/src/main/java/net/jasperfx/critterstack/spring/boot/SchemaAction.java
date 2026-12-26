package net.jasperfx.critterstack.spring.boot;

/** What the starter does with the store's schema when the application starts: {@code critterstack.schema.on-startup}. */
public enum SchemaAction {
    /** Create or migrate the store's schema objects, under the store's advisory lock. */
    APPLY,

    /** Change nothing, and fail the startup when the database does not match the store's configuration. */
    ASSERT,

    /** Neither: the store creates or updates what it needs at first use, as far as {@code critterstack.schema.auto-create} allows. */
    NONE
}
