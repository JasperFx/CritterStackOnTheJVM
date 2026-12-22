package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** EventTests/EventRegistryTypeNameTests.cs, EventRegistryAggregateAliasTests. */
class EventRegistryAggregateAliasTests {
    @Test
    void a_registry_that_chose_no_naming_function_invents_no_alias() {
        var ex = assertThrows(UnsupportedOperationException.class, () -> new EventRegistry().aggregateAliasFor(QuestParty.class));
        assertTrue(ex.getMessage().contains("aggregate alias"), ex.getMessage());
    }

    @Test
    void each_store_keeps_its_own_persisted_name() {
        assertEquals("quest_party", new TableAliasRegistry().aggregateAliasFor(QuestParty.class));
        assertEquals("QuestParty", new SimpleNameRegistry().aggregateAliasFor(QuestParty.class));
        assertEquals(QuestParty.class.getName(), new FullNameRegistry().aggregateAliasFor(QuestParty.class));
    }

    @Test
    void the_naming_function_runs_once_per_type() {
        var registry = new SimpleNameRegistry();
        registry.aggregateAliasFor(QuestParty.class);
        registry.aggregateAliasFor(QuestParty.class);
        registry.aggregateAliasFor(Guild.class);
        registry.aggregateAliasFor(QuestParty.class);
        assertEquals(2, registry.namingCalls);
    }

    @Test
    void a_failed_naming_call_is_not_cached() {
        var registry = new SimpleNameRegistry();
        registry.failure = new IllegalStateException("not yet");
        assertThrows(IllegalStateException.class, () -> registry.aggregateAliasFor(QuestParty.class));
        registry.failure = null;
        assertEquals("QuestParty", registry.aggregateAliasFor(QuestParty.class));
    }

    @Test
    void an_alias_resolves_back_to_its_aggregate_type() {
        var registry = new TableAliasRegistry();
        var alias = registry.aggregateAliasFor(QuestParty.class);
        assertSame(QuestParty.class, registry.aggregateTypeFor(alias));
        assertSame(QuestParty.class, registry.tryResolveAggregateType(alias));
    }

    @Test
    void an_unknown_alias_throws_from_the_strict_lookup_and_is_null_from_the_tolerant_one() {
        var registry = new SimpleNameRegistry();
        var ex = assertThrows(IllegalArgumentException.class, () -> registry.aggregateTypeFor("Mystery"));
        assertTrue(ex.getMessage().contains("Mystery"));
        assertNull(registry.tryResolveAggregateType("Mystery"));
    }

    @Test
    void a_null_or_empty_alias_is_null_and_never_searches() {
        var registry = new DiscoveringRegistry();
        assertNull(registry.tryResolveAggregateType(null));
        assertNull(registry.tryResolveAggregateType(""));
        assertTrue(registry.searches.isEmpty());
    }

    @Test
    void two_types_sharing_an_alias_keep_the_first_and_both_still_get_the_alias() {
        var registry = new SimpleNameRegistry();
        assertEquals("QuestParty", registry.aggregateAliasFor(QuestParty.class));
        assertEquals("QuestParty", registry.aggregateAliasFor(Elsewhere.QuestParty.class));
        assertSame(QuestParty.class, registry.aggregateTypeFor("QuestParty"));
    }

    @Test
    void an_alias_nothing_has_written_is_found_through_the_seam_and_then_cached() {
        var registry = new DiscoveringRegistry();
        registry.known.put("quest_party", QuestParty.class);
        assertSame(QuestParty.class, registry.tryResolveAggregateType("quest_party"));
        assertSame(QuestParty.class, registry.aggregateTypeFor("quest_party"));
        assertEquals(1, registry.searches.size());
    }

    @Test
    void a_miss_does_not_stop_a_later_alias_from_resolving() {
        var registry = new SimpleNameRegistry();
        assertNull(registry.tryResolveAggregateType("QuestParty"));
        registry.aggregateAliasFor(QuestParty.class);
        assertSame(QuestParty.class, registry.tryResolveAggregateType("QuestParty"));
    }

    @Test
    void the_written_alias_beats_a_search() {
        var registry = new DiscoveringRegistry();
        registry.known.put("quest_party", Guild.class);
        registry.aggregateAliasFor(QuestParty.class);
        assertSame(QuestParty.class, registry.tryResolveAggregateType("quest_party"));
        assertTrue(registry.searches.isEmpty());
    }

    @Test
    void a_store_that_still_overrides_the_public_member_is_not_routed_through_the_seam() {
        assertEquals("overridden", new OverridingRegistry().aggregateAliasFor(QuestParty.class));
    }

    @Test
    void stream_preparation_stamps_the_store_alias() {
        var registry = new TableAliasRegistry();
        var stream = StreamAction.start(registry, UUID.randomUUID(), new QuestStarted());
        stream.aggregateType(QuestParty.class);

        stream.prepareEvents(0, registry, LongStream.of(1).iterator(), new TestMetadata());

        assertEquals("quest_party", stream.aggregateTypeName());
        assertSame(QuestParty.class, registry.aggregateTypeFor("quest_party"));
    }

    public record QuestStarted() {}

    public static class QuestParty {}

    public static class Elsewhere {
        public static class QuestParty {}
    }

    public static class Guild {}

    private static class TableAliasRegistry extends EventRegistry {
        // Marten's
        @Override
        protected String aliasFor(Class<?> aggregateType) { return EventTypeNames.toTableAlias(aggregateType.getSimpleName()); }
    }

    private static class SimpleNameRegistry extends EventRegistry {
        int namingCalls;
        RuntimeException failure;

        // Polecat's and Fisher's
        @Override
        protected String aliasFor(Class<?> aggregateType) {
            namingCalls++;
            if (failure != null) throw failure;
            return aggregateType.getSimpleName();
        }
    }

    private static class FullNameRegistry extends EventRegistry {
        @Override
        protected String aliasFor(Class<?> aggregateType) { return aggregateType.getName(); }
    }

    private static class DiscoveringRegistry extends EventRegistry {
        final Map<String, Class<?>> known = new HashMap<>();
        final List<String> searches = new ArrayList<>();

        @Override
        protected String aliasFor(Class<?> aggregateType) { return EventTypeNames.toTableAlias(aggregateType.getSimpleName()); }

        @Override
        protected Class<?> findAggregateType(String aggregateTypeName) {
            searches.add(aggregateTypeName);
            return known.get(aggregateTypeName);
        }
    }

    private static class OverridingRegistry extends EventRegistry {
        @Override
        public String aggregateAliasFor(Class<?> aggregateType) { return "overridden"; }

        @Override
        protected String aliasFor(Class<?> aggregateType) { throw new IllegalStateException(); }
    }
}
