package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.CEvent;
import net.jasperfx.events.DEvent;
import net.jasperfx.events.EEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.LetterEvents;
import net.jasperfx.events.LetterEvents.Assigned;
import net.jasperfx.events.LetterEvents.AssignedToUser;
import net.jasperfx.events.LetterEvents.LetterCounts;
import net.jasperfx.events.LetterEvents.MultipleAssigned;
import net.jasperfx.events.LetterEvents.User;
import net.jasperfx.events.References;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.grouping.SliceGroup;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Projections/SliceGroupTests.cs (JasperFx v3.38.1): enriching the slices of a group with entities read
 * through the projection storage, and finding a cache an upstream projection keeps.
 *
 * <p>{@code enrich_aggregate_cache_for_multiple_event_types_using_stream_id} names its fifteen event types as
 * type arguments in .NET; the JVM has the one form that takes the classes, so both facts call it.
 */
class SliceGroupTests {
    private final FakeStorage<User, String> theUsers = new FakeStorage<>(User::userName, (user, id) -> { });
    private final FakeOperations theOperations = new FakeOperations().with(User.class, theUsers);
    private final SliceGroup<LetterCounts, UUID> theGroup = new SliceGroup<>();

    SliceGroupTests() {
        theGroup.operations(theOperations);
    }

    private UUID addSlice(String text, String userName) {
        var events = new ArrayList<EventEnvelope<?>>(LetterEvents.toLetterEventsWithWrapper(text));
        if (!userName.isEmpty()) events.add(Event.of(new Assigned(userName)));

        var slice = new EventSlice<LetterCounts, UUID>(UUID.randomUUID(), StorageConstants.DEFAULT_TENANT_ID, events);
        theGroup.putSlice(slice);
        return slice.id();
    }

    private UUID addSliceOf(Object... data) {
        var events = new ArrayList<EventEnvelope<?>>();
        for (var item : data) events.add(Event.of(item));
        var slice = new EventSlice<LetterCounts, UUID>(UUID.randomUUID(), StorageConstants.DEFAULT_TENANT_ID, events);
        theGroup.putSlice(slice);
        return slice.id();
    }

    private SliceGroup<LetterCounts, String> buildStringGroup() {
        var group = new SliceGroup<LetterCounts, String>();
        group.operations(theOperations);
        return group;
    }

    private static void addStringSlice(SliceGroup<LetterCounts, String> group, String id, Object data) {
        group.putSlice(new EventSlice<>(id, StorageConstants.DEFAULT_TENANT_ID, List.of(Event.of(data))));
    }

    private void users(String... names) {
        var real = Map.of("Bill", "William", "Tom", "Thomas", "Todd", "Todd");
        for (var name : names) theUsers.documents.put(name, new User(name, real.get(name)));
    }

    private static <ID> String assignedUserOf(SliceGroup<LetterCounts, ID> group, ID id) {
        var names = group.findSlice(id).events().stream()
                .filter(e -> e.data() instanceof AssignedToUser)
                .map(e -> ((AssignedToUser) e.data()).user().userName())
                .toList();
        assertEquals(1, names.size());
        return names.get(0);
    }

    private static <ID> List<String> referencedUsersOf(SliceGroup<LetterCounts, ID> group, ID id) {
        return References.allReferenced(group.findSlice(id).events(), User.class).stream().map(User::userName).toList();
    }

    @Test
    void fetch_aggregate_cache_with_no_cache_hits() {
        addSlice("AAABCCDDDD", "Bill");
        addSlice("AAABCCDDDD", "Tom");
        addSlice("AEEABCCDDDD", "Todd");
        addSlice("AAABCCDDDD", "");
        addSlice("EAABCCDDDD", "");
        addSlice("BAABCCDDDD", "Todd");
        addSlice("ACCCEEEEAABCCDDDD", "Bill");
        users("Bill", "Tom", "Todd");

        var cache = theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .fetchEntities();

        assertTrue(cache.contains("Bill"));
        assertTrue(cache.contains("Tom"));
        assertTrue(cache.contains("Todd"));
    }

    @Test
    void enrich_aggregate_cache_with_no_cache_hits() {
        var id1 = addSlice("AAABCCDDDD", "Bill");
        var id2 = addSlice("AAABCCDDDD", "Tom");
        addSlice("AEEABCCDDDD", "Todd");
        addSlice("AAABCCDDDD", "");
        addSlice("EAABCCDDDD", "");
        var id6 = addSlice("BAABCCDDDD", "Todd");
        var id7 = addSlice("ACCCEEEEAABCCDDDD", "Bill");
        users("Bill", "Tom", "Todd");

        theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .enrich((slice, e, user) -> slice.replaceEvent(e, new AssignedToUser(user)));

        assertEquals("Bill", assignedUserOf(theGroup, id1));
        assertEquals("Tom", assignedUserOf(theGroup, id2));
        assertEquals("Todd", assignedUserOf(theGroup, id6));
        assertEquals("Bill", assignedUserOf(theGroup, id7));
    }

    @Test
    void fetch_aggregate_cache_returns_null_with_no_hits() {
        addSlice("AAABCCDDDD", "");
        addSlice("AAABCCDDDD", "");
        addSlice("AEEABCCDDDD", "");
        addSlice("AAABCCDDDD", "");
        addSlice("EAABCCDDDD", "");
        addSlice("BAABCCDDDD", "");
        addSlice("ACCCEEEEAABCCDDDD", "");

        var cache = theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .fetchEntities();

        assertInstanceOf(NulloAggregateCache.class, cache);
    }

    private static Event<Assigned> assignedEventWithHeader(String headerUserName) {
        return Event.of(new Assigned("WRONG")).withHeader("userName", headerUserName);
    }

    @Test
    void enrich_aggregate_cache_using_forentityidfromevent() {
        var id1 = addSlice("AAABCCDDDD", "");
        var id2 = addSlice("AAABCCDDDD", "");
        var id3 = addSlice("AEEABCCDDDD", "");
        users("Bill", "Tom", "Todd");

        theGroup.findSlice(id1).addEvent(assignedEventWithHeader("Bill"));
        theGroup.findSlice(id2).addEvent(assignedEventWithHeader("Tom"));
        theGroup.findSlice(id3).addEvent(assignedEventWithHeader("Todd"));

        theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityIdFromEvent(e -> (String) e.headers().get("userName"))
                .enrich((slice, e, user) -> slice.replaceEvent(e, new AssignedToUser(user)));

        assertEquals("Bill", assignedUserOf(theGroup, id1));
        assertEquals("Tom", assignedUserOf(theGroup, id2));
        assertEquals("Todd", assignedUserOf(theGroup, id3));
    }

    @Test
    void enrich_aggregate_cache_using_forentityidfromstreamid() {
        var group = buildStringGroup();
        addStringSlice(group, "Bill", new Assigned("WRONG"));
        users("Bill");

        group.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityIdFromStreamId()
                .addReferences();

        assertEquals(List.of("Bill"), referencedUsersOf(group, "Bill"));
        assertEquals(List.of("Bill"), theUsers.loadedIds);
    }

    @Test
    void enrich_aggregate_cache_for_multiple_event_types_using_stream_id() {
        var group = buildStringGroup();
        addStringSlice(group, "Bill", new AEvent());
        addStringSlice(group, "Tom", new BEvent());
        addStringSlice(group, "Todd", new CEvent());
        users("Bill", "Tom", "Todd");

        group.enrichWith(User.class)
                .forEvents(AEvent.class, BEvent.class, CEvent.class, DEvent.class, EEvent.class, Assigned.class,
                        AssignedToUser.class, LetterCounts.class, MultipleAssigned.class)
                .forEntityIdFromStreamId()
                .addReferences();

        assertEquals(List.of("Bill"), referencedUsersOf(group, "Bill"));
        assertEquals(List.of("Tom"), referencedUsersOf(group, "Tom"));
        assertEquals(List.of("Todd"), referencedUsersOf(group, "Todd"));
        assertEquals(List.of("Bill", "Todd", "Tom"), theUsers.loadedIds.stream().sorted().toList());
    }

    @Test
    void enrich_aggregate_cache_for_multiple_event_type_objects_using_stream_id() {
        var group = buildStringGroup();
        addStringSlice(group, "Bill", new AEvent());
        addStringSlice(group, "Tom", new BEvent());
        addStringSlice(group, "Todd", new CEvent());
        users("Bill", "Tom", "Todd");

        group.enrichWith(User.class)
                .forEvents(AEvent.class, BEvent.class)
                .forEntityIdFromStreamId()
                .addReferences();

        assertEquals(List.of("Bill"), referencedUsersOf(group, "Bill"));
        assertEquals(List.of("Tom"), referencedUsersOf(group, "Tom"));
        assertEquals(List.of(), referencedUsersOf(group, "Todd"));
        assertEquals(List.of("Bill", "Tom"), theUsers.loadedIds.stream().sorted().toList());
    }

    @Test
    void try_find_upstream_cache_returns_false_when_no_upstream() {
        assertNull(theGroup.findUpstreamCache(User.class));
    }

    /** An upstream execution that keeps a cache for users, or none. */
    private record Upstream(AggregateCache<String, User> perTenant) implements AggregateCacheSource {
        @Override
        @SuppressWarnings("unchecked")
        public <ID, S> AggregateCaching<ID, S> findAggregateCache(Class<S> documentType) {
            if (perTenant == null || documentType != User.class) return null;
            return tenantId -> (AggregateCache<ID, S>) perTenant;
        }
    }

    @Test
    void try_find_upstream_cache_returns_per_tenant_cache_from_matching_upstream() {
        var perTenantCache = new DictionaryAggregateCache<String, User>(Map.of());
        theGroup.upstream(List.of(new Upstream(perTenantCache)));

        assertSame(perTenantCache, theGroup.findUpstreamCache(User.class));
    }

    @Test
    void try_find_upstream_cache_walks_past_non_matching_upstream_executions() {
        var perTenantCache = new DictionaryAggregateCache<String, User>(Map.of());
        theGroup.upstream(List.of(new Upstream(null), new Upstream(perTenantCache)));

        assertSame(perTenantCache, theGroup.findUpstreamCache(User.class));
    }

    @Test
    void for_entity_ids_fans_out_one_event_to_many_references() {
        var sliceId = addSliceOf(new MultipleAssigned(List.of("Bill", "Tom", "Todd")));
        users("Bill", "Tom", "Todd");

        theGroup.enrichWith(User.class)
                .forEvent(MultipleAssigned.class)
                .forEntityIds(MultipleAssigned::userNames)
                .addReferences();

        assertEquals(List.of("Bill", "Tom", "Todd"), referencedUsersOf(theGroup, sliceId));
    }

    @Test
    void for_entity_ids_skips_missing_ids() {
        var sliceId = addSliceOf(new MultipleAssigned(List.of("Bill", "Ghost")));
        users("Bill");

        theGroup.enrichWith(User.class)
                .forEvent(MultipleAssigned.class)
                .forEntityIds(MultipleAssigned::userNames)
                .addReferences();

        assertEquals(List.of("Bill"), referencedUsersOf(theGroup, sliceId));
    }

    @Test
    void for_entity_ids_dedupes_loads_for_same_id_across_events() {
        addSliceOf(new MultipleAssigned(List.of("Bill", "Tom")), new MultipleAssigned(List.of("Bill", "Todd")));
        users("Bill", "Tom", "Todd");

        theGroup.enrichWith(User.class)
                .forEvent(MultipleAssigned.class)
                .forEntityIds(MultipleAssigned::userNames)
                .addReferences();

        assertEquals(List.of("Bill", "Todd", "Tom"), theUsers.loadedIds.stream().sorted().toList());
    }

    @Test
    void for_entity_ids_returns_nullo_cache_when_no_ids_extracted() {
        addSliceOf(new MultipleAssigned(List.of()));

        var cache = theGroup.enrichWith(User.class)
                .forEvent(MultipleAssigned.class)
                .forEntityIds(MultipleAssigned::userNames)
                .fetchEntities();

        assertInstanceOf(NulloAggregateCache.class, cache);
    }

    @Test
    void for_entity_ids_enrich_async_invokes_callback_per_resolved_entity() {
        addSliceOf(new MultipleAssigned(List.of("Bill", "Ghost", "Tom")));
        users("Bill", "Tom");

        var seen = new ArrayList<String>();
        theGroup.enrichWith(User.class)
                .forEvent(MultipleAssigned.class)
                .forEntityIds(MultipleAssigned::userNames)
                .enrich((slice, e, user) -> seen.add(user.userName()));

        assertEquals(List.of("Bill", "Tom"), seen);
    }

    @Test
    void enrich_with_using_entity_query() {
        var id1 = addSlice("AAABCCDDDD", "Bill");
        var id2 = addSlice("AAABCCDDDD", "Tom");
        var id3 = addSlice("AEEABCCDDDD", "Todd");
        var id4 = addSlice("AAABCCDDDD", "");
        users("Bill", "Tom", "Todd");

        theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .<String>enrichUsingEntityQuery((slices, events, cache) -> {
                    var names = new LinkedHashSet<String>();
                    for (var e : events) names.add(e.data().userName());
                    var found = theUsers.loadMany(names);

                    for (var slice : slices) {
                        for (var e : List.copyOf(slice.events())) {
                            if (e.data() instanceof Assigned assigned && found.containsKey(assigned.userName())) {
                                slice.replaceEvent(e, new AssignedToUser(found.get(assigned.userName())));
                            }
                        }
                    }
                });

        assertEquals("Bill", assignedUserOf(theGroup, id1));
        assertEquals("Tom", assignedUserOf(theGroup, id2));
        assertEquals("Todd", assignedUserOf(theGroup, id3));
        assertTrue(theGroup.findSlice(id4).events().stream().noneMatch(e -> e.data() instanceof AssignedToUser));
    }

    // ---- JVM only

    /** JVM only: with a cache upstream, only the entities it does not hold are read, and they are kept in it. */
    @Test
    void entities_an_upstream_cache_holds_are_not_read_again() {
        addSlice("AB", "Bill");
        addSlice("AB", "Tom");
        users("Bill", "Tom");

        var cache = new MapCache();
        cache.store("Bill", new User("Bill", "cached"));
        theGroup.upstream(List.of(new Upstream(cache)));

        var fetched = theGroup.enrichWith(User.class)
                .forEvent(Assigned.class)
                .forEntityId(Assigned::userName)
                .fetchEntities();

        assertSame(cache, fetched);
        assertEquals(List.of("Tom"), theUsers.loadedIds);
        assertEquals("cached", cache.find("Bill").realName());
        assertEquals("Thomas", cache.find("Tom").realName());
    }

    /** A cache that keeps what it is handed, as the cache of an upstream projection does. */
    private static final class MapCache implements AggregateCache<String, User> {
        private final Map<String, User> items = new java.util.HashMap<>();
        @Override public User find(String key) { return items.get(key); }
        @Override public void store(String key, User item) { items.put(key, item); }
        @Override public void compactIfNecessary() { }
        @Override public void tryRemove(String key) { items.remove(key); }
        @Override public boolean contains(String key) { return items.containsKey(key); }
    }

    /** JVM only: enrichment reads through the session, so a group outside projection execution refuses it. */
    @Test
    void enrichment_needs_the_operations_of_a_projection_execution() {
        var group = new SliceGroup<LetterCounts, UUID>();

        var refused = assertThrows(IllegalStateException.class, () -> group.enrichWith(User.class));
        assertEquals("This method can only be used within projection execution", refused.getMessage());
    }

    /** JVM only: the two messages of {@code forEvents}. */
    @Test
    void for_events_needs_event_types() {
        var step = theGroup.enrichWith(User.class);

        assertEquals("At least one event type is required",
                assertThrows(IllegalArgumentException.class, step::forEvents).getMessage());
        assertEquals("Event types cannot contain null values",
                assertThrows(IllegalArgumentException.class, () -> step.forEvents(AEvent.class, null)).getMessage());
    }
}
