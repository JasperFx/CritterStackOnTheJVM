package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** EventTests/ShardNameTests.cs (JasperFx v3.38.1). */
class ShardNameTests {
    @Test
    void default_key_and_version() {
        var name = new ShardName("Foo");
        assertEquals("Foo", name.name());
        assertEquals(ShardName.ALL, name.shardKey());
        assertEquals(1, name.version());
        assertEquals("Foo:All", name.identity());
    }

    @ParameterizedTest
    @CsvSource({"foo, All, 1, foo/all", "foo, All, 2, foo/all/v2", "foo, All, 3, foo/all/v3"})
    void relative_url(String name, String key, int version, String expected) {
        assertEquals(expected, new ShardName(name, key, version).relativeUrl());
    }

    @ParameterizedTest
    @CsvSource({"foo, All, 1, foo:All", "foo, All, 2, foo:V2:All", "foo, All, 3, foo:V3:All"})
    void identity(String name, String key, int version, String expected) {
        assertEquals(expected, new ShardName(name, key, version).identity());
    }

    @Test
    void identifier_for_different_key_and_version_is_one() {
        var name = new ShardName("Foo", "Other", 1);
        assertEquals("Foo:Other", name.identity());
        assertEquals("Other", name.shardKey());
    }

    @Test
    void identifier_for_more_than_version_1() {
        assertEquals("Foo:V2:Other", new ShardName("Foo", "Other", 2).identity());
    }

    @Test
    void clone_for_database() {
        var name = new ShardName("Foo", "Other", 2);
        var database = URI.create("postgresql://server1/db1/schema1");
        var clone = name.cloneForDatabase(database);

        assertNotSame(name, clone);
        assertEquals(database, clone.database());
        assertEquals("Foo", clone.name());
        assertEquals("Other", clone.shardKey());
        assertEquals(2, clone.version());
    }

    @Test
    void null_tenant_keeps_identity_and_url_unchanged() {
        var name = ShardName.compose("Foo", "All");
        assertNull(name.tenantId());
        assertEquals("Foo:All", name.identity());
        assertEquals("foo/all", name.relativeUrl());

        var versioned = ShardName.compose("Foo", "All", null, 2);
        assertNull(versioned.tenantId());
        assertEquals("Foo:V2:All", versioned.identity());
        assertEquals("foo/all/v2", versioned.relativeUrl());
    }

    @Test
    void compose_with_tenant_appends_distinct_trailing_slot() {
        var name = ShardName.compose("Foo", "All", "tenant1");
        assertEquals("tenant1", name.tenantId());
        assertEquals("All", name.shardKey()); // the tenant is not folded into the shard key
        assertEquals("Foo:All:tenant1", name.identity());
        assertEquals("foo/all/tenant1", name.relativeUrl());

        var versioned = ShardName.compose("Foo", "All", "tenant1", 2);
        assertEquals("Foo:V2:All:tenant1", versioned.identity());
        assertEquals("foo/all/v2/tenant1", versioned.relativeUrl());
    }

    @Test
    void compose_treats_empty_tenant_as_store_global() {
        assertNull(ShardName.compose("Foo", "All", "").tenantId());
        assertEquals("Foo:All", ShardName.compose("Foo", "All", "").identity());
    }

    @ParameterizedTest
    @CsvSource(value = {
        "Foo, All, NULL, 1",      // two segments
        "Foo, Other, NULL, 1",    // two segments, a key of its own
        "Foo, All, tenant1, 1",   // three segments, the tenant form
        "Foo, All, NULL, 2",      // three segments, the version form
        "Foo, All, tenant1, 3",   // four segments, version and tenant
        "Foo, Other, acme, 2"}, nullValues = "NULL")
    void try_parse_round_trips_compose(String name, String key, String tenant, int version) {
        var composed = ShardName.compose(name, key, tenant, version);

        var parsed = ShardName.tryParse(composed.identity());
        assertNotNull(parsed);
        assertEquals(name, parsed.name());
        assertEquals(key, parsed.shardKey());
        assertEquals(tenant, parsed.tenantId());
        assertEquals(version, parsed.version());
        assertEquals(composed.identity(), parsed.identity());
        assertEquals(composed, parsed); // equality is the identity's
    }

    @Test
    void try_parse_round_trips_high_water_mark() {
        var parsed = ShardName.tryParse(ShardState.HIGH_WATER_MARK);
        assertNotNull(parsed);
        assertEquals(ShardState.HIGH_WATER_MARK, parsed.identity());
    }

    @Test
    void high_water_mark_for_tenant_round_trips() {
        var name = ShardName.highWaterMarkFor("acme");
        assertEquals(ShardState.HIGH_WATER_MARK, name.name());
        assertEquals("acme", name.tenantId());
        assertEquals(ShardName.ALL, name.shardKey());
        assertEquals("HighWaterMark:acme", name.identity());

        var parsed = ShardName.tryParse(name.identity());
        assertNotNull(parsed);
        assertEquals(ShardState.HIGH_WATER_MARK, parsed.name());
        assertEquals("acme", parsed.tenantId());
        assertEquals(name.identity(), parsed.identity());
        assertEquals(name, parsed);
    }

    @Test
    void per_tenant_high_water_marks_are_distinct_from_each_other_and_the_global_mark() {
        var global = ShardName.highWaterMarkFor();
        var acme = ShardName.highWaterMarkFor("acme");
        var other = ShardName.highWaterMarkFor("other");

        assertEquals(ShardState.HIGH_WATER_MARK, global.identity());
        assertNull(global.tenantId());
        assertNotEquals(other, acme);
        assertNotEquals(global, acme);

        assertEquals(ShardName.ALL, acme.shardKey());
        assertNotEquals("acme", acme.shardKey());
    }

    @Test
    void is_high_water_mark() {
        assertTrue(ShardName.highWaterMarkFor().isHighWaterMark());
        assertTrue(ShardName.highWaterMarkFor("acme").isHighWaterMark());
        assertFalse(ShardName.compose("Trips", "All", "acme").isHighWaterMark());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HighWaterMark:", "HighWaterMark:acme:extra", "HighWaterMark:V2:All", "HighWaterMark:V2:All:acme"})
    void try_parse_rejects_unrecognized_high_water_shapes(String text) {
        assertNull(ShardName.tryParse(text));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void try_parse_rejects_empty(String text) {
        assertNull(ShardName.tryParse(text));
    }

    @Test
    void for_tenant_rebinds_to_tenant_partition() {
        var global = ShardName.compose("Foo", "All");
        var scoped = global.forTenant("tenant1");

        assertEquals("tenant1", scoped.tenantId());
        assertEquals("Foo:All:tenant1", scoped.identity());
        assertNull(scoped.forTenant(null).tenantId());
    }

    @Test
    void composite_stage_metadata_is_null_by_default() {
        var name = ShardName.compose("Member", "All");
        assertNull(name.stageNumber());
        assertNull(name.compositeParentName());
    }

    @Test
    void for_composite_stage_attaches_metadata_without_touching_identity() {
        var name = ShardName.compose("Member", "All", null, 2);
        var identityBefore = name.identity();
        var urlBefore = name.relativeUrl();

        var tagged = name.forCompositeStage(3, "OrderComposite");

        assertSame(name, tagged);
        assertEquals(3, tagged.stageNumber());
        assertEquals("OrderComposite", tagged.compositeParentName());
        assertEquals(identityBefore, tagged.identity());
        assertEquals(urlBefore, tagged.relativeUrl());
    }

    @Test
    void relative_url_carries_the_tenant_and_version() {
        assertEquals("trip/all/v2/tenanta", ShardName.compose("Trip", "All", "TenantA", 2).relativeUrl());
        assertEquals("trip/all/tenanta", ShardName.compose("Trip", "All", "TenantA").relativeUrl());
    }

    @Test
    void every_shard_shares_the_default_database_until_told_otherwise() {
        assertEquals(URI.create("database://default"), new ShardName("Foo").database());
        assertSame(new ShardName("Foo").database(), new ShardName("Bar").database());
    }

    /**
     * The parser reads the text by its separators without splitting it; this holds it to the grammar written the
     * plain way, over 20,000 texts put together from the pieces that matter. The texts are drawn by Java's
     * generator from the C# test's seed, so they are not the same texts.
     */
    @Test
    void try_parse_matches_the_split_based_grammar() {
        var pieces = new String[] {":", ":", "V", "V2", "V10", "2", "Foo", "All", "t1", "", ShardState.HIGH_WATER_MARK};
        var random = new Random(952);

        for (var i = 0; i < 20_000; i++) {
            var builder = new StringBuilder();
            var count = 1 + random.nextInt(7);
            for (var j = 0; j < count; j++) builder.append(pieces[random.nextInt(pieces.length)]);
            var text = builder.toString();

            var expected = splitBasedTryParse(text);
            var actual = ShardName.tryParse(text);
            assertEquals(expected != null, actual != null, text);
            if (expected == null) continue;

            assertEquals(expected.name(), actual.name(), text);
            assertEquals(expected.shardKey(), actual.shardKey(), text);
            assertEquals(expected.version(), actual.version(), text);
            assertEquals(expected.tenantId(), actual.tenantId(), text);
            assertEquals(expected.identity(), actual.identity(), text);
            assertEquals(expected.relativeUrl(), actual.relativeUrl(), text);
        }
    }

    private static ShardName splitBasedTryParse(String text) {
        if (text == null || text.isEmpty()) return null;
        if (text.equals(ShardState.HIGH_WATER_MARK)) return new ShardName(ShardState.HIGH_WATER_MARK);

        var parts = text.split(":", -1);
        if (parts[0].equals(ShardState.HIGH_WATER_MARK)) {
            if (parts.length != 2 || parts[1].isEmpty()) return null;
            return ShardName.highWaterMarkFor(parts[1]);
        }

        switch (parts.length) {
            case 2:
                return new ShardName(parts[0], parts[1], 1, null);
            case 3: {
                var version = version(parts[1]);
                return version != null
                    ? new ShardName(parts[0], parts[2], version, null)
                    : new ShardName(parts[0], parts[1], 1, parts[2]);
            }
            case 4: {
                var version = version(parts[1]);
                return version != null ? new ShardName(parts[0], parts[2], version, parts[3]) : null;
            }
            default:
                return null;
        }
    }

    private static Integer version(String segment) {
        if (segment.length() < 2 || segment.charAt(0) != 'V') return null;
        try {
            return Integer.parseUnsignedInt(segment.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
