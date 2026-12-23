package net.jasperfx.events;

import java.util.Locale;

/**
 * How a tenant id is corrected wherever one is supplied. JasperFx's {@code TenantIdStyle}, in its order (stored as its
 * ordinal, as .NET stores enums).
 *
 * <p>Set the same style on every component that sees a tenant id: a store left on {@link #CASE_SENSITIVE} behind a
 * caller that lower-cases reads rows the other spelling cannot see.
 */
public enum TenantIdStyle {
    /** Use the tenant id as it is supplied. The default. */
    CASE_SENSITIVE,
    /** Convert every supplied tenant id to upper case. */
    FORCE_UPPER_CASE,
    /** Convert every supplied tenant id to lower case. */
    FORCE_LOWER_CASE;

    /**
     * The tenant id as the store uses it: JasperFx's {@code MaybeCorrectTenantId}. Null, empty and
     * {@link StorageConstants#DEFAULT_TENANT_ID} are the default tenant and come back as that constant, whatever the
     * style. The case conversion is locale-independent, as .NET's {@code ToUpperInvariant} is.
     */
    public String correct(String tenantId) {
        if (isDefaultTenant(tenantId)) return StorageConstants.DEFAULT_TENANT_ID;
        return switch (this) {
            case CASE_SENSITIVE -> tenantId;
            case FORCE_LOWER_CASE -> tenantId.toLowerCase(Locale.ROOT);
            case FORCE_UPPER_CASE -> tenantId.toUpperCase(Locale.ROOT);
        };
    }

    /** Whether {@code tenantId} means the default tenant: null, empty, or the constant. JasperFx's {@code IsDefaultTenant}. */
    public static boolean isDefaultTenant(String tenantId) {
        return tenantId == null || tenantId.isEmpty() || tenantId.equals(StorageConstants.DEFAULT_TENANT_ID);
    }
}
