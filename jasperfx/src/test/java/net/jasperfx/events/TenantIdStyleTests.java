package net.jasperfx.events;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JasperFx's {@code TenantIdStyle} and {@code MaybeCorrectTenantId} (#32): the correction a store applies wherever a
 * tenant id is supplied.
 */
class TenantIdStyleTests {
    @Test
    void the_styles_keep_dotnets_order() {
        // Stored as its ordinal, as .NET stores enums
        assertEquals(0, TenantIdStyle.CASE_SENSITIVE.ordinal());
        assertEquals(1, TenantIdStyle.FORCE_UPPER_CASE.ordinal());
        assertEquals(2, TenantIdStyle.FORCE_LOWER_CASE.ordinal());
    }

    @Test
    void case_sensitive_uses_the_tenant_id_as_supplied() {
        assertEquals("Tenant-A", TenantIdStyle.CASE_SENSITIVE.correct("Tenant-A"));
    }

    @Test
    void force_upper_case_and_force_lower_case_convert_it() {
        assertEquals("TENANT-A", TenantIdStyle.FORCE_UPPER_CASE.correct("Tenant-a"));
        assertEquals("tenant-a", TenantIdStyle.FORCE_LOWER_CASE.correct("Tenant-A"));
    }

    @Test
    void null_empty_and_the_default_tenant_are_the_default_tenant_in_every_style() {
        for (TenantIdStyle style : TenantIdStyle.values()) {
            assertEquals("*DEFAULT*", style.correct(null), style.name());
            assertEquals("*DEFAULT*", style.correct(""), style.name());
            assertEquals("*DEFAULT*", style.correct(StorageConstants.DEFAULT_TENANT_ID), style.name());
        }
        assertTrue(TenantIdStyle.isDefaultTenant(null));
        assertTrue(TenantIdStyle.isDefaultTenant(""));
        assertTrue(TenantIdStyle.isDefaultTenant("*DEFAULT*"));
        assertFalse(TenantIdStyle.isDefaultTenant("*default*"));
    }

    @Test
    void the_conversion_does_not_follow_the_machines_locale() {
        // .NET's ToUpperInvariant / ToLowerInvariant: a Turkish locale must not turn i into a dotted capital I
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("TITLE", TenantIdStyle.FORCE_UPPER_CASE.correct("title"));
            assertEquals("title", TenantIdStyle.FORCE_LOWER_CASE.correct("TITLE"));
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void the_default_tenant_refusal_names_the_setting() {
        assertTrue(new DefaultTenantUsageDisabledException().getMessage().contains("defaultTenantUsageEnabled"));
    }
}
