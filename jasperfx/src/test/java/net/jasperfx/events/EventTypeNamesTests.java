package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * The alias pieces from JasperFx CoreTests (StringExtensionsTester, StringExtensionsCultureTester) and the decoupled
 * aliases a store's {@code type} column relies on.
 */
class EventTypeNamesTests {
    @Test
    void should_split_on_camel_case() {
        assertEquals("camel Case String", EventTypeNames.splitPascalCase("camelCaseString"));
    }

    @Test
    void should_split_on_pascal_case() {
        assertEquals("Pascal Case String", EventTypeNames.splitPascalCase("PascalCaseString"));
    }

    @Test
    void table_alias_does_not_depend_on_the_current_culture() {
        var original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("invoice_issued", EventTypeNames.toTableAlias("InvoiceIssued"));
            assertEquals("is_active", EventTypeNames.toTableAlias("IsActive"));
        } finally {
            Locale.setDefault(original);
        }
    }

    // JVM additions: the aliases the type column relies on

    @Test
    void acronyms_keep_marten_aliases() {
        assertEquals("http_request_received", EventTypeNames.toTableAlias("HTTPRequestReceived"));
        assertEquals("a_event", EventTypeNames.toTableAlias("AEvent"));
        assertEquals("order_v2_placed", EventTypeNames.toTableAlias("OrderV2Placed"));
    }

    @Test
    void full_type_name_is_the_canonical_name() {
        assertEquals("net.jasperfx.events.GroupEvents.Created",
                EventTypeNames.forType(GroupEvents.Created.class, EventNamingStyle.FULL_TYPE_NAME));
    }

    @Test
    void suffixes_and_schema_versions() {
        assertEquals("a_event_v2", EventTypeNames.withSchemaVersion(AEvent.class, 2));
        assertEquals("a_event_v3", EventTypeNames.withSchemaVersion("a_event", 3));
        assertEquals("a_event_legacy", EventTypeNames.withSuffix(AEvent.class, "legacy"));
    }

    @EventTypeName("invoice_issued")
    record InvoiceIssuedV2(String number) {}

    @Test
    void the_annotation_decouples_the_alias_from_the_class_name() {
        var registry = new EventRegistry();
        var e = registry.buildEvent(new InvoiceIssuedV2("1"));
        assertEquals("invoice_issued", e.eventTypeName());
        assertEquals(InvoiceIssuedV2.class.getName(), e.javaTypeName());
        assertSame(InvoiceIssuedV2.class, registry.eventMappingForAlias("invoice_issued").eventType());
    }

    @Test
    void map_event_type_decouples_the_alias_from_the_class_name() {
        var registry = new EventRegistry();
        registry.mapEventType(AEvent.class, "something_else");
        assertEquals("something_else", registry.buildEvent(new AEvent()).eventTypeName());
        assertSame(AEvent.class, registry.eventMappingForAlias("something_else").eventType());
        assertNull(registry.eventMappingForAlias("a_event"));
    }

    // Marten: Bug_4680_upcaster_shadowed_by_typed_append.alt_mapping_swap_still_works_when_no_upcaster_registered (the
    // registry's half): two types may be mapped to one event type name
    @Test
    void two_types_can_be_mapped_to_one_alias_and_the_first_keeps_the_lookup_by_alias() {
        var registry = new EventRegistry();
        registry.mapEventType(GroupEvents.Created.class, "shared_event_name");
        registry.mapEventType(UserEvents.Created.class, "shared_event_name");

        assertEquals("shared_event_name", registry.buildEvent(new GroupEvents.Created("a")).eventTypeName());
        assertEquals("shared_event_name", registry.buildEvent(new UserEvents.Created("b")).eventTypeName());
        assertSame(GroupEvents.Created.class, registry.eventMappingForAlias("shared_event_name").eventType());
        assertNull(registry.eventMappingForAlias("created"), "neither type is under its derived alias any more");

        assertSame(UserEvents.Created.class, registry.registeredMappingForJavaName(UserEvents.Created.class.getName()).eventType());
        assertSame(GroupEvents.Created.class, registry.registeredMappingForJavaName(GroupEvents.Created.class.getName()).eventType());
    }

    @Test
    void an_alias_a_type_gives_up_goes_to_another_type_that_carries_it() {
        var registry = new EventRegistry();
        registry.addEventType(GroupEvents.Created.class);
        registry.addEventType(UserEvents.Created.class);
        assertSame(GroupEvents.Created.class, registry.eventMappingForAlias("created").eventType(), "the first to carry the alias holds it");

        registry.mapEventType(GroupEvents.Created.class, "group_created");

        assertSame(GroupEvents.Created.class, registry.eventMappingForAlias("group_created").eventType());
        assertSame(UserEvents.Created.class, registry.eventMappingForAlias("created").eventType());
    }

    @Test
    void a_stored_class_name_finds_only_a_registered_type() {
        var registry = new EventRegistry();
        assertNull(registry.registeredMappingForJavaName(AEvent.class.getName()));
        assertNull(registry.registeredMappingForJavaName(null));
        assertNull(registry.registeredMappingForJavaName(""));
        // a name the registry loaded for a read registers nothing
        assertSame(AEvent.class, registry.resolveEventType(AEvent.class.getName()));
        assertNull(registry.registeredMappingForJavaName(AEvent.class.getName()));

        registry.addEventType(AEvent.class);
        assertSame(AEvent.class, registry.registeredMappingForJavaName(AEvent.class.getName()).eventType());
    }

    @Test
    void the_registry_naming_style_applies_to_new_types() {
        var registry = new EventRegistry();
        registry.namingStyle(EventNamingStyle.SMARTER_TYPE_NAME);
        assertEquals("group_events.created", registry.buildEvent(new GroupEvents.Created("x")).eventTypeName());
    }

    sealed interface Shipment permits Shipped, Delivered {}
    record Shipped() implements Shipment {}
    record Delivered() implements Shipment {}

    @Test
    void adding_a_sealed_event_type_adds_its_cases() {
        var registry = new EventRegistry();
        registry.addEventType(Shipment.class);
        assertSame(Shipped.class, registry.eventMappingForAlias("shipped").eventType());
        assertSame(Delivered.class, registry.eventMappingForAlias("delivered").eventType());
        assertNull(registry.eventMappingForAlias("shipment"));
    }
}
