package net.jasperfx.events;

/**
 * The default tenant was used on a store that has turned it off. JasperFx's {@code DefaultTenantUsageDisabledException}.
 */
public class DefaultTenantUsageDisabledException extends RuntimeException {
    public DefaultTenantUsageDisabledException() {
        this("The default tenant is disabled on this store: name a tenant. " +
            "Turn it back on with StoreOptions.Builder.defaultTenantUsageEnabled(true).");
    }

    public DefaultTenantUsageDisabledException(String message) {
        super(message);
    }
}
