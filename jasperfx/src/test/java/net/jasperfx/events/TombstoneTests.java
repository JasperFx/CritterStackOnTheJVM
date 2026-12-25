package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * The tombstone as an event type (#43): its stored names are JasperFx's .NET ones, whichever naming style the
 * registry has, and a stored type name that means a tombstone is read as one. Marten's rule for the stored name
 * is {@code EventGraph.LoadEventType} (V10.7.0), which {@code Bug_3874_able_to_read_archived_and_tombstone_from_older_names}
 * covers; the store's own test of that name is in {@code EventTombstoneTests}.
 */
class TombstoneTests {
    @Test
    void the_stored_names_are_the_dotnet_ones() {
        var mapping = new EventRegistry().eventMappingFor(Tombstone.class);

        assertEquals("tombstone", mapping.eventTypeName());
        assertEquals("JasperFx.Events.Tombstone, JasperFx.Events", mapping.javaTypeName());
        var event = mapping.wrap(new Tombstone());
        assertEquals("tombstone", event.eventTypeName());
        assertEquals("JasperFx.Events.Tombstone, JasperFx.Events", event.javaTypeName());
    }

    @Test
    void the_alias_follows_the_naming_style_as_the_dotnet_type_would() {
        var smarter = new EventRegistry();
        smarter.namingStyle(EventNamingStyle.SMARTER_TYPE_NAME);
        assertEquals("tombstone", smarter.eventMappingFor(Tombstone.class).eventTypeName());

        // the .NET type's full name, never the Java class's
        var full = new EventRegistry();
        full.namingStyle(EventNamingStyle.FULL_TYPE_NAME);
        var mapping = full.eventMappingFor(Tombstone.class);
        assertEquals("JasperFx.Events.Tombstone", mapping.eventTypeName());
        assertEquals("JasperFx.Events.Tombstone, JasperFx.Events", mapping.javaTypeName());
    }

    @Test
    void a_stored_type_name_ending_in_tombstone_is_the_tombstone() {
        assertTrue(Tombstone.isStoredTypeName("JasperFx.Events.Tombstone, JasperFx.Events"));
        // the names older versions of Marten wrote
        assertTrue(Tombstone.isStoredTypeName("Marten.Events.Operations.Tombstone, Marten"));
        assertTrue(Tombstone.isStoredTypeName("JasperFx.Events.Tombstone"));
        assertTrue(Tombstone.isStoredTypeName(" Some.Namespace.Tombstone , Some.Assembly"));

        assertFalse(Tombstone.isStoredTypeName(null));
        assertFalse(Tombstone.isStoredTypeName(""));
        assertFalse(Tombstone.isStoredTypeName("Tombstone"), "Marten's rule asks for a namespace");
        assertFalse(Tombstone.isStoredTypeName("JasperFx.Events.TombstoneWritten, JasperFx.Events"));
        assertFalse(Tombstone.isStoredTypeName("JasperFx.Events.Archived, Some.Tombstone"), "the assembly's name is not the type's");
    }

    @Test
    void a_registry_that_never_wrote_one_resolves_the_stored_name() {
        var registry = new EventRegistry();
        assertNull(registry.eventMappingForAlias("tombstone"), "nothing is registered until a tombstone is written or read");

        assertSame(Tombstone.class, registry.resolveEventType("JasperFx.Events.Tombstone, JasperFx.Events"));
        assertSame(Tombstone.class, registry.resolveEventType("Marten.Events.Operations.Tombstone, Marten"));
        assertNull(registry.resolveEventType("JasperFx.Events.Archived, JasperFx.Events"));

        // and once it has the mapping, a row's stored name finds it
        var mapping = registry.eventMappingFor(Tombstone.class);
        assertSame(mapping, registry.eventMappingForAlias("tombstone"));
        assertSame(mapping, registry.registeredMappingForJavaName("JasperFx.Events.Tombstone, JasperFx.Events"));
    }

    @Test
    void every_tombstone_equals_every_other() {
        assertEquals(new Tombstone(), new Tombstone());
        assertEquals(new Tombstone().hashCode(), new Tombstone().hashCode());
        assertNotEquals(new Tombstone(), "tombstone");
    }
}
