package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.LetterEvents;
import net.jasperfx.events.LetterEvents.Assigned;
import net.jasperfx.events.LetterEvents.AssignedToUser;
import net.jasperfx.events.LetterEvents.LetterCounts;
import net.jasperfx.events.LetterEvents.User;
import net.jasperfx.events.References;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.grouping.SliceGroup;
import org.junit.jupiter.api.Test;

/** EventTests/Projections/WithAlternateSessionTests.cs (JasperFx v3.38.1). */
class WithAlternateSessionTests {
    private final FakeStorage<User, String> primaryUsers = new FakeStorage<>(User::userName, (user, id) -> { });
    private final FakeStorage<User, String> ancillaryUsers = new FakeStorage<>(User::userName, (user, id) -> { });
    private final FakeOperations primarySession = new FakeOperations().with(User.class, primaryUsers);
    private final FakeOperations ancillarySession = new FakeOperations().with(User.class, ancillaryUsers);
    private final SliceGroup<LetterCounts, UUID> theGroup = new SliceGroup<>();

    WithAlternateSessionTests() {
        theGroup.operations(primarySession);
    }

    private UUID addSlice(String text, String userName) {
        var events = new ArrayList<EventEnvelope<?>>(LetterEvents.toLetterEventsWithWrapper(text));
        if (!userName.isEmpty()) events.add(Event.of(new Assigned(userName)));

        var slice = new EventSlice<LetterCounts, UUID>(UUID.randomUUID(), StorageConstants.DEFAULT_TENANT_ID, events);
        theGroup.putSlice(slice);
        return slice.id();
    }

    @Test
    void alternate_session_storage_is_used_instead_of_primary() {
        var id = addSlice("AAABCCDDDD", "Bill");
        ancillaryUsers.documents.put("Bill", new User("Bill", "William"));

        theGroup.enrichWith(User.class)
                .withAlternateSession(ancillarySession)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .enrich((slice, e, user) -> slice.replaceEvent(e, new AssignedToUser(user)));

        var enriched = theGroup.findSlice(id).events().stream()
                .filter(e -> e.data() instanceof AssignedToUser).map(e -> (AssignedToUser) e.data()).toList();
        assertEquals(1, enriched.size());
        assertEquals("Bill", enriched.get(0).user().userName());

        assertTrue(ancillarySession.fetchStorageWasCalled);
        assertFalse(primarySession.fetchStorageWasCalled);
    }

    @Test
    void alternate_session_is_disposed_after_enrichment_completes() {
        addSlice("AAABCCDDDD", "Bill");
        ancillaryUsers.documents.put("Bill", new User("Bill", "William"));

        theGroup.enrichWith(User.class)
                .withAlternateSession(ancillarySession)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .enrich((slice, e, user) -> { });

        assertTrue(ancillarySession.wasClosed);
    }

    @Test
    void alternate_session_is_disposed_even_when_no_matching_events() {
        addSlice("AAABCCDDDD", "");

        theGroup.enrichWith(User.class)
                .withAlternateSession(ancillarySession)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .enrich((slice, e, user) -> { });

        assertTrue(ancillarySession.wasClosed);
    }

    @Test
    void primary_session_is_not_disposed_by_normal_enrichment() {
        addSlice("AAABCCDDDD", "Bill");
        primaryUsers.documents.put("Bill", new User("Bill", "William"));

        theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .enrich((slice, e, user) -> { });

        assertFalse(primarySession.wasClosed);
    }

    @Test
    void add_references_also_works_via_alternate_session() {
        var id = addSlice("AAABCCDDDD", "Bill");
        ancillaryUsers.documents.put("Bill", new User("Bill", "William"));

        theGroup.enrichWith(User.class)
                .withAlternateSession(ancillarySession)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .addReferences();

        assertFalse(References.allReferenced(theGroup.findSlice(id).events(), User.class).isEmpty());
        assertTrue(ancillarySession.wasClosed);
    }
}
