package net.jasperfx.marten.compliance

import com.fasterxml.jackson.annotation.JsonCreator
import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.compliance.fixture.ComplianceAggregationConventionsFixture
import net.jasperfx.marten.compliance.fixture.ComplianceGuidFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.projections.ProjectionLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

// ---- Aggregation convention events and aggregates ----

class ConventionIncremented

class ConventionUnrelated

/** Marten's Bug_2528 `CounterWithCreate`: a static `create` for the first event, `apply` for the rest. */
data class ConventionCounterWithCreate(val id: UUID, val createCounter: Int, val applyCounter: Int) {
    @Suppress("UNUSED_PARAMETER")
    fun apply(event: ConventionIncremented, current: ConventionCounterWithCreate): ConventionCounterWithCreate =
        current.copy(applyCounter = current.applyCounter + 1)

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(event: ConventionIncremented, metadata: EventEnvelope<*>): ConventionCounterWithCreate =
            ConventionCounterWithCreate(metadata.streamId(), 1, 0)
    }
}

/**
 * Marten's Bug_2528 `CounterWithDefaultCtor`: no `create`, so every event goes through `apply`. The C# record's `Id`
 * is `init`-only and the store sets it all the same; a JVM store writes only a settable id member, so the id is a
 * `var` here.
 */
data class ConventionCounterWithDefaultCtor(
    var id: UUID = UUID(0L, 0L),
    val createCounter: Int = 0,
    val applyCounter: Int = 0,
) {
    @Suppress("UNUSED_PARAMETER")
    fun apply(event: ConventionIncremented, current: ConventionCounterWithDefaultCtor): ConventionCounterWithDefaultCtor =
        current.copy(applyCounter = current.applyCounter + 1)
}

/** Marten's Bug_2528 `CounterWithCreateAndDefaultCtor`: both, so `create` wins on the event it takes. */
data class ConventionCounterWithCreateAndDefaultCtor(val id: UUID, val createCounter: Int, val applyCounter: Int) {
    constructor() : this(UUID(0L, 0L), 0, 0)

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: ConventionIncremented, current: ConventionCounterWithCreateAndDefaultCtor): ConventionCounterWithCreateAndDefaultCtor =
        current.copy(applyCounter = current.applyCounter + 1)

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(event: ConventionIncremented, metadata: EventEnvelope<*>): ConventionCounterWithCreateAndDefaultCtor =
            ConventionCounterWithCreateAndDefaultCtor(metadata.streamId(), 1, 0)
    }
}

data class ConventionThingCreated(val id: UUID, val name: String)

data class ConventionTagAdded(val id: UUID, val tag: String)

data class ConventionThingDeleted(val id: UUID)

/**
 * Marten's `Bug_jasperfx_733` `TaggedThing`: the create handler is an event-shaped constructor, beside a
 * `shouldDelete`.
 */
class ConventionTaggedThing {
    constructor(event: ConventionThingCreated) {
        id = event.id
        name = event.name
    }

    // Deliberately private, as in the original: a skipped event constructor then shows up as a missing name and
    // missing tags, where a public no-argument constructor would paper over it.
    @JsonCreator
    private constructor()

    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var tags: MutableList<String> = ArrayList()

    fun apply(event: ConventionTagAdded) { tags.add(event.tag) }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(event: ConventionThingDeleted): Boolean = true
}

/** Marten's `aggregation_with_event_type_hierarchy` event interface. */
interface IConventionSomethingEvent {
    val somethingId: UUID
}

open class ConventionSomethingEvent : IConventionSomethingEvent {
    override var somethingId: UUID = UUID(0L, 0L)
}

class ConventionSomethingUnmappedEvent : IConventionSomethingEvent {
    override var somethingId: UUID = UUID(0L, 0L)
}

open class ConventionSomethingAdded : ConventionSomethingEvent()

class ConventionSomethingCreated : ConventionSomethingAdded()

open class ConventionSomethingUpdated : ConventionSomethingEvent() {
    var value: String = DefaultValue

    companion object {
        const val DefaultValue = "updated"
    }
}

class ConventionSomethingManuallySynched : ConventionSomethingUpdated() {
    init { value = DefaultValue }

    companion object {
        const val DefaultValue = "manual-sync"
    }
}

class ConventionSomethingAutoSynched : ConventionSomethingUpdated() {
    init { value = DefaultValue }

    companion object {
        const val DefaultValue = "auto-sync"
    }
}

/** Marten's `aggregation_with_event_type_hierarchy.Something`. */
data class ConventionSomething(
    val id: UUID,
    var addedCount: Int = 0,
    var interfaceCount: Int = 0,
    var value: String? = null,
) {
    @Suppress("UNUSED_PARAMETER")
    fun apply(event: IConventionSomethingEvent): ConventionSomething = copy(interfaceCount = interfaceCount + 1)

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: ConventionSomethingEvent): ConventionSomething = this

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: ConventionSomethingAdded): ConventionSomething = copy(addedCount = addedCount + 1)

    fun apply(event: ConventionSomethingAutoSynched): ConventionSomething = copy(value = event.value)

    fun apply(event: ConventionSomethingManuallySynched): ConventionSomething = copy(value = event.value)

    fun apply(event: ConventionSomethingUpdated): ConventionSomething = copy(value = event.value)

    companion object {
        @JvmStatic
        fun create(event: ConventionSomethingCreated): ConventionSomething = ConventionSomething(event.somethingId)
    }
}

class ConventionLedgerStarted

class ConventionLedgerTicked

/** Marten's `setting_version_number_on_aggregate.MyAggregate`: a `version` member the store stamps. */
class ConventionVersioned {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var ticks: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: ConventionLedgerTicked) { ticks++ }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: ConventionLedgerStarted): ConventionVersioned = ConventionVersioned()
    }
}

data class ConventionQuestStarted(val name: String)

data class ConventionMembersJoined(val members: List<String>)

class ConventionRandomNotUsed

/** Marten's `QuestParty` as `using_event_filtering_within_inline_aggregations` uses it. */
class ConventionQuestParty {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var members: MutableList<String> = ArrayList()

    fun apply(e: ConventionQuestStarted) { name = e.name }

    fun apply(e: ConventionMembersJoined) { members.addAll(e.members) }
}

/** C#'s `addEventTypes`: the event types of the suite, registered by both of its configurations. */
val conventionEventTypes: List<Class<*>> = listOf(
    ConventionIncremented::class.java,
    ConventionUnrelated::class.java,
    ConventionThingCreated::class.java,
    ConventionTagAdded::class.java,
    ConventionThingDeleted::class.java,
    ConventionSomethingEvent::class.java,
    ConventionSomethingUnmappedEvent::class.java,
    ConventionSomethingAdded::class.java,
    ConventionSomethingCreated::class.java,
    ConventionSomethingUpdated::class.java,
    ConventionSomethingManuallySynched::class.java,
    ConventionSomethingAutoSynched::class.java,
    ConventionLedgerStarted::class.java,
    ConventionLedgerTicked::class.java,
    ConventionQuestStarted::class.java,
    ConventionMembersJoined::class.java,
    ConventionRandomNotUsed::class.java,
)

/**
 * The conventions a self-aggregating type is folded by (jasperfx#1472): `create` versus `apply` versus a default
 * constructor, an event-shaped constructor beside `shouldDelete`, `apply` on a base event type or an interface, the
 * stamped `version` member, and events the aggregate does not handle, each the same whether the aggregate is folded
 * live or persisted inline. JasperFx.Events.ComplianceTests' `Suites/AggregationConventionCompliance.cs` at JasperFx
 * 3.35.0.
 *
 * Ported there from Marten's `Bug_2528_projections_should_handle_each_event_once` and its async twin
 * `Bug_2666_create_or_apply_but_not_both_should_apply`, `Bug_jasperfx_733_event_constructor_create_with_should_delete`,
 * `aggregation_with_event_type_hierarchy`, `setting_version_number_on_aggregate` and
 * `using_event_filtering_within_inline_aggregations`. Marten ran most of these for one lifecycle; here every fact is
 * a theory over the lifecycles, because each lifecycle is a separate fold path in every store.
 *
 * Every type here folds itself, so the shapes are pinned through what the KSP processor generates for them. The
 * C# live configuration only names a schema and registers the event types, so the Live rows run on the default
 * Guid store, where none of the aggregates is registered; the Inline rows run on
 * [ComplianceAggregationConventionsFixture], in the schema `compliance_aggregation_conventions`, where each is an
 * inline snapshot. The Async rows wait for the daemon.
 */
class AggregationConventionCompliance : EventStoreComplianceSuite<ComplianceGuidFixture>(ComplianceGuidFixture::class.java) {
    private fun use(lifecycle: ProjectionLifecycle, inlineConfiguration: ComplianceAggregationConventionsFixture) {
        if (lifecycle == ProjectionLifecycle.INLINE) use(inlineConfiguration)
    }

    private fun append(vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.append(streamId, *events)
            session.saveChanges()
        }
        return streamId
    }

    private fun appendTo(streamId: UUID, vararg events: Any) {
        openSession().use { session ->
            session.events.append(streamId, *events)
            session.saveChanges()
        }
    }

    private fun start(aggregateType: Class<*>, streamId: UUID, vararg events: Any) {
        openSession().use { session ->
            session.events.startStream(aggregateType, streamId, *events)
            session.saveChanges()
        }
    }

    /** The aggregate as this lifecycle produces it: folded on read, or loaded as persisted inline. */
    private fun <T : Any> aggregate(type: Class<T>, lifecycle: ProjectionLifecycle, streamId: UUID): T? =
        openSession().use { session ->
            if (lifecycle == ProjectionLifecycle.LIVE) session.events.aggregateStream(type, streamId) else session.load(type, streamId)
        }

    // Marten: Bug_2528_projections_should_handle_each_event_once.projection_with_create_method_should_use_create_not_apply
    //   and Bug_2666_create_or_apply_but_not_both_should_apply (async) of the same name
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun create_handles_the_first_event_and_apply_only_the_rest(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)
        val streamId = append(ConventionIncremented(), ConventionIncremented(), ConventionIncremented())

        val aggregate = shouldNotBeNull(aggregate(ConventionCounterWithCreate::class.java, lifecycle, streamId))

        assertEquals(streamId, aggregate.id)
        assertEquals(1, aggregate.createCounter)
        assertEquals(2, aggregate.applyCounter)
    }

    // Marten: Bug_2528 / Bug_2666 .projection_with_default_ctor_should_use_apply
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun without_create_the_default_constructor_starts_and_apply_handles_every_event(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)
        val streamId = append(ConventionIncremented(), ConventionIncremented(), ConventionIncremented())

        val aggregate = shouldNotBeNull(aggregate(ConventionCounterWithDefaultCtor::class.java, lifecycle, streamId))

        assertEquals(streamId, aggregate.id)
        assertEquals(0, aggregate.createCounter)
        assertEquals(3, aggregate.applyCounter)
    }

    // Marten: Bug_2528 / Bug_2666 .projection_with_create_and_ctor_should_use_create_on_event_match
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun create_wins_over_the_default_constructor_on_its_own_event(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)
        val streamId = append(ConventionIncremented(), ConventionIncremented(), ConventionIncremented())

        val aggregate = shouldNotBeNull(aggregate(ConventionCounterWithCreateAndDefaultCtor::class.java, lifecycle, streamId))

        assertEquals(streamId, aggregate.id)
        assertEquals(1, aggregate.createCounter)
        assertEquals(2, aggregate.applyCounter)
    }

    // Marten: Bug_2528 / Bug_2666 .projection_with_create_and_ctor_should_use_default_ctor_on_no_event_match
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_unhandled_first_event_leaves_create_for_the_event_it_takes(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)
        val streamId = append(ConventionUnrelated(), ConventionIncremented(), ConventionIncremented(), ConventionIncremented())

        val aggregate = shouldNotBeNull(aggregate(ConventionCounterWithCreateAndDefaultCtor::class.java, lifecycle, streamId))

        assertEquals(streamId, aggregate.id)
        assertEquals(1, aggregate.createCounter)
        assertEquals(2, aggregate.applyCounter)
    }

    // Marten: Bug_jasperfx_733_event_constructor_create_with_should_delete
    //   .inline_constructor_create_runs_when_should_delete_is_present,
    //   .async_constructor_create_runs_when_should_delete_is_present and .live_aggregation_uses_the_event_constructor
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_event_constructor_creates_the_aggregate_beside_should_delete(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val streamId = UUID.randomUUID()
        start(
            ConventionTaggedThing::class.java, streamId,
            ConventionThingCreated(streamId, "widget"), ConventionTagAdded(streamId, "red"), ConventionTagAdded(streamId, "large"),
        )

        val thing = shouldNotBeNull(aggregate(ConventionTaggedThing::class.java, lifecycle, streamId))

        // Before jasperfx#733 the constructor never ran, so nothing assigned the name and the tags' initializer
        // never executed either.
        assertEquals("widget", thing.name)
        assertEquals(listOf("red", "large"), thing.tags)
    }

    // Marten: Bug_jasperfx_733_event_constructor_create_with_should_delete.should_delete_still_deletes_the_snapshot
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun should_delete_still_deletes_beside_an_event_constructor(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val streamId = UUID.randomUUID()
        start(ConventionTaggedThing::class.java, streamId, ConventionThingCreated(streamId, "widget"), ConventionTagAdded(streamId, "red"))

        shouldNotBeNull(aggregate(ConventionTaggedThing::class.java, lifecycle, streamId))

        appendTo(streamId, ConventionThingDeleted(streamId))

        assertNull(aggregate(ConventionTaggedThing::class.java, lifecycle, streamId))
    }

    // Marten: aggregation_with_event_type_hierarchy.inline_snapshot_can_project_with_base_types
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun apply_methods_resolve_events_through_their_base_types(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val id = UUID.randomUUID()
        start(
            ConventionSomething::class.java, id,
            ConventionSomethingCreated().also { it.somethingId = id },
            ConventionSomethingAdded().also { it.somethingId = id },
            ConventionSomethingUpdated().also { it.somethingId = id },
        )

        var something = shouldNotBeNull(aggregate(ConventionSomething::class.java, lifecycle, id))
        assertEquals(id, something.id)
        assertEquals(ConventionSomethingUpdated.DefaultValue, something.value)
        assertEquals(1, something.addedCount)

        appendTo(id, ConventionSomethingManuallySynched().also { it.somethingId = id })
        something = shouldNotBeNull(aggregate(ConventionSomething::class.java, lifecycle, id))
        assertEquals(ConventionSomethingManuallySynched.DefaultValue, something.value)

        appendTo(id, ConventionSomethingAutoSynched().also { it.somethingId = id })
        something = shouldNotBeNull(aggregate(ConventionSomething::class.java, lifecycle, id))
        assertEquals(ConventionSomethingAutoSynched.DefaultValue, something.value)
    }

    // Marten: aggregation_with_event_type_hierarchy.inline_snapshot_can_project_with_interface
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_apply_on_an_interface_handles_events_no_closer_apply_takes(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val id = UUID.randomUUID()
        start(
            ConventionSomething::class.java, id,
            ConventionSomethingCreated().also { it.somethingId = id },
            ConventionSomethingUpdated().also { it.somethingId = id },
            ConventionSomethingEvent().also { it.somethingId = id },
            ConventionSomethingUnmappedEvent().also { it.somethingId = id },
        )

        val something = shouldNotBeNull(aggregate(ConventionSomething::class.java, lifecycle, id))

        assertEquals(id, something.id)
        assertEquals(ConventionSomethingUpdated.DefaultValue, something.value)
        assertEquals(0, something.addedCount)
        assertEquals(1, something.interfaceCount)
    }

    // Marten: setting_version_number_on_aggregate.set_on_live_aggregation, set_on_inline_single_stream_aggregation and
    //   set_on_async_single_stream_aggregation
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun the_version_member_is_stamped_with_the_stream_version(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val streamId = UUID.randomUUID()
        start(ConventionVersioned::class.java, streamId, ConventionLedgerStarted(), ConventionLedgerTicked(), ConventionLedgerTicked())

        val aggregate = shouldNotBeNull(aggregate(ConventionVersioned::class.java, lifecycle, streamId))
        assertEquals(3, aggregate.version)
        assertEquals(2, aggregate.ticks)
    }

    // Marten: using_event_filtering_within_inline_aggregations.completely_ignore_event_that_does_not_apply_with_conventional_apply
    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun events_the_aggregate_does_not_handle_are_ignored_wherever_they_fall(
        lifecycle: ProjectionLifecycle,
        inlineConfiguration: ComplianceAggregationConventionsFixture,
    ) {
        use(lifecycle, inlineConfiguration)

        val trailing = UUID.randomUUID()
        val leading = UUID.randomUUID()
        start(
            ConventionQuestParty::class.java, trailing,
            ConventionQuestStarted("Destroy the Ring"), ConventionMembersJoined(listOf("Frodo", "Sam")), ConventionRandomNotUsed(),
        )
        start(
            ConventionQuestParty::class.java, leading,
            ConventionRandomNotUsed(), ConventionQuestStarted("Destroy the Ring"), ConventionMembersJoined(listOf("Frodo", "Sam")),
        )

        val first = shouldNotBeNull(aggregate(ConventionQuestParty::class.java, lifecycle, trailing))
        assertEquals(listOf("Frodo", "Sam"), first.members)

        val second = shouldNotBeNull(aggregate(ConventionQuestParty::class.java, lifecycle, leading))
        assertEquals(listOf("Frodo", "Sam"), second.members)
    }
}
