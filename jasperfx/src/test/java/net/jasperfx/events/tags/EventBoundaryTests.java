package net.jasperfx.events.tags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import net.jasperfx.events.AmbiguousTagStreamException;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.EventTag;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamActionType;
import net.jasperfx.events.StreamIdentity;
import org.junit.jupiter.api.Test;

/** JasperFx's {@code EventTests/Tags/EventBoundaryTests.cs}, over stand-ins for a store's appends and registry. */
class EventBoundaryTests {
    record WardId(UUID value) {}
    record CohortName(String value) {}
    record BedNumber(int value) {}
    record VisitorId(UUID value) {}
    record Admitted(String patient) {}
    record AdmittedToWard(WardId ward, String patient) {}
    record FolioId(UUID value) {}
    record GuestId(UUID value) {}
    record KeyCode(String value) {}
    record FolioSettled(FolioId folio, BigDecimal amount) {}
    static class WardOccupancy {}
    static class OtherAggregate {}

    private static final String THE_TENANT = "tenant-b";

    /** An append merges into a stream that is pending, and a new action takes the tenant of these operations. */
    private static class StoreLikeStreams implements TaggedEventBoundary.Streams {
        final List<StreamAction> streams;
        final List<String> calls = new ArrayList<>();
        private final String tenantId;

        StoreLikeStreams(String tenantId, List<StreamAction> unitOfWork) {
            this.tenantId = tenantId;
            this.streams = unitOfWork;
        }

        @Override
        public StreamAction append(Object stream, Event<?> event) {
            calls.add("append");
            Predicate<StreamAction> same = x -> stream.equals(stream instanceof UUID ? x.id() : x.key());
            var existing = streams.stream().filter(same).findFirst();
            return existing.isPresent() ? existing.get().addEvent(event) : track(stream, StreamActionType.APPEND, event);
        }

        @Override
        public StreamAction startStream(Object stream, Event<?> event) {
            calls.add("startStream");
            return track(stream, StreamActionType.START, event);
        }

        private StreamAction track(Object id, StreamActionType type, Event<?> event) {
            var stream = id instanceof UUID uuid ? new StreamAction(uuid, type) : new StreamAction((String) id, type);
            stream.addEvent(event).tenantId(tenantId);
            streams.add(stream);
            return stream;
        }
    }

    /** As every store's: an event already built passes through, and building is where a store derives what else it carries. */
    private static class TestRegistry extends EventRegistry {
        Function<Object, Object> derivedTag;

        @Override
        public Event<?> buildEvent(Object eventData) {
            var built = eventData instanceof Event<?> event ? event : super.buildEvent(eventData);
            if (derivedTag != null && built.tags() == null) built.withTag(derivedTag.apply(built.data()));
            return built;
        }
    }

    private final TestRegistry theRegistry = new TestRegistry();
    private final StoreLikeStreams theStreams = new StoreLikeStreams(THE_TENANT, new ArrayList<>());

    EventBoundaryTests() {
        theRegistry.registerTagType(WardId.class, "ward").forAggregate(WardOccupancy.class);
        theRegistry.registerTagType(CohortName.class, "cohort").forAggregate(WardOccupancy.class);
        theRegistry.registerTagType(BedNumber.class, "bed").forAggregate(WardOccupancy.class);
        // Registered with no aggregate, so it can be queried on but routes nothing
        theRegistry.registerTagType(VisitorId.class, "visitor");
    }

    private EventBoundary<WardOccupancy> boundaryOver(StoreLikeStreams streams, WardOccupancy aggregate, Event<?>... loaded) {
        return new TaggedEventBoundary<>(streams, theRegistry, aggregate, List.of(loaded));
    }

    private EventBoundary<WardOccupancy> theBoundary() { return boundaryOver(theStreams, null); }

    private Event<?> tagged(Object... tags) { return theRegistry.buildEvent(new Admitted("Frodo")).withTags(Arrays.asList(tags)); }

    private StreamAction theStream() {
        assertEquals(1, theStreams.streams.size());
        return theStreams.streams.get(0);
    }

    // ---- what a fetch reads ----

    @Test
    void exposes_what_the_store_read() {
        var aggregate = new WardOccupancy();
        var first = new Event<>(new Admitted("Frodo")).sequence(3);
        var second = new Event<>(new Admitted("Sam")).sequence(11);

        var boundary = boundaryOver(theStreams, aggregate, first, second);

        assertSame(aggregate, boundary.aggregate());
        assertEquals(List.of(first, second), boundary.events());
        assertEquals(11, boundary.lastSeenSequence());
    }

    @Test
    void a_boundary_over_nothing_has_seen_sequence_zero() {
        var boundary = theBoundary();

        assertNull(boundary.aggregate());
        assertTrue(boundary.events().isEmpty());
        assertEquals(0, boundary.lastSeenSequence());
    }

    // ---- routing by tag ----

    @Test
    void routes_to_the_stream_the_first_aggregate_tag_names() {
        var ward = UUID.randomUUID();

        theBoundary().appendOne(tagged(new WardId(ward)));

        assertEquals(ward, theStream().id());
        assertNull(theStream().key());
        assertEquals(StreamActionType.APPEND, theStream().actionType());
    }

    @Test
    void a_tag_without_an_aggregate_is_passed_over_for_one_with() {
        var ward = UUID.randomUUID();

        theBoundary().appendOne(tagged(new VisitorId(UUID.randomUUID()), new WardId(ward)));

        assertEquals(ward, theStream().id());
    }

    @Test
    void routes_by_string_key_under_string_identity() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);

        theBoundary().appendOne(tagged(new CohortName("spring-intake")));

        assertEquals("spring-intake", theStream().key());
        assertNull(theStream().id());
    }

    @Test
    void two_appends_for_one_tag_value_land_in_one_stream() {
        var ward = UUID.randomUUID();
        var boundary = theBoundary();

        boundary.appendOne(tagged(new WardId(ward)));
        boundary.appendOne(tagged(new WardId(ward)));

        assertEquals(2, theStream().events().size());
    }

    @Test
    void a_new_stream_takes_the_aggregate_type_of_the_tag_that_named_it() {
        theBoundary().appendOne(tagged(new WardId(UUID.randomUUID())));

        assertEquals(WardOccupancy.class, theStream().aggregateType());
    }

    @Test
    void a_stream_already_pending_as_another_aggregate_keeps_its_type() {
        var ward = UUID.randomUUID();
        theStreams.append(ward, new Event<>(new Admitted("Merry"))).aggregateType(OtherAggregate.class);

        theBoundary().appendOne(tagged(new WardId(ward)));

        assertEquals(OtherAggregate.class, theStream().aggregateType());
        assertEquals(2, theStream().events().size());
    }

    // ---- a tag value that does not fit the store's stream identity ----

    @Test
    void a_string_tag_cannot_name_a_guid_stream() {
        var ward = UUID.randomUUID();

        theBoundary().appendOne(tagged(new CohortName("spring-intake"), new WardId(ward)));

        assertEquals(ward, theStream().id());
        assertNull(theStream().key());
    }

    @Test
    void a_numeric_tag_cannot_name_a_guid_stream() {
        var ward = UUID.randomUUID();

        theBoundary().appendOne(tagged(new BedNumber(7), new WardId(ward)));

        assertEquals(ward, theStream().id());
    }

    @Test
    void when_no_tag_fits_a_guid_store_the_event_gets_its_own_stream() {
        theBoundary().appendOne(tagged(new CohortName("spring-intake")));

        assertEquals(StreamActionType.START, theStream().actionType());
        assertNotNull(theStream().id());
        assertNull(theStream().key());
    }

    @Test
    void a_guid_tag_names_a_string_stream_in_canonical_form() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);

        theBoundary().appendOne(tagged(new WardId(UUID.fromString("0A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9"))));

        assertEquals("0a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9", theStream().key());
    }

    @Test
    void a_numeric_tag_names_the_same_string_stream_under_any_culture() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);
        var original = Locale.getDefault();
        // Arabic digits and a minus sign of its own
        Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"));
        try {
            theBoundary().appendOne(tagged(new BedNumber(-7)));
        } finally {
            Locale.setDefault(original);
        }

        assertEquals("-7", theStream().key());
    }

    // ---- nothing routes it ----

    @Test
    void an_event_no_tag_routes_starts_a_stream_of_its_own() {
        var boundary = theBoundary();

        boundary.appendOne(tagged(new VisitorId(UUID.randomUUID())));
        boundary.appendOne(tagged(new VisitorId(UUID.randomUUID())));

        assertEquals(2, theStreams.streams.size());
        assertNotEquals(theStreams.streams.get(0).id(), theStreams.streams.get(1).id());
        for (var stream : theStreams.streams) {
            assertEquals(StreamActionType.START, stream.actionType());
            assertNull(stream.aggregateType());
            assertNotNull(stream.id());
        }
    }

    @Test
    void an_unrouted_event_gets_its_stream_id_from_the_registry_generator() {
        var generated = List.of(UUID.randomUUID(), UUID.randomUUID());
        var remaining = generated.iterator();
        theRegistry.streamIdGenerator(remaining::next);

        var boundary = theBoundary();
        boundary.appendOne(tagged(new VisitorId(UUID.randomUUID())));
        boundary.appendOne(tagged(new VisitorId(UUID.randomUUID())));

        assertEquals(generated, theStreams.streams.stream().map(StreamAction::id).toList());
    }

    @Test
    void under_string_identity_an_unrouted_event_starts_a_keyed_stream() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);

        theBoundary().appendOne(tagged(new VisitorId(UUID.randomUUID())));

        assertEquals(StreamActionType.START, theStream().actionType());
        assertFalse(theStream().key().isEmpty());
        assertNull(theStream().id());
    }

    // ---- where the tags come from ----

    @Test
    void tags_are_inferred_from_the_event_when_it_has_none() {
        var ward = UUID.randomUUID();

        theBoundary().appendOne(new AdmittedToWard(new WardId(ward), "Frodo"));

        assertEquals(ward, theStream().id());
        assertEquals(List.of(new EventTag(WardId.class, new WardId(ward))), theStream().events().get(0).tags());
    }

    @Test
    void an_event_with_no_tags_and_nothing_to_infer_is_refused() {
        var boundary = theBoundary();
        var ex = assertThrows(IllegalStateException.class, () -> boundary.appendOne(new Admitted("Frodo")));

        assertTrue(ex.getMessage().contains("Admitted"));
        assertFalse(ex.getMessage().contains("Frodo"));
        assertTrue(theStreams.streams.isEmpty());
    }

    @Test
    void tags_a_store_adds_while_building_the_event_route_it() {
        var ward = UUID.randomUUID();
        theRegistry.derivedTag = data -> new WardId(ward);

        theBoundary().appendOne(new Event<>(new Admitted("Frodo")));

        assertEquals(ward, theStream().id());
    }

    @Test
    void an_already_wrapped_event_is_not_wrapped_again() {
        var wrapped = tagged(new WardId(UUID.randomUUID())).withHeader("source", "triage");

        theBoundary().appendOne(wrapped);

        assertEquals(1, theStream().events().size());
        assertSame(wrapped, theStream().events().get(0));
    }

    @Test
    void append_many_appends_in_order_from_either_overload() {
        var ward = new WardId(UUID.randomUUID());
        Event<?> one = tagged(ward), two = tagged(ward), three = tagged(ward);

        var boundary = theBoundary();
        boundary.appendMany(one, two);
        boundary.appendMany(List.of(three));

        assertEquals(List.of(one, two, three), theStream().events());
    }

    @Test
    void null_is_refused() {
        var boundary = theBoundary();

        assertThrows(NullPointerException.class, () -> boundary.appendOne(null));
        assertThrows(NullPointerException.class, () -> boundary.appendMany((Iterable<?>) null));
    }

    // ---- tenancy ----

    @Test
    void the_tenant_is_the_one_the_boundary_was_fetched_through_and_not_the_sessions() {
        var unitOfWork = new ArrayList<StreamAction>();
        var scope = new StoreLikeStreams("scope-tenant", unitOfWork);
        var parent = new StoreLikeStreams("parent-tenant", unitOfWork);

        // The parent has work of its own in the same unit of work
        var theirs = parent.append(UUID.randomUUID(), new Event<>(new Admitted("Merry")));

        boundaryOver(scope, null).appendOne(tagged(new WardId(UUID.randomUUID())));

        assertEquals(2, unitOfWork.size());
        var mine = unitOfWork.get(1);
        assertEquals("scope-tenant", mine.tenantId());
        assertTrue(mine.events().stream().allMatch(x -> x.tenantId().equals("scope-tenant")));
        assertEquals("parent-tenant", theirs.tenantId());
    }

    @Test
    void a_stream_of_its_own_is_in_that_tenant_too() {
        theBoundary().appendOne(tagged(new VisitorId(UUID.randomUUID())));

        assertEquals(THE_TENANT, theStream().tenantId());
        assertEquals(THE_TENANT, theStream().events().get(0).tenantId());
    }

    // ---- concurrency stays with the store ----

    @Test
    void the_appends_assert_nothing_about_the_stream() {
        theBoundary().appendOne(tagged(new WardId(UUID.randomUUID())));
        theBoundary().appendOne(tagged(new VisitorId(UUID.randomUUID())));

        for (var stream : theStreams.streams) {
            assertNull(stream.expectedVersionOnServer());
            assertFalse(stream.alwaysEnforceConsistency());
        }
    }

    @Test
    void writing_only_ever_uses_the_plain_append_and_start() {
        var boundary = theBoundary();
        boundary.appendOne(tagged(new WardId(UUID.randomUUID())));
        boundary.appendOne(tagged(new VisitorId(UUID.randomUUID())));

        assertEquals(List.of("append", "startStream"), theStreams.calls);
    }

    // ---- jasperfx#1419: stream-identity tags ----

    private EventBoundary<WardOccupancy> boundaryWithFolio(boolean primary) {
        theRegistry.registerTagType(FolioId.class, "folio").asStreamIdentity(primary);
        return theBoundary();
    }

    private EventBoundary<WardOccupancy> boundaryWithFolioAndGuest(boolean primaryFolio, boolean primaryGuest) {
        theRegistry.registerTagType(GuestId.class, "guest").asStreamIdentity(primaryGuest);
        return boundaryWithFolio(primaryFolio);
    }

    @Test
    void a_stream_identity_tag_routes_with_no_aggregate_named() {
        var folio = UUID.randomUUID();

        boundaryWithFolio(false).appendOne(tagged(new FolioId(folio)));

        assertEquals(folio, theStream().id());
        assertEquals(StreamActionType.APPEND, theStream().actionType());
        // Nothing named an aggregate, so nothing is claimed about the stream's type
        assertNull(theStream().aggregateType());
    }

    @Test
    void without_the_declaration_the_same_tag_routes_nothing() {
        theRegistry.registerTagType(FolioId.class, "folio");
        var folio = UUID.randomUUID();

        var boundary = theBoundary();
        boundary.appendOne(tagged(new FolioId(folio)));
        boundary.appendOne(tagged(new FolioId(folio)));

        assertEquals(2, theStreams.streams.size());
        assertTrue(theStreams.streams.stream().allMatch(x -> x.actionType() == StreamActionType.START && !x.id().equals(folio)));
    }

    @Test
    void events_of_one_stream_identity_value_share_its_stream() {
        var folio = UUID.randomUUID();
        var boundary = boundaryWithFolio(false);

        boundary.appendOne(tagged(new FolioId(folio)));
        boundary.appendOne(tagged(new FolioId(folio), new VisitorId(UUID.randomUUID())));

        assertEquals(2, theStream().events().size());
    }

    @Test
    void a_stream_identity_tag_wins_over_a_for_aggregate_tag_written_before_it() {
        var folio = UUID.randomUUID();

        boundaryWithFolio(false).appendOne(tagged(new WardId(UUID.randomUUID()), new FolioId(folio)));

        assertEquals(folio, theStream().id());
    }

    @Test
    void a_stream_identity_tag_that_also_names_an_aggregate_stamps_it_on_the_stream() {
        var boundary = boundaryWithFolio(false);
        theRegistry.findTagType(FolioId.class).forAggregate(OtherAggregate.class);

        boundary.appendOne(tagged(new FolioId(UUID.randomUUID())));

        assertEquals(OtherAggregate.class, theStream().aggregateType());
    }

    @Test
    void a_plain_tag_beside_a_stream_identity_tag_does_not_make_it_ambiguous() {
        var folio = UUID.randomUUID();

        boundaryWithFolio(false).appendOne(tagged(new BedNumber(7), new CohortName("north"), new FolioId(folio)));

        assertEquals(folio, theStream().id());
    }

    @Test
    void the_same_value_tagged_twice_is_one_stream() {
        var folio = UUID.randomUUID();

        boundaryWithFolio(false).appendOne(tagged(new FolioId(folio), new FolioId(folio)));

        assertEquals(folio, theStream().id());
    }

    @Test
    void two_stream_identity_values_with_no_primary_are_refused() {
        var boundary = boundaryWithFolioAndGuest(false, false);
        var folio = new FolioId(UUID.randomUUID());
        var guest = new GuestId(UUID.randomUUID());

        var ex = assertThrows(AmbiguousTagStreamException.class, () -> boundary.appendOne(tagged(folio, guest)));

        assertEquals(Admitted.class, ex.getEventType());
        assertEquals(List.of(folio, guest), ex.getCandidates().stream().map(EventTag::value).toList());
        assertTrue(ex.getMessage().contains("asStreamIdentity(true)"));
        assertInstanceOf(IllegalStateException.class, ex);
        assertTrue(theStreams.streams.isEmpty());
    }

    @Test
    void two_values_of_one_stream_identity_type_are_refused_even_when_it_is_primary() {
        var boundary = boundaryWithFolio(true);

        assertThrows(AmbiguousTagStreamException.class,
            () -> boundary.appendOne(tagged(new FolioId(UUID.randomUUID()), new FolioId(UUID.randomUUID()))));

        assertTrue(theStreams.streams.isEmpty());
    }

    @Test
    void the_primary_stream_identity_names_the_stream() {
        var boundary = boundaryWithFolioAndGuest(false, true);
        var guest = UUID.randomUUID();

        // Whichever order the tags were written in
        boundary.appendOne(tagged(new FolioId(UUID.randomUUID()), new GuestId(guest)));
        boundary.appendOne(tagged(new GuestId(guest), new FolioId(UUID.randomUUID())));

        assertEquals(guest, theStream().id());
        assertEquals(2, theStream().events().size());
    }

    @Test
    void two_primaries_on_one_event_are_refused() {
        var boundary = boundaryWithFolioAndGuest(true, true);

        assertThrows(AmbiguousTagStreamException.class,
            () -> boundary.appendOne(tagged(new FolioId(UUID.randomUUID()), new GuestId(UUID.randomUUID()))));
    }

    @Test
    void a_primary_that_is_not_on_the_event_does_not_matter() {
        var folio = UUID.randomUUID();

        boundaryWithFolioAndGuest(false, true).appendOne(tagged(new FolioId(folio)));

        assertEquals(folio, theStream().id());
    }

    @Test
    void a_string_stream_identity_tag_keys_a_string_stream() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);
        theRegistry.registerTagType(KeyCode.class, "key").asStreamIdentity();

        theBoundary().appendOne(tagged(new KeyCode("room-101")));

        assertEquals("room-101", theStream().key());
        assertNull(theStream().id());
    }

    @Test
    void a_guid_stream_identity_tag_keys_a_string_stream_in_canonical_form() {
        theRegistry.streamIdentity(StreamIdentity.AS_STRING);

        boundaryWithFolio(false).appendOne(tagged(new FolioId(UUID.fromString("0A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9"))));

        assertEquals("0a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9", theStream().key());
    }

    /**
     * A {@code forAggregate} tag that cannot name a stream of UUID identity is passed over; a declared stream identity
     * is not, because the declaration is a promise about where the event goes.
     */
    @Test
    void a_string_stream_identity_tag_is_refused_on_a_guid_store_rather_than_passed_over() {
        theRegistry.registerTagType(KeyCode.class, "key").asStreamIdentity();
        var boundary = theBoundary();

        var ex = assertThrows(IllegalStateException.class,
            () -> boundary.appendOne(tagged(new KeyCode("room-101"), new WardId(UUID.randomUUID()))));

        assertTrue(ex.getMessage().contains("KeyCode"));
        assertFalse(ex.getMessage().contains("room-101"));
        assertTrue(theStreams.streams.isEmpty());
    }

    @Test
    void a_stream_identity_tag_inferred_from_the_event_routes_it() {
        var folio = UUID.randomUUID();

        boundaryWithFolio(false).appendOne(new FolioSettled(new FolioId(folio), new BigDecimal(120)));

        assertEquals(folio, theStream().id());
        assertEquals(List.of(new EventTag(FolioId.class, new FolioId(folio))), theStream().events().get(0).tags());
    }

    @Test
    void an_append_to_a_stream_identity_stream_asserts_nothing_about_its_version() {
        boundaryWithFolio(false).appendOne(tagged(new FolioId(UUID.randomUUID())));

        assertNull(theStream().expectedVersionOnServer());
        assertFalse(theStream().alwaysEnforceConsistency());
    }
}
