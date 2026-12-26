package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.EventTag;
import net.jasperfx.projections.ProjectionWrapping;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** JasperFx's two discovery test classes, without their facts about the source generator and Native AOT. */
class TagTypeDiscoveryTests {
    private EventRegistry theRegistry;
    private final List<String> warnings = new ArrayList<>();

    @BeforeEach
    void setUp() {
        theRegistry = new EventRegistry();
        theRegistry.autoDiscoverTagTypes(true);
    }

    private List<Class<?>> discover(Object... projections) {
        var found = new ArrayList<Class<?>>();
        for (var registration : theRegistry.discoverTagTypesFrom(List.of(projections), (message, cause) -> warnings.add(message))) {
            found.add(registration.tagType());
        }
        return found;
    }

    /** {@code tag_type_discovery_from_projections.cs}. */
    @Nested
    class tag_type_discovery_from_projections {
        @Test
        void off_unless_a_store_turns_it_on() { assertFalse(new EventRegistry().autoDiscoverTagTypes()); }

        @Test
        void a_strong_typed_identity_is_registered_for_its_aggregate() {
            assertEquals(List.of(EnrolleeId.class), discover(projectionOf(DiscoveredEnrollment.class, EnrolleeId.class)));
            var registration = theRegistry.findTagType(EnrolleeId.class);
            assertEquals(UUID.class, registration.simpleType());
            assertEquals(DiscoveredEnrollment.class, registration.aggregateType());
            assertEquals("enrollee_id", registration.tableSuffix());
        }

        @Test
        void nothing_is_registered_when_it_is_off() {
            theRegistry.autoDiscoverTagTypes(false);
            assertTrue(discover(projectionOf(DiscoveredEnrollment.class, EnrolleeId.class)).isEmpty());
            assertTrue(theRegistry.tagTypes().isEmpty());
        }

        @ParameterizedTest
        @ValueSource(classes = {UUID.class, String.class, Integer.class, long.class, Short.class, LocalDate.class})
        void a_primitive_identity_is_never_a_tag(Class<?> identityType) {
            assertTrue(discover(projectionOf(DiscoveredEnrollment.class, identityType)).isEmpty());
        }

        @Test
        void an_explicit_registration_wins() {
            var explicitly = theRegistry.registerTagType(EnrolleeId.class, "custom_enrollee");
            assertTrue(discover(projectionOf(DiscoveredEnrollment.class, EnrolleeId.class)).isEmpty());
            assertSame(explicitly, theRegistry.findTagType(EnrolleeId.class));
        }

        @Test
        void the_first_projection_keyed_by_a_tag_type_owns_it() {
            assertEquals(1, discover(projectionOf(DiscoveredEnrollment.class, EnrolleeId.class),
                projectionOf(DiscoveredRoster.class, EnrolleeId.class)).size());
            assertEquals(DiscoveredEnrollment.class, theRegistry.findTagType(EnrolleeId.class).aggregateType());
        }

        @Test
        void anything_that_is_not_an_aggregate_projection_is_skipped() {
            assertTrue(discover(new Object(), "not a projection").isEmpty());
        }

        @Test
        void a_projection_wrapper_is_looked_through() {
            ProjectionWrapping wrapper = () -> projectionOf(DiscoveredEnrollment.class, EnrolleeId.class);
            assertEquals(1, discover(wrapper).size());
        }

        @Test
        void an_identity_that_is_not_a_strong_typed_identifier_is_passed_over_quietly() {
            assertTrue(discover(projectionOf(DiscoveredEnrollment.class, NotAWrapper.class)).isEmpty());
            assertTrue(warnings.isEmpty());
        }

        /** Marten's {@code ProjectionsForTagDiscovery}: such a projection is left out, with a warning. */
        @Test
        void an_identity_that_wraps_an_unsupported_value_is_left_out_with_a_warning() {
            assertTrue(discover(projectionOf(DiscoveredEnrollment.class, DiscoveredPrice.class)).isEmpty());
            assertTrue(warnings.get(0).contains("DiscoveredPrice"), warnings.toString());
        }
    }

    /** {@code tag_type_discovery_from_dcb_tag_members.cs}. */
    @Nested
    class tag_type_discovery_from_dcb_tag_members {
        @Test
        void the_tag_types_of_a_registered_event_type_are_discovered() {
            theRegistry.addEventType(DiscoveredRoomBooked.class);
            assertEquals(List.of(DiscoveredRoomNumber.class, DiscoveredGuestId.class, DiscoveredStayDay.class), discover());

            var room = theRegistry.findTagType(DiscoveredRoomNumber.class);
            assertEquals(Integer.class, room.simpleType());
            assertEquals("discovered_room_number", room.tableSuffix());
            assertNull(room.aggregateType());
            assertEquals(101, room.extractValue(new DiscoveredRoomNumber(101)));
            assertEquals(LocalDate.class, theRegistry.findTagType(DiscoveredStayDay.class).simpleType());
        }

        @Test
        void a_discovered_tag_type_is_applied_when_the_event_is_built() {
            theRegistry.addEventType(DiscoveredRoomBooked.class);
            discover();
            var day = new DiscoveredStayDay(LocalDate.of(2026, 12, 21));
            var event = theRegistry.buildEvent(new DiscoveredRoomBooked(new DiscoveredRoomNumber(101), new DiscoveredGuestId(UUID.randomUUID()), day));
            assertTrue(event.tags().contains(new EventTag(DiscoveredStayDay.class, day)));
        }

        @Test
        void the_event_types_a_projection_handles_are_read_too() {
            discover(projectionOf(DiscoveredRoom.class, UUID.class, DiscoveredCheckedOut.class));
            assertNotNull(theRegistry.findTagType(DiscoveredRoomNumber.class));
        }

        @Test
        void a_projection_identity_keeps_its_aggregate_association() {
            discover(projectionOf(DiscoveredRoom.class, DiscoveredRoomNumber.class, DiscoveredCheckedOut.class));
            assertEquals(DiscoveredRoom.class, theRegistry.findTagType(DiscoveredRoomNumber.class).aggregateType());
        }

        @Test
        void an_explicit_registration_wins() {
            var explicitly = theRegistry.registerTagType(DiscoveredRoomNumber.class, "room");
            theRegistry.addEventType(DiscoveredCheckedOut.class);
            assertTrue(discover().isEmpty());
            assertSame(explicitly, theRegistry.findTagType(DiscoveredRoomNumber.class));
        }

        @Test
        void a_raw_value_member_is_not_discovered() {
            theRegistry.addEventType(DiscoveredRawTagged.class);
            assertTrue(discover().isEmpty());
        }

        @Test
        void a_wrapper_around_an_unsupported_value_is_skipped_with_a_warning() {
            theRegistry.addEventType(DiscoveredRoomPriced.class);
            assertEquals(List.of(DiscoveredRoomNumber.class), discover());
            assertTrue(warnings.stream().anyMatch(x -> x.contains("DiscoveredPrice")), warnings.toString());
        }

        @Test
        void nothing_is_discovered_when_it_is_off() {
            theRegistry.autoDiscoverTagTypes(false);
            theRegistry.addEventType(DiscoveredRoomBooked.class);
            assertTrue(discover().isEmpty());
        }

        /** The JVM's own: the order of the tag types is the order of their tables and of the append function's parameters. */
        @Test
        void the_members_are_discovered_in_the_order_the_event_types_were_registered() {
            theRegistry.addEventType(DiscoveredCheckedOut.class);
            theRegistry.addEventType(DcbTermNoted.class);
            theRegistry.addEventType(DcbRosterUpdated.class);
            assertEquals(List.of(DiscoveredRoomNumber.class, DcbTermId.class, DcbStudentId.class, DcbCourseId.class), discover());
        }
    }
}
