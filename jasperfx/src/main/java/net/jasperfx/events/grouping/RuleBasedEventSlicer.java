package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.projections.IdentityAccess;
import net.jasperfx.projections.ProjectionSession;

/**
 * The slicer a multi-stream projection builds from its grouping rules: fan-out over the page, the rules that
 * read the identity off the event, the rules that look it up, and fan-out within each slice. JasperFx's
 * {@code EventSlicer<TDoc, TId>} and {@code EventSlicer<TDoc, TId, TQuerySession>} as one.
 *
 * <p>.NET reads the event type from a type argument and tells a rule over the event's data from a rule over the
 * event by what that type is. Here the class is the first argument, and a rule over the event has a name of its
 * own ({@link #identityFromEvent}, {@link #identitiesFromEvent}, {@link #fanOutEvent}).
 */
public final class RuleBasedEventSlicer<S, ID> implements TypedEventSlicer<S, ID> {
    private final Class<ID> identityType;
    private final List<FanOutRule> afterGroupingFanoutRules = new ArrayList<>();
    private final List<FanOutRule> beforeGroupingFanoutRules = new ArrayList<>();
    private final List<BiConsumer<List<EventEnvelope<?>>, EventGrouping<ID>>> groupers = new ArrayList<>();
    private final List<AggregateGrouper<ID>> lookupGroupers = new ArrayList<>();
    private final IdentityRuleLog rules = new IdentityRuleLog();

    public RuleBasedEventSlicer(Class<ID> identityType) {
        this.identityType = Objects.requireNonNull(identityType, "identityType");
    }

    /** How one identity's events are found, by the rules given so far. */
    public IdentityAccess identityAccess() { return rules.classify(); }

    @Override
    public void slice(ProjectionSession session, List<EventEnvelope<?>> events, SliceGroup<S, ID> grouping) {
        for (var rule : beforeGroupingFanoutRules) events = rule.apply(events);

        for (var grouper : groupers) grouper.accept(events, grouping);

        for (var grouper : lookupGroupers) grouper.group(session, events, grouping);

        for (var slice : grouping.slices()) slice.applyFanOutRules(afterGroupingFanoutRules);
    }

    public boolean hasAnyRules() { return !groupers.isEmpty() || !lookupGroupers.isEmpty(); }

    /** The record of the rules, for the projection's identity access. */
    public IdentityRuleLog rules() { return rules; }

    public boolean hasLookupGrouping() { return !lookupGroupers.isEmpty(); }

    public boolean hasBeforeGroupingFanOut() { return !beforeGroupingFanoutRules.isEmpty(); }

    /**
     * Applies the fan-out that runs after grouping to a slice built elsewhere: a slice index replayed as
     * recorded gives the identity its events directly.
     */
    public void applyAfterGroupingFanOut(EventSlice<S, ID> slice) {
        if (!afterGroupingFanoutRules.isEmpty()) slice.applyFanOutRules(afterGroupingFanoutRules);
    }

    /** The event types the fan-out rules read, which the projection's filter must let through. */
    public List<Class<?>> determineEventTypes() {
        var types = new ArrayList<Class<?>>();
        for (var rule : beforeGroupingFanoutRules) types.add(rule.originatingType());
        for (var rule : afterGroupingFanoutRules) types.add(rule.originatingType());
        return types;
    }

    /** An event whose data is of the type goes to the identity its data gives. */
    public <E> RuleBasedEventSlicer<S, ID> identity(Class<E> eventType, Function<? super E, ? extends ID> identity) {
        Objects.requireNonNull(identity, "identity");
        groupers.add((events, grouping) -> grouping.addEvents(eventType, identity, events));
        rules.function("identity(" + IdentityRuleLog.shortName(eventType) + ".class, ...)");
        return this;
    }

    /** An event whose data is of the type goes to the identity the event gives, its metadata included. */
    public <E> RuleBasedEventSlicer<S, ID> identityFromEvent(Class<E> eventType, Function<? super EventEnvelope<E>, ? extends ID> identity) {
        Objects.requireNonNull(identity, "identity");
        groupers.add((events, grouping) -> grouping.addEventsByEnvelope(eventType, identity, events));
        rules.function("identityFromEvent(" + IdentityRuleLog.shortName(eventType) + ".class, ...)");
        return this;
    }

    /** An event whose data is of the type goes to each identity its data gives. */
    public <E> RuleBasedEventSlicer<S, ID> identities(Class<E> eventType, Function<? super E, ? extends Iterable<? extends ID>> identities) {
        Objects.requireNonNull(identities, "identities");
        groupers.add((events, grouping) -> grouping.addEventsToMany(eventType, identities, events));
        rules.function("identities(" + IdentityRuleLog.shortName(eventType) + ".class, ...)");
        return this;
    }

    /** An event whose data is of the type goes to each identity the event gives. */
    public <E> RuleBasedEventSlicer<S, ID> identitiesFromEvent(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends ID>> identities) {
        Objects.requireNonNull(identities, "identities");
        groupers.add((events, grouping) -> grouping.addEventsToManyByEnvelope(eventType, identities, events));
        rules.function("identitiesFromEvent(" + IdentityRuleLog.shortName(eventType) + ".class, ...)");
        return this;
    }

    /** An event whose data is of the type goes to the identity its stream's id or key gives. */
    public RuleBasedEventSlicer<S, ID> identityFromStream(Class<?> eventType) {
        groupers.add(IdentityRules.fromStream(eventType, identityType));
        rules.stream(eventType);
        return this;
    }

    /** An event goes to the identity of every stored tag of the type it carries. */
    public RuleBasedEventSlicer<S, ID> identityFromTag(Class<?> tagType) {
        groupers.add(IdentityRules.fromTag(tagType, identityType));
        rules.tag(tagType);
        return this;
    }

    /** A rule of the application's own, run after the rules above with the session of the events' tenant. */
    public RuleBasedEventSlicer<S, ID> customGrouping(AggregateGrouper<ID> grouper) {
        Objects.requireNonNull(grouper, "grouper");
        lookupGroupers.add(grouper);
        var type = grouper.getClass();
        // a lambda has no name worth showing
        rules.customGrouping(type.isHidden() || type.isSynthetic() || type.isAnonymousClass()
            ? IdentityRuleLog.CUSTOM_GROUPING
            : IdentityRuleLog.CUSTOM_GROUPING + " (" + IdentityRuleLog.shortName(type) + ")");
        return this;
    }

    /** Fans out the events whose data is of the type, within each slice. */
    public <E, CHILD> RuleBasedEventSlicer<S, ID> fanOut(Class<E> eventType, Function<? super E, ? extends Iterable<? extends CHILD>> fanOut) {
        return fanOut(eventType, fanOut, FanoutMode.AFTER_GROUPING);
    }

    public <E, CHILD> RuleBasedEventSlicer<S, ID> fanOut(
        Class<E> eventType, Function<? super E, ? extends Iterable<? extends CHILD>> fanOut, FanoutMode mode) {
        return fanOut(FanOutOperator.ofData(eventType, fanOut).mode(mode));
    }

    /** Fans out by the event, its metadata included, within each slice. */
    public <E, CHILD> RuleBasedEventSlicer<S, ID> fanOutEvent(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends CHILD>> fanOut) {
        return fanOutEvent(eventType, fanOut, FanoutMode.AFTER_GROUPING);
    }

    public <E, CHILD> RuleBasedEventSlicer<S, ID> fanOutEvent(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends CHILD>> fanOut, FanoutMode mode) {
        return fanOut(FanOutOperator.ofEvent(eventType, fanOut).mode(mode));
    }

    /** Adds a fan-out rule, to run when its mode says. */
    public RuleBasedEventSlicer<S, ID> fanOut(FanOutRule rule) {
        switch (rule.mode()) {
            case AFTER_GROUPING -> afterGroupingFanoutRules.add(rule);
            case BEFORE_GROUPING -> beforeGroupingFanoutRules.add(rule);
        }
        return this;
    }
}
