package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.EventRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * JasperFx's {@code EventTests/Tags/EventRegistryTagTypeTests.cs}. The facts about Native AOT and trimmed images have
 * no twin on the JVM.
 */
class EventRegistryTagTypeTests {
    private final EventRegistry theRegistry = new EventRegistry();

    @Test
    void a_registered_tag_type_can_be_found() {
        var registration = theRegistry.registerTagType(EnrolleeId.class);

        assertEquals(EnrolleeId.class, registration.tagType());
        assertEquals(UUID.class, registration.simpleType());
        assertSame(registration, theRegistry.findTagType(EnrolleeId.class));
        assertEquals(List.of(registration), theRegistry.tagTypes());
    }

    @Test
    void an_unregistered_tag_type_is_not_found() {
        assertNull(theRegistry.findTagType(EnrolleeId.class));
        assertTrue(theRegistry.tagTypes().isEmpty());
    }

    @Test
    void the_default_suffix_is_the_table_alias() {
        assertEquals("enrollee_id", theRegistry.registerTagType(EnrolleeId.class).tableSuffix());
        assertEquals("eu_tax_id", theRegistry.registerTagType(EUTaxId.class, String.class, EUTaxId::value).tableSuffix());
    }

    @Test
    void an_explicit_suffix_is_kept() {
        assertEquals("enrollee", theRegistry.registerTagType(EnrolleeId.class, "enrollee").tableSuffix());
        assertEquals("tax", theRegistry.registerTagType(EUTaxId.class, String.class, EUTaxId::value, "tax").tableSuffix());
    }

    @Test
    void a_store_keeps_its_own_default_suffix_on_every_overload() {
        var registry = new PerCharacterSuffixRegistry();

        assertEquals("e_u_tax_id", registry.registerTagType(EUTaxId.class, String.class, EUTaxId::value).tableSuffix());
        assertEquals("s_s_number", registry.registerTagType(SSNumber.class).tableSuffix());
    }

    @Test
    void the_first_registration_wins() {
        var first = theRegistry.registerTagType(EnrolleeId.class, "first");

        assertSame(first, theRegistry.registerTagType(EnrolleeId.class, "second"));
        assertSame(first, theRegistry.registerTagType(EnrolleeId.class));
        assertSame(first, theRegistry.registerTagType(EnrolleeId.class, UUID.class, EnrolleeId::value, "third"));
        assertEquals(1, theRegistry.tagTypes().size());
    }

    @Test
    void a_conflicting_inner_type_is_refused() {
        theRegistry.registerTagType(EnrolleeId.class);

        var ex = assertThrows(IllegalStateException.class,
            () -> theRegistry.registerTagType(EnrolleeId.class, String.class, x -> x.value().toString()));
        assertTrue(ex.getMessage().contains("already registered"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void an_empty_suffix_is_refused_on_every_overload(String tableSuffix) {
        assertThrows(IllegalArgumentException.class, () -> theRegistry.registerTagType(EnrolleeId.class, tableSuffix));
        assertThrows(IllegalArgumentException.class,
            () -> theRegistry.registerTagType(EnrolleeId.class, UUID.class, EnrolleeId::value, tableSuffix));
        assertTrue(theRegistry.tagTypes().isEmpty());
    }

    @Test
    void a_null_suffix_asks_for_the_default() {
        assertEquals("enrollee_id", theRegistry.registerTagType(EnrolleeId.class, null).tableSuffix());
    }

    @Test
    void a_null_unwrapper_is_refused() {
        assertThrows(NullPointerException.class, () -> theRegistry.registerTagType(EnrolleeId.class, UUID.class, null));
    }

    @Test
    void the_unwrapper_is_what_reads_the_tag() {
        var registration = theRegistry.registerTagType(EnrolleeId.class, UUID.class, EnrolleeId::value);
        var id = UUID.randomUUID();
        assertEquals(id, registration.extractValue(new EnrolleeId(id)));
    }

    @Test
    void a_store_built_registration_can_be_added_and_the_first_still_wins() {
        var registry = new PerCharacterSuffixRegistry();

        var discovered = registry.add(TagTypeRegistration.fromUnwrapper(EnrolleeId.class, UUID.class, EnrolleeId::value));
        var again = registry.add(TagTypeRegistration.fromUnwrapper(EnrolleeId.class, UUID.class, EnrolleeId::value, "other"));

        assertSame(discovered, again);
        assertEquals(1, registry.tagTypes().size());
    }

    @Test
    void an_unreadable_tag_is_explained_rather_than_thrown_raw() {
        var ex = assertThrows(IllegalArgumentException.class, () -> theRegistry.registerTagType(TwoPropertyTagId.class, "two"));
        assertTrue(ex.getMessage().contains("events.registerTagType(TwoPropertyTagId.class, Value.class, x -> x.value(), \"two\");"), ex.getMessage());
    }

    @Test
    void the_registration_line_reads_the_tag() {
        assertEquals("events.registerTagType(EnrolleeId.class, UUID.class, x -> x.value(), \"enrollee\");",
            TagTypeRegistration.registrationLine(EnrolleeId.class, "enrollee", null));
    }

    @Test
    void the_registration_line_uses_placeholders_when_the_tag_cannot_be_read() {
        assertEquals("events.registerTagType(TwoPropertyTagId.class, Value.class, x -> x.value(), \"two\");",
            TagTypeRegistration.registrationLine(TwoPropertyTagId.class, "two", null));
    }

    @Test
    void the_registration_line_fills_in_the_default_suffix_and_the_aggregate() {
        assertEquals("events.registerTagType(EnrolleeId.class, UUID.class, x -> x.value(), \"enrollee_id\", tag -> tag.forAggregate(Enrollment.class));",
            TagTypeRegistration.registrationLine(EnrolleeId.class, null, Enrollment.class));
    }

    /** {@code concurrent_tag_type_registration.cs}: a snapshot read earlier is not changed by a later registration. */
    @Test
    void tag_types_read_earlier_is_a_snapshot_a_later_registration_does_not_change() {
        theRegistry.registerTagType(EnrolleeId.class);
        var before = theRegistry.tagTypes();
        theRegistry.registerTagType(EUTaxId.class);

        assertEquals(List.of(EnrolleeId.class), before.stream().map(TagTypeRegistration::tagType).toList());
        assertEquals(List.of(EnrolleeId.class, EUTaxId.class), theRegistry.tagTypes().stream().map(TagTypeRegistration::tagType).toList());
    }

    /** {@code concurrent_tag_type_registration.cs}: overlapping registrations of one tag type leave one entry. */
    @Test
    void two_registrations_of_one_tag_type_that_overlap_leave_one_entry() throws Exception {
        for (int round = 0; round < 50; round++) {
            var registry = new EventRegistry();
            var gate = new java.util.concurrent.CyclicBarrier(8);
            var found = java.util.Collections.synchronizedList(new java.util.ArrayList<TagTypeRegistration>());
            var threads = new java.util.ArrayList<Thread>();
            for (int i = 0; i < 8; i++) {
                Class<?> type = i % 2 == 0 ? EnrolleeId.class : EUTaxId.class;
                threads.add(Thread.ofVirtual().start(() -> {
                    try { gate.await(); } catch (Exception e) { throw new IllegalStateException(e); }
                    found.add(registry.registerTagType(type));
                }));
            }
            for (var thread : threads) thread.join();
            assertEquals(8, found.size());
            assertEquals(2, registry.tagTypes().size());
            for (var registration : found) assertSame(registry.findTagType(registration.tagType()), registration);
        }
    }

    static class PerCharacterSuffixRegistry extends EventRegistry {
        @Override
        protected String defaultTagTableSuffixFor(Class<?> tagType) {
            if (tagType == EUTaxId.class) return "e_u_tax_id";
            if (tagType == SSNumber.class) return "s_s_number";
            return tagType.getSimpleName();
        }

        TagTypeRegistration add(TagTypeRegistration registration) { return addTagType(registration); }
    }
}
