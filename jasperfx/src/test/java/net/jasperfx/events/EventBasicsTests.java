package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** EventTests/EventTests.cs. {@code AsEvent()} is a Kotlin extension here (jasperfx-kotlin), so as_event uses {@link Event#of}. */
class EventBasicsTests {
    @Test
    void wrap_an_object_as_an_event() {
        var a = new AEvent();
        var e = Event.of(a);
        assertSame(a, e.data());
    }

    @Test
    void wrap_an_object_as_an_event_with_tenant() {
        var a = new AEvent();
        var e = Event.of("foo", a);
        assertSame(a, e.data());
        assertEquals("foo", e.tenantId());
    }

    @Test
    void as_event() {
        var a = new AEvent();
        EventEnvelope<AEvent> e = Event.of(a);
        assertSame(a, e.data());
    }

    @Test
    void at_timestamp() {
        var a = new AEvent();
        var e = Event.of(a).atTimestamp(Instant.now());
        assertSame(a, e.data());
        assertNotNull(e.timestamp());
    }

    @Test
    void with_header() {
        var a = new AEvent();
        var e = Event.of(a).withHeader("color", "blue");
        assertEquals("blue", e.header("color"));
    }

    // JVM additions

    @Test
    void a_new_event_belongs_to_the_default_tenant() {
        assertEquals(StorageConstants.DEFAULT_TENANT_ID, Event.of(new AEvent()).tenantId());
        assertEquals("*DEFAULT*", StorageConstants.DEFAULT_TENANT_ID);
    }

    @Test
    void events_are_equal_by_id() {
        var one = Event.of(new AEvent());
        var two = Event.of(new BEvent()).id(one.id());
        assertEquals(one, Event.of(new AEvent()).id(one.id()));
        assertNotEquals(one, Event.of(new AEvent()));
        assertEquals(one.hashCode(), two.hashCode());
    }

    @Test
    void with_tag_refuses_a_collection() {
        var e = Event.of(new AEvent());
        assertThrows(IllegalArgumentException.class, () -> e.withTag(java.util.List.of("a", "b")));
        e.withTags(java.util.List.of("a", "b"));
        assertEquals(2, e.tags().size());
        assertEquals(new EventTag(String.class, "a"), e.tags().get(0));
    }

    @Test
    void replace_tags_keeps_each_tag_once() {
        var tag = new EventTag(String.class, "a");
        var e = Event.of(new AEvent()).replaceTags(java.util.List.of(tag, tag));
        assertEquals(java.util.List.of(tag), e.tags());
        assertNull(Event.of(new AEvent()).tags());
    }
}
