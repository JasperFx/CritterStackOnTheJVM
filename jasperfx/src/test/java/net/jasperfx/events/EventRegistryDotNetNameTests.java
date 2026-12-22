package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * EventTests/EventRegistryTypeNameTests.cs, EventRegistryDotNetNameTests: the cache from stored type names (the
 * {@code mt_dotnet_type} column) to types. On the JVM the stored name is the binary class name.
 */
class EventRegistryDotNetNameTests {
    private static final String FOREIGN = "some.other.deployment.QuestStarted";

    private static String nameOf(Class<?> type) {
        return type.getName();
    }

    @Test
    void an_unregistered_name_that_loads_resolves() {
        assertSame(QuestStarted.class, new EventRegistry().resolveEventType(nameOf(QuestStarted.class)));
    }

    @Test
    void a_name_nothing_can_load_is_null_rather_than_a_failure() {
        assertNull(new EventRegistry().resolveEventType(FOREIGN));
    }

    @Test
    void null_and_empty_names_are_null_and_never_probe() {
        var registry = new ProbingRegistry();
        assertNull(registry.resolveEventType(null));
        assertNull(registry.resolveEventType(""));
        assertTrue(registry.probes.isEmpty());
    }

    @Test
    void a_hit_is_probed_once() {
        var registry = new ProbingRegistry(n -> QuestStarted.class);
        for (var i = 0; i < 5; i++) assertSame(QuestStarted.class, registry.resolveEventType("quests.Started"));
        assertEquals(1, registry.probes.size());
    }

    @Test
    void a_miss_is_probed_once() {
        // A stream full of foreign events asks this once per row
        var registry = new ProbingRegistry();
        for (var i = 0; i < 5; i++) assertNull(registry.resolveEventType(FOREIGN));
        assertEquals(1, registry.probes.size());
    }

    @Test
    void a_registered_type_never_reaches_the_probe() {
        var registry = new ProbingRegistry();
        registry.addEventType(QuestStarted.class);
        var type = QuestStarted.class;

        assertSame(type, registry.resolveEventType(registry.eventMappingFor(type).javaTypeName()));
        assertSame(type, registry.resolveEventType(type.getName()));
        assertSame(type, registry.resolveEventType(type.getCanonicalName()));

        assertTrue(registry.probes.isEmpty());
    }

    @Test
    void a_later_registration_replaces_the_miss_for_its_own_name() {
        // The probe can never find this type, which is what a type in another class loader looks like
        var registry = new ProbingRegistry();
        var name = nameOf(QuestStarted.class);

        assertNull(registry.resolveEventType(name));
        registry.addEventType(QuestStarted.class);

        assertSame(QuestStarted.class, registry.resolveEventType(name));
        assertEquals(1, registry.probes.size());
    }

    @Test
    void a_later_registration_expires_a_miss_for_another_name_in_the_same_assembly() {
        // Registering QuestStarted is what made its neighbour loadable, though nothing registered the neighbour
        var loaded = new boolean[] {false};
        var neighbour = nameOf(QuestEnded.class);
        var registry = new ProbingRegistry(n -> loaded[0] ? QuestEnded.class : null);

        assertNull(registry.resolveEventType(neighbour));
        loaded[0] = true;
        registry.addEventType(QuestStarted.class);

        assertSame(QuestEnded.class, registry.resolveEventType(neighbour));
    }

    @Test
    void an_expired_miss_is_probed_once_more_and_cached_again() {
        var registry = new ProbingRegistry();
        assertNull(registry.resolveEventType(FOREIGN));
        registry.addEventType(QuestStarted.class);
        for (var i = 0; i < 5; i++) assertNull(registry.resolveEventType(FOREIGN));
        assertEquals(2, registry.probes.size());
    }

    @Test
    void registering_a_known_type_again_does_not_expire_anything() {
        var registry = new ProbingRegistry();
        registry.addEventType(QuestStarted.class);
        assertNull(registry.resolveEventType(FOREIGN));

        registry.addEventType(QuestStarted.class);
        registry.eventMappingFor(QuestStarted.class);

        assertNull(registry.resolveEventType(FOREIGN));
        assertEquals(1, registry.probes.size());
    }

    @Test
    void a_registration_during_the_probe_is_not_lost_to_the_miss_it_is_racing() {
        var registered = new boolean[] {false};
        var neighbour = nameOf(QuestEnded.class);
        var holder = new ProbingRegistry[1];
        holder[0] = new ProbingRegistry(n -> {
            if (registered[0]) return QuestEnded.class;
            registered[0] = true;
            holder[0].addEventType(QuestStarted.class);
            return null;
        });

        assertNull(holder[0].resolveEventType(neighbour));
        assertSame(QuestEnded.class, holder[0].resolveEventType(neighbour));
    }

    @Test
    void a_store_with_its_own_mappings_invalidates_through_the_same_call() {
        var registry = new OwnMappingsRegistry();
        var name = nameOf(QuestStarted.class);

        assertNull(registry.resolveEventType(name));
        registry.addEventType(QuestStarted.class);

        assertSame(QuestStarted.class, registry.resolveEventType(name));
    }

    @Test
    void a_registered_type_wins_over_what_the_name_loads_as() {
        var registry = new ProbingRegistry(n -> QuestEnded.class);
        var name = nameOf(QuestStarted.class);

        assertSame(QuestEnded.class, registry.resolveEventType(name));
        registry.addEventType(QuestStarted.class);
        assertSame(QuestStarted.class, registry.resolveEventType(name));
    }

    @Test
    void a_store_can_recognize_a_name_that_no_longer_loads() {
        assertSame(Archived.class, new MovedTypeRegistry().resolveEventType("marten.events.Archived"));
    }

    @Test
    void a_name_that_merely_contains_a_moved_type_is_not_that_type() {
        assertNull(new MovedTypeRegistry().resolveEventType("acme.ArchivedOrderPlaced"));
        assertNull(new EventRegistry().resolveEventType("acme.events.TombstoneRaised"));
    }

    @Test
    void type_for_dot_net_name_returns_what_resolves() {
        assertSame(QuestStarted.class, new EventRegistry().typeForJavaName(nameOf(QuestStarted.class)));
    }

    @Test
    void type_for_dot_net_name_refuses_what_does_not() {
        var ex = assertThrows(UnknownEventTypeException.class, () -> new EventRegistry().typeForJavaName(FOREIGN));
        assertEquals(FOREIGN, ex.eventTypeName());
    }

    @Test
    void type_for_dot_net_name_does_not_probe_for_every_failed_row() {
        var registry = new ProbingRegistry();
        for (var i = 0; i < 5; i++) assertThrows(UnknownEventTypeException.class, () -> registry.typeForJavaName(FOREIGN));
        assertEquals(1, registry.probes.size());
    }

    // JVM: a nested class is stored by its binary name and found by its canonical one too
    @Test
    void a_nested_type_resolves_by_binary_and_canonical_name() {
        var registry = new EventRegistry();
        assertSame(GroupEvents.Created.class, registry.resolveEventType("net.jasperfx.events.GroupEvents$Created"));
        registry.addEventType(GroupEvents.Created.class);
        assertSame(GroupEvents.Created.class, registry.resolveEventType("net.jasperfx.events.GroupEvents.Created"));
    }

    public record QuestStarted() {}

    public record QuestEnded() {}

    public record Archived() {}

    private static class ProbingRegistry extends EventRegistry {
        final List<String> probes = new ArrayList<>();
        final Function<String, Class<?>> probe;

        ProbingRegistry() { this(n -> null); }

        ProbingRegistry(Function<String, Class<?>> probe) { this.probe = probe; }

        @Override
        protected Class<?> loadEventType(String javaTypeName) {
            probes.add(javaTypeName);
            return probe.apply(javaTypeName);
        }
    }

    private static class OwnMappingsRegistry extends EventRegistry {
        private final Map<Class<?>, EventMapping<?>> mappings = new HashMap<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> EventMapping<T> eventMappingFor(Class<T> eventType) {
            var mapping = mappings.get(eventType);
            if (mapping == null) {
                mapping = EventMapping.forType(eventType);
                mappings.put(eventType, mapping);
                registerJavaTypeNames(mapping);
            }
            return (EventMapping<T>) mapping;
        }

        @Override
        protected Class<?> loadEventType(String javaTypeName) { return null; }
    }

    private static class MovedTypeRegistry extends EventRegistry {
        @Override
        protected Class<?> loadEventType(String javaTypeName) {
            return javaTypeName.equals("marten.events.Archived") ? Archived.class : super.loadEventType(javaTypeName);
        }
    }
}
