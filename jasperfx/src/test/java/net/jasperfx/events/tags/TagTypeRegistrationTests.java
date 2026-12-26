package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.StreamIdentity;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** JasperFx's {@code EventTests/Tags/TagTypeRegistrationTests.cs}. */
class TagTypeRegistrationTests {
    @Test
    void create_registration_for_string_based_id() {
        var reg = TagTypeRegistration.create(StudentId.class);
        assertEquals(StudentId.class, reg.tagType());
        assertEquals(String.class, reg.simpleType());
        assertEquals("student_id", reg.tableSuffix());
    }

    @Test
    void create_registration_for_guid_based_id() {
        var reg = TagTypeRegistration.create(InvoiceId.class);
        assertEquals(InvoiceId.class, reg.tagType());
        assertEquals(UUID.class, reg.simpleType());
        assertEquals("invoice_id", reg.tableSuffix());
    }

    @Test
    void create_registration_with_custom_table_suffix() {
        assertEquals("custom_student", TagTypeRegistration.create(StudentId.class, "custom_student").tableSuffix());
    }

    @Test
    void extract_value_from_string_id() {
        assertEquals("test-value", TagTypeRegistration.create(StudentId.class).extractValue(new StudentId("test-value")));
    }

    @Test
    void extract_value_from_guid_id() {
        var guid = UUID.randomUUID();
        assertEquals(guid, TagTypeRegistration.create(InvoiceId.class).extractValue(new InvoiceId(guid)));
    }

    /** The JVM's own: what a tag read back from its table is built with. */
    @Test
    void a_tag_is_built_from_its_value() {
        assertEquals(new StudentId("s"), TagTypeRegistration.create(StudentId.class).wrap("s"));
        assertEquals(new DiscoveredRoomNumber(7), TagTypeRegistration.create(DiscoveredRoomNumber.class).wrap(7));

        var twoProperties = TagTypeRegistration.fromUnwrapper(TwoPropertyId.class, UUID.class, TwoPropertyId::value);
        assertFalse(twoProperties.canWrap());
        assertTrue(assertThrows(IllegalStateException.class, () -> twoProperties.wrap(UUID.randomUUID())).getMessage().contains("TwoPropertyId"));
    }

    @Test
    void for_aggregate_type() {
        var reg = TagTypeRegistration.create(StudentId.class);
        assertNull(reg.aggregateType());
        reg.forAggregate(Student.class);
        assertEquals(Student.class, reg.aggregateType());
    }

    @Test
    void for_aggregate_returns_self_for_fluent_chaining() {
        var reg = TagTypeRegistration.create(StudentId.class);
        assertSame(reg, reg.forAggregate(Student.class));
    }

    @Test
    void explicit_unwrapper_registration_matches_the_reflective_one() {
        var reflective = TagTypeRegistration.create(InvoiceId.class);
        var explicitly = TagTypeRegistration.fromUnwrapper(InvoiceId.class, UUID.class, InvoiceId::value);
        assertEquals(reflective.tagType(), explicitly.tagType());
        assertEquals(reflective.simpleType(), explicitly.simpleType());
        assertEquals(reflective.tableSuffix(), explicitly.tableSuffix());
    }

    @Test
    void explicit_unwrapper_registration_with_custom_table_suffix() {
        assertEquals("custom_student",
            TagTypeRegistration.fromUnwrapper(StudentId.class, String.class, StudentId::value, "custom_student").tableSuffix());
    }

    @Test
    void explicit_unwrapper_extracts_the_value() {
        assertEquals("test-value",
            TagTypeRegistration.fromUnwrapper(StudentId.class, String.class, StudentId::value).extractValue(new StudentId("test-value")));
    }

    @Test
    void explicit_unwrapper_does_not_need_a_value_type_shape() {
        assertThrows(IllegalArgumentException.class, () -> TagTypeRegistration.create(TwoPropertyId.class));

        var reg = TagTypeRegistration.fromUnwrapper(TwoPropertyId.class, UUID.class, TwoPropertyId::value);
        var guid = UUID.randomUUID();
        assertEquals(guid, reg.extractValue(new TwoPropertyId(guid, "label")));
    }

    @Test
    void explicit_unwrapper_is_required() {
        assertThrows(NullPointerException.class, () -> TagTypeRegistration.fromUnwrapper(StudentId.class, String.class, null, "student"));
    }

    @Test
    void explicit_unwrapper_registration_for_aggregate() {
        var reg = TagTypeRegistration.fromUnwrapper(StudentId.class, String.class, StudentId::value);
        assertSame(reg, reg.forAggregate(Student.class));
        assertEquals(Student.class, reg.aggregateType());
    }

    /** The JVM's own: every store changes a registration of its own. */
    @Test
    void a_copy_changes_apart_from_the_original() {
        var original = TagTypeRegistration.create(InvoiceId.class).forAggregate(Student.class).asStreamIdentity(true);
        var copy = original.copy().forAggregate(Enrollment.class);
        assertEquals(Student.class, original.aggregateType());
        assertTrue(copy.isStreamIdentity() && copy.isPrimaryStreamIdentity());
    }

    /** JasperFx's {@code EventTests/Tags/TagTypeRegistrationExtensionsTests.cs}. */
    @Nested
    class TagTypeRegistrationExtensionsTests {
        private final List<TagTypeRegistration> registered =
            List.of(TagTypeRegistration.create(StudentId.class, "student"), TagTypeRegistration.create(CourseId.class, "course"));

        private Class<?> find(List<TagTypeRegistration> among, String name) {
            return TagTypeRegistration.findByTagName(among, name).tagType();
        }

        @Test
        void matches_the_clr_simple_name() { assertEquals(StudentId.class, find(registered, "StudentId")); }

        @Test
        void matches_the_registered_table_suffix() { assertEquals(CourseId.class, find(registered, "course")); }

        @Test
        void matching_is_case_insensitive_in_both_spellings() {
            assertEquals(StudentId.class, find(registered, "studentid"));
            assertEquals(CourseId.class, find(registered, "COURSE"));
        }

        @Test
        void an_unknown_name_finds_nothing() { assertNull(TagTypeRegistration.findByTagName(registered, "no_such_tag")); }

        @Test
        void the_clr_name_wins_over_another_types_suffix() {
            var colliding = List.of(TagTypeRegistration.create(CourseId.class, "StudentId"), TagTypeRegistration.create(StudentId.class, "student"));
            assertEquals(StudentId.class, find(colliding, "StudentId"));
            assertEquals(StudentId.class, find(colliding, "student"));
            assertEquals(CourseId.class, find(colliding, "CourseId"));
        }

        @Test
        void require_returns_the_registration_when_the_name_is_known() {
            assertEquals(StudentId.class, TagTypeRegistration.requireByTagName(registered, "student").tagType());
        }

        @Test
        void require_refuses_an_unknown_name_and_lists_what_is_registered() {
            var message = assertThrows(IllegalArgumentException.class, () -> TagTypeRegistration.requireByTagName(registered, "no_such_tag")).getMessage();
            assertTrue(message.contains("no_such_tag") && message.contains("StudentId") && message.contains("course"), message);
        }

        @Test
        void an_empty_graph_finds_nothing_and_refuses_everything() {
            assertNull(TagTypeRegistration.findByTagName(List.of(), "StudentId"));
            assertThrows(IllegalArgumentException.class, () -> TagTypeRegistration.requireByTagName(List.of(), "StudentId"));
        }
    }

    /** JasperFx's {@code EventTests/Tags/stream_identity_tag_registration.cs}, without its monitoring descriptor. */
    @Nested
    class stream_identity_tag_registration {
        record LedgerKey(String value) {}
        record SeatNumber(int value) {}
        record HoldId(UUID value) {}

        @Test
        void a_tag_type_is_not_a_stream_identity_by_default() {
            var registration = TagTypeRegistration.create(HoldId.class);
            assertFalse(registration.isStreamIdentity());
            assertFalse(registration.isPrimaryStreamIdentity());
        }

        @Test
        void a_guid_tag_can_be_declared_a_stream_identity() {
            var registration = TagTypeRegistration.create(HoldId.class);
            assertSame(registration, registration.asStreamIdentity());
            assertTrue(registration.isStreamIdentity());
            assertFalse(registration.isPrimaryStreamIdentity());
        }

        @Test
        void a_string_tag_can_be_declared_a_stream_identity() {
            assertTrue(TagTypeRegistration.fromUnwrapper(LedgerKey.class, String.class, LedgerKey::value).asStreamIdentity().isStreamIdentity());
        }

        @Test
        void a_numeric_tag_cannot_be_a_stream_identity() {
            var registration = TagTypeRegistration.create(SeatNumber.class);
            assertTrue(assertThrows(IllegalStateException.class, registration::asStreamIdentity).getMessage().contains("SeatNumber"));
            assertFalse(registration.isStreamIdentity());
        }

        @Test
        void the_primary_flag_is_set_with_the_declaration() {
            var registration = TagTypeRegistration.create(HoldId.class).asStreamIdentity(true);
            assertTrue(registration.isStreamIdentity() && registration.isPrimaryStreamIdentity());
        }

        @Test
        void declaring_it_again_does_not_demote_a_primary() {
            assertTrue(TagTypeRegistration.create(HoldId.class).asStreamIdentity(true).asStreamIdentity().isPrimaryStreamIdentity());
        }

        @Test
        void it_composes_with_for_aggregate_in_either_order() {
            var first = TagTypeRegistration.create(HoldId.class).asStreamIdentity().forAggregate(Student.class);
            var second = TagTypeRegistration.create(HoldId.class).forAggregate(Student.class).asStreamIdentity();
            for (var registration : List.of(first, second)) {
                assertTrue(registration.isStreamIdentity());
                assertEquals(Student.class, registration.aggregateType());
            }
        }

        @Test
        void it_is_declared_through_the_registry_registration() {
            var registry = new EventRegistry();
            registry.registerTagType(HoldId.class, "hold").asStreamIdentity();
            assertTrue(registry.findTagType(HoldId.class).isStreamIdentity());
        }

        @Test
        void a_string_stream_identity_tag_on_a_guid_store_is_reported() {
            var registry = new EventRegistry();
            registry.registerTagType(LedgerKey.class, "ledger").asStreamIdentity();
            var problems = registry.validateStreamIdentityTags();
            assertEquals(1, problems.size());
            assertTrue(problems.get(0).contains("LedgerKey") && problems.get(0).contains("StreamIdentity.AS_STRING"), problems.get(0));
        }

        @Test
        void a_string_stream_identity_tag_on_a_string_store_is_fine() {
            var registry = new EventRegistry();
            registry.streamIdentity(StreamIdentity.AS_STRING);
            registry.registerTagType(LedgerKey.class, "ledger").asStreamIdentity();
            assertTrue(registry.validateStreamIdentityTags().isEmpty());
        }

        @Test
        void a_guid_stream_identity_tag_is_fine_on_either_store() {
            for (var identity : StreamIdentity.values()) {
                var registry = new EventRegistry();
                registry.streamIdentity(identity);
                registry.registerTagType(HoldId.class, "hold").asStreamIdentity();
                assertTrue(registry.validateStreamIdentityTags().isEmpty());
            }
        }

        @Test
        void a_plain_string_tag_on_a_guid_store_is_not_reported() {
            var registry = new EventRegistry();
            registry.registerTagType(LedgerKey.class, "ledger");
            assertTrue(registry.validateStreamIdentityTags().isEmpty());
        }
    }
}
