package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * EventTests/building_function_to_get_string_identity_from_ievent.cs. .NET's {@code readonly record struct} ids have no
 * JVM counterpart; their two tests cover the other wrapper shapes instead: a class with a static {@code of}
 * ({@link KilnId}) and a class with only a public constructor ({@link KettleKey}). Kotlin value classes are covered in
 * jasperfx-kotlin.
 */
class building_function_to_get_string_identity_from_ievent {
    @Test
    void get_id_as_guid() {
        var func = IdentitySource.forEvents(UUID.class);
        var e = Event.of(new AEvent()).streamId(UUID.randomUUID());
        assertEquals(e.streamId(), func.apply(e));
    }

    @Test
    void get_id_as_string() {
        var func = IdentitySource.forEvents(String.class);
        var e = Event.of(new AEvent()).streamKey(UUID.randomUUID().toString());
        assertEquals(e.streamKey(), func.apply(e));
    }

    @Test
    void get_id_as_strong_typed_guid_wrapper() {
        var func = IdentitySource.forEvents(InvoiceId.class);
        var e = Event.of(new AEvent()).streamId(UUID.randomUUID());
        assertEquals(e.streamId(), func.apply(e).value());
    }

    @Test
    void get_id_as_strong_typed_string_wrapper() {
        var func = IdentitySource.forEvents(OrderId.class);
        var e = Event.of(new AEvent()).streamKey(UUID.randomUUID().toString());
        assertEquals(e.streamKey(), func.apply(e).value());
    }

    @Test
    void get_id_as_readonly_record_struct_guid_wrapper() {
        var func = IdentitySource.forEvents(KilnId.class);
        var e = Event.of(new AEvent()).streamId(UUID.randomUUID());
        assertEquals(e.streamId(), func.apply(e).value());
    }

    @Test
    void get_id_as_readonly_record_struct_string_wrapper() {
        var func = IdentitySource.forEvents(KettleKey.class);
        var e = Event.of(new AEvent()).streamKey(UUID.randomUUID().toString());
        assertEquals(e.streamKey(), func.apply(e).value());
    }

    @Test
    void stream_action_id_as_strong_typed_guid_wrappers() {
        var action = new StreamAction(UUID.randomUUID(), StreamActionType.APPEND);
        assertEquals(action.id(), StreamAction.identitySourceFor(InvoiceId.class).apply(action).value());
        assertEquals(action.id(), StreamAction.identitySourceFor(KilnId.class).apply(action).value());
    }

    @Test
    void stream_action_id_as_strong_typed_string_wrappers() {
        var action = new StreamAction(UUID.randomUUID().toString(), StreamActionType.APPEND);
        assertEquals(action.key(), StreamAction.identitySourceFor(OrderId.class).apply(action).value());
        assertEquals(action.key(), StreamAction.identitySourceFor(KettleKey.class).apply(action).value());
    }

    @Test
    void stream_action_id_as_guid_and_string() {
        var byId = new StreamAction(UUID.randomUUID(), StreamActionType.APPEND);
        assertEquals(byId.id(), StreamAction.identitySourceFor(UUID.class).apply(byId));
        var byKey = new StreamAction("kettle-1", StreamActionType.APPEND);
        assertEquals("kettle-1", StreamAction.identitySourceFor(String.class).apply(byKey));
    }

    // JVM additions

    @Test
    void event_identity_caches_per_type() {
        var e = Event.of(new AEvent()).streamId(UUID.randomUUID());
        assertEquals(e.streamId(), EventIdentity.identityFor(InvoiceId.class, e).value());
        assertEquals(e.streamId(), EventIdentity.identityFor(UUID.class, e));
    }

    @Test
    void an_unsupported_identity_type_says_what_is_supported() {
        var ex = assertThrows(UnsupportedOperationException.class, () -> IdentitySource.forEvents(Long.class));
        assertTrue(ex.getMessage().contains("UUID, String"), ex.getMessage());
    }

    public record InvoiceId(UUID value) {}

    public record OrderId(String value) {}

    public static final class KilnId {
        private final UUID value;
        private KilnId(UUID value) { this.value = value; }
        public static KilnId of(UUID value) { return new KilnId(value); }
        public UUID value() { return value; }
    }

    public static final class KettleKey {
        private final String value;
        public KettleKey(String value) { this.value = value; }
        public String value() { return value; }
    }
}
