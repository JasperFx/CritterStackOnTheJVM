package net.jasperfx.events.grouping;

/** How a multi-stream projection treats the tenants of the events it groups. */
public enum TenancyGrouping {
    /** Each tenant's events are grouped by themselves, into documents of that tenant. The default. */
    RESPECT_TENANT,
    /** One document per tenant: the tenant id is the identity. */
    ROLL_UP_BY_TENANT,
    /** Every tenant's events are grouped together, into documents of the default tenant. */
    ACROSS_TENANTS
}
