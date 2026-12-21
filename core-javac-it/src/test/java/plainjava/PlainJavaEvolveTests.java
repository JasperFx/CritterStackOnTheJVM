package plainjava;

import critterstack.projections.EventEnvelope;
import critterstack.projections.Evolver;
import critterstack.projections.Evolvers;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Spike 3, Q2: the explicit evolve path works in a javac-only module (no KSP, no Kotlin on the classpath). */
class PlainJavaEvolveTests {
    private final UUID id = UUID.randomUUID();

    private <S> S run(Evolver<S> evolver, Object... events) {
        S state = null;
        long v = 0;
        for (Object e : events) state = evolver.evolve(state, id, EventEnvelope.of(e, ++v, v, id));
        return state;
    }

    @Test
    void an_explicit_evolve_projects_and_deletes() {
        Evolver<Account> ev = Evolvers.forProjection(new AccountProjection());
        Account a = run(ev, new AccountEvents.Opened("ann"), new AccountEvents.Deposited(5), new AccountEvents.Deposited(7));
        assertEquals(new Account("ann", 12, 3), a);
        assertNull(run(ev, new AccountEvents.Opened("ann"), new AccountEvents.Closed()));
    }

    @Test
    void handled_events_come_from_the_sealed_base_type() {
        Evolver<Account> ev = Evolvers.forProjection(new AccountProjection());
        assertEquals(Set.of(AccountEvents.Opened.class, AccountEvents.Deposited.class, AccountEvents.Closed.class), ev.handledEventTypes());
    }

    @Test
    void handled_events_come_from_the_handles_annotation() {
        Evolver<Long> ev = Evolvers.forProjection(new AuditProjection());
        assertEquals(Set.of(AccountEvents.Opened.class, AccountEvents.Deposited.class), ev.handledEventTypes());
        assertEquals(2L, run(ev, new AccountEvents.Opened("x"), new AccountEvents.Deposited(1)));
    }

    @Test
    void neither_sealed_nor_declared_means_every_event() {
        assertEquals(Set.of(), Evolvers.forProjection(new Unfiltered()).handledEventTypes());
    }
}
