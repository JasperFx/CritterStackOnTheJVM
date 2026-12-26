package net.jasperfx.events.grouping;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.CEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.LetterEvents.SimpleAggregate;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.IdentityAccessClass;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.TenantedProjectionSession;
import org.junit.jupiter.api.Test;

/**
 * JVM only: the slicers around a projection's rules. JasperFx tests them through Marten's daemon; here each is
 * shown on its own.
 */
class SlicerTests {
    private static Event<?> event(String tenantId, Object data) {
        return Event.of(data).tenantId(tenantId).streamId(UUID.randomUUID());
    }

    @SuppressWarnings("unchecked")
    private static <ID> SliceGroup<SimpleAggregate, ID> group(Object raw) {
        return (SliceGroup<SimpleAggregate, ID>) raw;
    }

    private record Session(String tenant) implements TenantedProjectionSession {
        @Override public <T> T load(Class<T> type, Object id) { return null; }
        @Override public ProjectionSession forTenant(String tenantId) { return new Session(tenantId); }
    }

    @Test
    void tenant_groups_keep_the_order_tenants_and_events_first_appear_in() {
        var a = event("red", new AEvent());
        var b = event("blue", new BEvent());
        var c = event("red", new CEvent());

        var groups = TenantGroup.byTenant(List.of(a, b, c));

        assertEquals(List.of("red", "blue"), groups.stream().map(TenantGroup::tenantId).toList());
        assertEquals(List.of(a, c), groups.get(0).events());
        assertEquals(List.of(b), groups.get(1).events());
    }

    @Test
    void by_stream_puts_each_event_in_the_slice_of_its_stream() {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var events = new ArrayList<EventEnvelope<?>>(List.of(
                Event.of(new AEvent()).streamId(first), Event.of(new BEvent()).streamId(second), Event.of(new CEvent()).streamId(first)));

        var group = new SliceGroup<SimpleAggregate, UUID>();
        new ByStream<SimpleAggregate, UUID>(UUID.class).slice(null, events, group);

        assertEquals(2, group.findSlice(first).count());
        assertEquals(1, group.findSlice(second).count());

        var byKey = new SliceGroup<SimpleAggregate, String>();
        new ByStream<SimpleAggregate, String>(String.class)
                .slice(null, new ArrayList<>(List.of(Event.of(new AEvent()).streamKey("one"))), byKey);
        assertEquals(1, byKey.findSlice("one").count());
    }

    @Test
    void the_tenanted_slicer_slices_each_tenants_events_with_that_tenants_session() {
        var tenantsSeen = new ArrayList<String>();
        TypedEventSlicer<SimpleAggregate, String> inner = (session, events, grouping) -> {
            tenantsSeen.add(((Session) session).tenant());
            grouping.addEvents("all", events);
        };

        var slicer = new TenantedEventSlicer<>(new Session("none"), inner);
        var groups = slicer.slice(new ArrayList<>(List.of(event("red", new AEvent()), event("blue", new BEvent()), event("red", new CEvent()))));

        assertEquals(2, groups.size());
        assertEquals("red", SlicerTests.<String>group(groups.get(0)).tenantId());
        assertEquals(2, SlicerTests.<String>group(groups.get(0)).findSlice("all").count());
        assertEquals("blue", SlicerTests.<String>group(groups.get(1)).tenantId());
        assertEquals(List.of("red", "blue"), tenantsSeen);
    }

    @Test
    void the_tenanted_slicer_can_treat_every_event_as_the_default_tenants() {
        TypedEventSlicer<SimpleAggregate, String> inner = (session, events, grouping) -> grouping.addEvents("all", events);
        var slicer = new TenantedEventSlicer<>(inner).forceSingleTenancy(true);
        assertTrue(slicer.forceSingleTenancy());

        var groups = slicer.slice(new ArrayList<>(List.of(event("red", new AEvent()), event("blue", new BEvent()))));

        assertEquals(1, groups.size());
        assertEquals(StorageConstants.DEFAULT_TENANT_ID, SlicerTests.<String>group(groups.get(0)).tenantId());
        assertEquals(2, SlicerTests.<String>group(groups.get(0)).findSlice("all").count());
    }

    @Test
    void the_across_tenant_slicer_puts_every_tenants_events_in_one_group() {
        TypedEventSlicer<SimpleAggregate, String> inner = (session, events, grouping) -> grouping.addEvents("all", events);

        var groups = new AcrossTenantSlicer<>(null, inner)
                .slice(new ArrayList<>(List.of(event("red", new AEvent()), event("blue", new BEvent()))));

        assertEquals(1, groups.size());
        assertEquals(StorageConstants.DEFAULT_TENANT_ID, SlicerTests.<String>group(groups.get(0)).tenantId());
        assertEquals(2, SlicerTests.<String>group(groups.get(0)).findSlice("all").count());
    }

    @Test
    void the_tenant_rollup_slicer_makes_the_tenant_the_identity() {
        var slicer = new TenantRollupSlicer<SimpleAggregate, String>(String.class);

        var groups = slicer.slice(new ArrayList<>(List.of(event("red", new AEvent()), event("blue", new BEvent()), event("red", new CEvent()))));

        var group = SlicerTests.<String>group(groups.get(0));
        assertEquals(StorageConstants.DEFAULT_TENANT_ID, group.tenantId());
        assertEquals(2, group.findSlice("red").count());
        assertEquals(1, group.findSlice("blue").count());

        var refused = assertThrows(IllegalArgumentException.class, () -> new TenantRollupSlicer<SimpleAggregate, UUID>(UUID.class));
        assertEquals("The tenant id rollup requires either an identifier of type string or a strong typed identifier that wraps a string",
                refused.getMessage());
    }

    @Test
    void slicing_a_range_keeps_the_groups_and_hands_on_the_upstream_caches() {
        TypedEventSlicer<SimpleAggregate, String> inner = (session, events, grouping) -> grouping.addEvents("all", events);
        var slicer = new TenantedEventSlicer<>(inner);

        var range = new EventRange(new ShardName("name"), 10)
                .events(new ArrayList<>(List.of(event("red", new AEvent()), event("blue", new BEvent()))));
        range.slice(slicer);

        assertSame(slicer, range.slicer());
        assertEquals(2, range.groups().size());
        assertEquals("red", SlicerTests.<String>group(range.groups().get(0)).tenantId());
    }

    @Test
    void the_nullo_slicer_hands_back_the_events_as_the_one_group() {
        var events = new ArrayList<EventEnvelope<?>>(List.of(event("red", new AEvent()), event("blue", new BEvent())));

        var groups = new NulloEventSlicer().slice(events);

        assertEquals(1, groups.size());
        assertSame(events, groups.get(0));
    }

    // ---- the rules

    @Test
    void a_slicer_with_no_rules_says_so() {
        var slicer = new RuleBasedEventSlicer<SimpleAggregate, String>(String.class);

        assertFalse(slicer.hasAnyRules());
        assertEquals(IdentityAccessClass.SCAN_ONLY, slicer.identityAccess().accessClass());
        assertEquals("The projection has no grouping rules this slicer can see.", slicer.identityAccess().reason());

        slicer.fanOut(AEvent.class, a -> List.of(new BEvent()));
        assertFalse(slicer.hasAnyRules(), "a fan-out groups nothing");
        assertEquals(List.of(AEvent.class), slicer.determineEventTypes());
    }

    @Test
    void custom_grouping_is_named_in_the_reason_when_it_has_a_name() {
        class ByColor implements AggregateGrouper<String> {
            @Override
            public void group(ProjectionSession session, List<EventEnvelope<?>> events, EventGrouping<String> grouping) {
                grouping.addEvents("all", events);
            }
        }

        var named = new RuleBasedEventSlicer<SimpleAggregate, String>(String.class).customGrouping(new ByColor());
        assertTrue(named.hasLookupGrouping());
        assertTrue(named.identityAccess().reason().startsWith("Custom grouping (SlicerTests.ByColor) can't be inverted"),
                named.identityAccess().reason());

        var lambda = new RuleBasedEventSlicer<SimpleAggregate, String>(String.class)
                .customGrouping((session, events, grouping) -> grouping.addEvents("all", events));
        assertTrue(lambda.identityAccess().reason().startsWith("Custom grouping can't be inverted"), lambda.identityAccess().reason());
    }

    @Test
    void stream_and_tag_rules_are_named_in_the_reason() {
        record OrderNumber(UUID value) {}

        var byStream = new RuleBasedEventSlicer<SimpleAggregate, UUID>(UUID.class)
                .identityFromStream(AEvent.class).identityFromStream(BEvent.class);
        assertEquals(IdentityAccessClass.STREAM, byStream.identityAccess().accessClass());
        assertEquals("Every grouping rule is declared by stream: identityFromStream(AEvent.class), identityFromStream(BEvent.class).",
                byStream.identityAccess().reason());

        var byTag = new RuleBasedEventSlicer<SimpleAggregate, UUID>(UUID.class)
                .identityFromStream(AEvent.class).identityFromTag(OrderNumber.class);
        assertEquals(IdentityAccessClass.TAG, byTag.identityAccess().accessClass());
        assertTrue(byTag.identityAccess().reason().startsWith("Every grouping rule is declared by stream or by tag: "));
        assertEquals(List.of(OrderNumber.class), byTag.rules().tagTypes());
        assertTrue(byTag.rules().hasStreamRules());
    }

    @Test
    void a_tag_rule_for_a_strong_typed_identity_takes_the_tag_itself() {
        record OrderNumber(UUID value) {}

        var slicer = new RuleBasedEventSlicer<SimpleAggregate, OrderNumber>(OrderNumber.class).identityFromTag(OrderNumber.class);
        var number = new OrderNumber(UUID.randomUUID());
        var tagged = Event.of(new AEvent()).withTag(number);

        var group = new SliceGroup<SimpleAggregate, OrderNumber>();
        slicer.slice(null, new ArrayList<>(List.of(tagged)), group);

        assertEquals(1, group.findSlice(number).count());
    }

    @Test
    void the_rules_by_event_see_the_metadata() {
        var slicer = new RuleBasedEventSlicer<SimpleAggregate, String>(String.class)
                .identityFromEvent(AEvent.class, e -> e.tenantId() + "/" + e.version())
                .identitiesFromEvent(BEvent.class, e -> List.of(e.tenantId(), "everyone"));

        var a = event("red", new AEvent()).version(3);
        var b = event("blue", new BEvent());
        var group = new SliceGroup<SimpleAggregate, String>();
        slicer.slice(null, new ArrayList<>(List.of(a, b)), group);

        assertEquals(List.of("red/3", "blue", "everyone"), group.slices().stream().map(s -> s.id()).toList());
    }
}
