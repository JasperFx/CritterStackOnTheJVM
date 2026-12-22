package net.jasperfx.events;

/** How a store separates tenants. JasperFx's {@code TenancyStyle}; stored as its ordinal, as .NET stores enums. */
public enum TenancyStyle {
    /** No multi-tenancy, the default. */
    SINGLE,
    /** Many tenants in the same database and schema, told apart by a tenant id column. */
    CONJOINED
}
