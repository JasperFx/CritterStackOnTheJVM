package critterstack.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** EventTests/overriding_event_metadata.cs. */
class overriding_event_metadata {
    private EventRegistry theEvents;
    private TestMetadata theSession;
    private final Instant theCurrentTime = Instant.parse("2026-12-21T00:00:00Z");
    private StreamAction theAction;

    @BeforeEach
    void setUp() {
        theSession = new TestMetadata();
        theSession.tenantId = "TX";
        theSession.causationIdEnabled = true;
        theSession.correlationIdEnabled = true;

        theEvents = new EventRegistry();
        theEvents.clock(Clock.fixed(theCurrentTime, ZoneOffset.UTC));
        theAction = StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent(), new CEvent(), new DEvent());
    }

    private void prepare() {
        theAction.prepareEvents(5, theEvents, LongStream.range(20, 50).iterator(), theSession);
    }

    private void overrideTimestampIn(EventAppendMode mode) {
        theEvents.appendMode(mode);
        var oneHourAgo = theCurrentTime.minus(Duration.ofHours(1));
        theAction.events().get(0).timestamp(oneHourAgo);

        prepare();

        assertEquals(oneHourAgo, theAction.events().get(0).timestamp());
        assertEquals(theCurrentTime, theAction.events().get(1).timestamp());
        assertEquals(theCurrentTime, theAction.events().get(2).timestamp());
        assertEquals(theCurrentTime, theAction.events().get(3).timestamp());
    }

    @Test
    void override_timestamp_with_rich_metadata() {
        overrideTimestampIn(EventAppendMode.RICH);
    }

    @Test
    void override_timestamp_with_quick_metadata() {
        overrideTimestampIn(EventAppendMode.QUICK);
    }

    @Test
    void override_timestamp_with_quick_metadata_with_server_timestamps() {
        overrideTimestampIn(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS);
    }

    @Test
    void override_correlation_id() {
        theSession.correlationId = UUID.randomUUID().toString();
        theAction.events().get(2).correlationId("different");

        prepare();

        assertEquals(theSession.correlationId, theAction.events().get(0).correlationId());
        assertEquals(theSession.correlationId, theAction.events().get(1).correlationId());
        assertEquals("different", theAction.events().get(2).correlationId());
        assertEquals(theSession.correlationId, theAction.events().get(3).correlationId());
    }

    @Test
    void override_causation_id() {
        // As in .NET, the session's correlation id is set and its causation id left null
        theSession.correlationId = UUID.randomUUID().toString();
        theAction.events().get(2).causationId("different");

        prepare();

        assertEquals(theSession.causationId, theAction.events().get(0).causationId());
        assertEquals(theSession.causationId, theAction.events().get(1).causationId());
        assertEquals("different", theAction.events().get(2).causationId());
        assertEquals(theSession.causationId, theAction.events().get(3).causationId());
    }

    @Test
    void override_event_id() {
        // This might be valuable for importing data from other systems
        var override1 = UUID.randomUUID();
        var override2 = UUID.randomUUID();
        theAction.events().get(0).id(override1);
        theAction.events().get(1).id(override2);

        prepare();

        assertEquals(override1, theAction.events().get(0).id());
        assertEquals(override2, theAction.events().get(1).id());
        assertNotNull(theAction.events().get(2).id());
        assertNotNull(theAction.events().get(3).id());
    }
}
