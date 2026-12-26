package net.jasperfx.events;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JasperFx's {@code EventTests/StubEventStreamTests.cs} and Marten's {@code EventSourcingTests/StubEventStreamTests.cs}.
 * There is no cancellation token on the JVM's handle, so {@code the_cancellation_token_is_settable} has no twin.
 */
class StubEventStreamTests {
    record Account(int balance, boolean frozen) {}
    record FundsWithdrawn(int amount) {}
    record WithdrawalRejected(String reason) {}

    private static StubEventStream<Account> stream() { return new StubEventStream<>(new Account(500, false)); }

    // ---- recording appends

    @Test
    void append_one_is_recorded() {
        var stream = stream();
        stream.appendOne(new FundsWithdrawn(100));
        assertEquals(List.of(new FundsWithdrawn(100)), stream.eventsAppended());
    }

    @Test
    void append_many_by_params_is_recorded_in_order() {
        var stream = stream();
        stream.appendMany(new FundsWithdrawn(100), new WithdrawalRejected("Frozen"));
        assertEquals(List.of(new FundsWithdrawn(100), new WithdrawalRejected("Frozen")), stream.eventsAppended());
    }

    @Test
    void append_many_by_enumerable_is_recorded_in_order() {
        var stream = stream();
        stream.appendMany(List.of(new FundsWithdrawn(100), new FundsWithdrawn(50)));
        assertEquals(List.of(new FundsWithdrawn(100), new FundsWithdrawn(50)), stream.eventsAppended());
    }

    @Test
    void every_append_path_lands_in_one_list_in_call_order() {
        var stream = stream();
        stream.appendOne(new FundsWithdrawn(1));
        stream.appendMany(new FundsWithdrawn(2));
        stream.appendMany(List.of(new FundsWithdrawn(3)));
        assertEquals(List.of(new FundsWithdrawn(1), new FundsWithdrawn(2), new FundsWithdrawn(3)), stream.eventsAppended());
    }

    @Test
    void a_fresh_stub_has_appended_nothing() {
        assertTrue(stream().eventsAppended().isEmpty());
    }

    // ---- the interface's own members

    @Test
    void the_aggregate_is_what_the_handler_was_given() {
        var account = new Account(500, false);
        assertSame(account, new StubEventStream<>(account).aggregate());
    }

    @Test
    void the_aggregate_can_be_null() {
        assertNull(new StubEventStream<Account>(null).aggregate());
    }

    @Test
    void the_versions_are_settable_for_a_version_sensitive_handler() {
        var stream = stream();
        // Unset by default: the stub does not guess a version for you
        assertEquals(0, stream.startingVersion());
        assertEquals(0, stream.currentVersion());

        stream.startingVersion(3).currentVersion(5);
        assertEquals(3, stream.startingVersion());
        assertEquals(5, stream.currentVersion());
    }

    @Test
    void the_identities_are_populated_and_settable() {
        var stream = stream();
        assertNotEquals(new UUID(0, 0), stream.id());
        assertNotNull(stream.key());
        assertFalse(stream.key().isEmpty());

        var id = UUID.randomUUID();
        stream.id(id).key("account/1");
        assertEquals(id, stream.id());
        assertEquals("account/1", stream.key());
    }

    @Test
    void two_stubs_do_not_share_an_identity() {
        assertNotEquals(stream().id(), stream().id());
    }

    @Test
    void always_enforce_consistency_round_trips() {
        var stream = stream();
        assertFalse(stream.alwaysEnforceConsistency());
        stream.alwaysEnforceConsistency(true);
        assertTrue(stream.alwaysEnforceConsistency());
    }

    @Test
    void try_fast_forward_version_is_inert() {
        var stream = stream().startingVersion(2);
        stream.appendOne(new FundsWithdrawn(100));
        stream.tryFastForwardVersion();
        // Nothing to fast forward in a stub, and nothing lost either
        assertEquals(2, stream.startingVersion());
        assertEquals(1, stream.eventsAppended().size());
    }

    // ---- event envelopes, without a store

    @Test
    void events_are_wrapped_in_envelopes_carrying_the_conventional_type_name() {
        var stream = stream();
        stream.appendOne(new FundsWithdrawn(100));
        var envelope = stream.events().get(0);
        assertEquals(FundsWithdrawn.class, envelope.eventType());
        assertEquals("funds_withdrawn", envelope.eventTypeName());
        assertEquals(new FundsWithdrawn(100), envelope.data());
    }

    @Test
    void the_envelopes_follow_the_appended_events_in_order() {
        var stream = stream();
        stream.appendMany(new FundsWithdrawn(100), new WithdrawalRejected("Frozen"));
        assertEquals(List.of(FundsWithdrawn.class, WithdrawalRejected.class), stream.events().stream().map(EventEnvelope::eventType).toList());
    }

    /** Marten's {@code marten_stub_honors_configured_event_aliases} as well: a store's registry is an {@link EventRegistry}. */
    @Test
    void a_supplied_registry_decides_the_type_names() {
        var registry = new EventRegistry();
        registry.mapEventType(FundsWithdrawn.class, "withdrew");
        var stream = new StubEventStream<>(new Account(500, false), registry);
        stream.appendOne(new FundsWithdrawn(100));
        assertEquals("withdrew", stream.events().get(0).eventTypeName());
    }

    @Test
    void a_null_registry_is_rejected_where_it_is_given_rather_than_where_it_is_used() {
        assertThrows(NullPointerException.class, () -> new StubEventStream<Account>(null, null));
    }

    // ---- the scenario this exists for

    @ParameterizedTest
    @CsvSource({"500,false,100,FundsWithdrawn", "50,false,100,WithdrawalRejected", "500,true,100,WithdrawalRejected"})
    void unit_testing_a_handler_that_takes_a_stream(int balance, boolean frozen, int amount, String expected) {
        var stream = new StubEventStream<>(new Account(balance, frozen));
        handle(amount, stream);
        assertEquals(1, stream.eventsAppended().size());
        assertEquals(expected, stream.eventsAppended().get(0).getClass().getSimpleName());
    }

    @Test
    void a_handler_can_see_the_stream_does_not_exist_yet() {
        var stream = new StubEventStream<Account>(null);
        handle(100, stream);
        assertInstanceOf(WithdrawalRejected.class, stream.eventsAppended().get(0));
    }

    @Test
    void a_command_that_spans_two_streams() {
        var from = new StubEventStream<>(new Account(500, false)).id(UUID.randomUUID());
        var to = new StubEventStream<>(new Account(0, false)).id(UUID.randomUUID());
        transfer(3, from, to);
        assertEquals(List.of(new FundsWithdrawn(3)), from.eventsAppended());
        assertEquals(List.of(new FundsWithdrawn(-3)), to.eventsAppended());
    }

    @Test
    void the_two_streams_are_the_same_stream() {
        var id = UUID.randomUUID();
        var from = new StubEventStream<>(new Account(500, false)).id(id);
        var to = new StubEventStream<>(new Account(500, false)).id(id);
        transfer(3, from, to);
        assertInstanceOf(WithdrawalRejected.class, from.eventsAppended().get(0));
        assertTrue(to.eventsAppended().isEmpty());
    }

    private static void transfer(int amount, EventStream<Account> from, EventStream<Account> to) {
        if (from.id().equals(to.id())) {
            from.appendOne(new WithdrawalRejected("The same account"));
            return;
        }
        from.appendOne(new FundsWithdrawn(amount));
        to.appendOne(new FundsWithdrawn(-amount));
    }

    private static void handle(int amount, EventStream<Account> stream) {
        var account = stream.aggregate();
        if (account == null || account.frozen()) stream.appendOne(new WithdrawalRejected("Account is not available"));
        else if (account.balance() < amount) stream.appendOne(new WithdrawalRejected("Insufficient funds"));
        else stream.appendOne(new FundsWithdrawn(amount));
    }
}
