package critterstack.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** EventTests/StreamActionTests.cs. */
class StreamActionTests {
    private final EventRegistry theEvents = new EventRegistry();
    private final TestMetadata theSession = new TestMetadata();

    private static List<Event<?>> fiveEvents() {
        var events = new ArrayList<Event<?>>();
        for (var i = 0; i < 5; i++) events.add(Event.of(new AEvent()));
        return events;
    }

    @Test
    void for_determines_action_type_guid() {
        var events = fiveEvents();
        events.get(0).version(5);
        assertEquals(StreamActionType.APPEND, StreamAction.forEvents(UUID.randomUUID(), events).actionType());
        events.get(0).version(1);
        assertEquals(StreamActionType.START, StreamAction.forEvents(UUID.randomUUID(), events).actionType());
    }

    @Test
    void for_determines_action_type_string() {
        var events = fiveEvents();
        events.get(0).version(5);
        assertEquals(StreamActionType.APPEND, StreamAction.forEvents(UUID.randomUUID().toString(), events).actionType());
        events.get(0).version(1);
        assertEquals(StreamActionType.START, StreamAction.forEvents(UUID.randomUUID().toString(), events).actionType());
    }

    @Test
    void ApplyServerVersion_for_new_streams() {
        var action = StreamAction.start(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        action.prepareEvents(0, theEvents, LongStream.of(11, 12, 13, 14).iterator(), theSession);

        for (var i = 0; i < 4; i++) {
            assertEquals(i + 1, action.events().get(i).version());
            assertEquals(11 + i, action.events().get(i).sequence());
        }
    }

    @Test
    void ApplyServerVersion_for_existing_streams() {
        var action = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        action.prepareEvents(5, theEvents, LongStream.of(11, 12, 13, 14).iterator(), theSession);

        assertEquals(5L, action.expectedVersionOnServer());
        for (var i = 0; i < 4; i++) assertEquals(6 + i, action.events().get(i).version());
    }

    @Test
    void is_starting_with_start_action_type() {
        var action = StreamAction.start(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        assertTrue(action.isStarting());
    }

    @Test
    void is_not_starting_with_append() {
        var action = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        action.events().get(0).version(3);
        assertFalse(action.isStarting());
    }

    @Test
    void is_starting_event_with_append_action_if_the_first_version_is_1() {
        var action = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        action.events().get(0).version(1);
        assertTrue(action.isStarting());
    }

    @Test
    void overwrite_timestamp_on_selected_events_rich_append() {
        var currentTime = Instant.parse("2026-12-21T00:00:00Z");
        theEvents.clock(Clock.fixed(currentTime, ZoneOffset.UTC));
        theEvents.appendMode(EventAppendMode.RICH);

        var action = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
        action.events().get(0).timestamp(currentTime.minus(Duration.ofHours(1)));

        action.prepareEvents(5, theEvents, LongStream.of(10, 11, 12, 13).iterator(), theSession);
    }

    // #663, JasperFX/fisher#72: the string-keyed Append factories must stamp each event's stream identity
    @Test
    void append_by_stream_key_stamps_the_stream_identity_on_each_event() {
        var action = StreamAction.append(theEvents, "purple", new AEvent(), new BEvent(), new CEvent());
        assertEquals(3, action.events().size());
        for (var e : action.events()) {
            assertEquals("purple", e.streamKey());
            assertNotNull(e.id());
        }
    }

    @Test
    void append_by_stream_key_with_built_events_stamps_identity_and_keeps_version_order() {
        var second = Event.of(new BEvent()).version(2);
        var first = Event.of(new AEvent()).version(1);
        var action = StreamAction.append("purple", second, first);

        // ordering by version is the behaviour this overload had before, and has to survive
        assertEquals(List.of(1L, 2L), action.events().stream().map(Event::version).toList());
        for (var e : action.events()) assertEquals("purple", e.streamKey());
    }

    @Test
    void append_by_stream_key_propagates_the_tenant_id_to_the_events() {
        var action = StreamAction.append(theEvents, "purple", new AEvent(), new BEvent());
        action.tenantId("TX");
        for (var e : action.events()) {
            assertEquals("TX", e.tenantId());
            assertEquals("purple", e.streamKey());
        }
    }

    // JVM additions: the expected-version guard and the quick append

    @Test
    void starting_a_stream_without_events_is_refused() {
        var ex = assertThrows(EmptyEventStreamException.class, () -> StreamAction.start(theEvents, "empty"));
        assertTrue(ex.getMessage().contains("'empty'"));
    }

    @Test
    void an_unexpected_server_version_is_a_concurrency_failure() {
        var action = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent()).expectedVersionOnServer(3L);
        var ex = assertThrows(EventStreamUnexpectedMaxEventIdException.class,
                () -> action.prepareEvents(5, theEvents, LongStream.empty().iterator(), theSession));
        assertEquals(3, ex.expected());
        assertEquals(5, ex.actual());
    }

    @Test
    void an_expected_version_on_a_stream_that_does_not_exist_is_refused() {
        var action = StreamAction.append(theEvents, "missing", new AEvent()).expectedVersionOnServer(2L);
        assertThrows(EventStreamUnexpectedMaxEventIdException.class,
                () -> action.prepareEvents(0, theEvents, LongStream.empty().iterator(), theSession));
    }

    @Test
    void a_quick_start_knows_its_versions_and_takes_the_session_tenant() {
        theEvents.appendMode(EventAppendMode.QUICK);
        var action = StreamAction.start(theEvents, "quick", new AEvent(), new BEvent());
        action.prepareEvents(0, theEvents, null, theSession);

        assertEquals(0L, action.expectedVersionOnServer());
        assertEquals(List.of(1L, 2L), action.events().stream().map(Event::version).toList());
        assertEquals(List.of(0L, 0L), action.events().stream().map(Event::sequence).toList());
        for (var e : action.events()) assertEquals("TX", e.tenantId());
        assertEquals(2, action.version());
    }

    @Test
    void session_headers_and_user_name_are_copied_when_enabled() {
        theSession.headersEnabled = true;
        theSession.headers = java.util.Map.of("source", "test");
        theSession.userNameEnabled = true;
        theSession.currentUserName = "jeremy";
        var action = StreamAction.start(theEvents, "headers", new AEvent());
        action.events().get(0).userName("someone-else");

        action.prepareEvents(0, theEvents, LongStream.of(1).iterator(), theSession);

        assertEquals("test", action.events().get(0).header("source"));
        assertEquals("someone-else", action.events().get(0).userName());
    }
}
