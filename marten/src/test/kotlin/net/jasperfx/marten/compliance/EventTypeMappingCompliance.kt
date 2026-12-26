package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingAliasedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.events.aggregateStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.UUID

data class MappingCrateCounted(val crates: Int = 0)
data class MappingCrateLost(val crates: Int = 0)

/** The aggregate of the facts that move and rename an event type: it applies the types of the new build. */
class MappingCargoTally {
    var id: UUID = UUID(0L, 0L)
    var ship: String = ""
    var label: String = ""

    fun apply(e: TypeMappingV2.CargoManifested) { ship = e.ship }

    fun apply(e: TypeMappingV2.CargoRelabelled) { label = e.label }
}

/** The event types of the old build: C#'s namespace `TypeMappingV1`. */
class TypeMappingV1 {
    data class CargoManifested(val ship: String = "")

    data class CargoLabelled(val label: String = "")
}

/**
 * The event types of the new build: C#'s namespace `TypeMappingV2`. `CargoManifested` keeps its name and moves;
 * `CargoRelabelled` is a renamed event, mapped onto the name its events were stored under.
 */
class TypeMappingV2 {
    data class CargoManifested(val ship: String = "")

    data class CargoRelabelled(val label: String = "") {
        companion object {
            const val STORED_NAME = "cargo_labelled"
        }
    }
}

/**
 * The event type name, not the class, is what a store keeps and resolves on a read (jasperfx#1472):
 * JasperFx.Events.ComplianceTests' `Suites/EventTypeMappingCompliance.cs` at JasperFx 3.35.0.
 *
 * A "new build" of the application is a second store over the same schema, which has never seen what the first
 * one registered: here a store built from the fixture's options, which hold no event type (the first store
 * registered them at their first append).
 *
 * The old and the new build of the two facts that move and rename a type are two stores over the suite's schema,
 * each built from the fixture's options with the registrations of its C# configuration.
 */
class EventTypeMappingCompliance :
    EventStoreComplianceSuite<ComplianceEventTypeMappingFixture>(ComplianceEventTypeMappingFixture::class.java) {

    // Marten: no_prior_registration_of_the_event_types.can_fetch_async_with_guids
    @Test
    fun events_appended_without_registration_read_back_in_a_store_that_never_saw_them() {
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(streamId, MappingCrateCounted(3), MappingCrateLost(1))
            session.saveChanges()
        }

        val newBuild = resources.add(store.options.toBuilder().buildStore())
        assertFalse(newBuild.events.registry.isEventTypeRegistered(MappingCrateCounted::class.java), "the new build has seen no event type")

        val events = newBuild.querySession().use { query -> query.events.fetchStream(streamId) }

        assertEquals(2, events.size)
        assertEquals(MappingCrateCounted(3), events[0].data())
        assertEquals(MappingCrateLost(1), events[1].data())
    }

    // Marten: no_prior_registration_of_the_event_types.can_fetch_async_with_strings
    @Test
    fun string_keyed_events_appended_without_registration_read_back_in_a_store_that_never_saw_them(
        stringConfiguration: ComplianceEventTypeMappingStringFixture,
    ) {
        use(stringConfiguration)
        val key = "cargo-" + UUID.randomUUID().toString().replace("-", "")

        openSession().use { session ->
            session.events.startStream(key, MappingCrateCounted(3), MappingCrateLost(1))
            session.saveChanges()
        }

        val newBuild = resources.add(store.options.toBuilder().buildStore())
        assertFalse(newBuild.events.registry.isEventTypeRegistered(MappingCrateCounted::class.java), "the new build has seen no event type")

        val events = newBuild.querySession().use { query -> query.events.fetchStream(key) }

        assertEquals(2, events.size)
        assertEquals(MappingCrateCounted(3), events[0].data())
        assertEquals(MappingCrateLost(1), events[1].data())
    }

    private fun build(configure: (net.jasperfx.marten.EventStoreOptions.Builder) -> Unit): DocumentStore =
        resources.add(store.options.toBuilder().events { configure(it) }.buildStore())

    // Marten: SchemaChange/NamespaceChange.EventsNamespaceChange.HavingEvents_WithSchemaChange_AggregationShouldWork
    // (the half where only the namespace changed: "if type names won't change then the same type name will be
    // generated and we don't need additional config")
    @Test
    fun an_event_type_moved_to_another_namespace_reads_back_as_the_type_registered_under_its_name() {
        val oldNamespace = build { it.addEventType(TypeMappingV1.CargoManifested::class.java) }
        val streamId = UUID.randomUUID()
        oldNamespace.lightweightSession().use { session ->
            session.events.startStream(streamId, TypeMappingV1.CargoManifested("Endurance"))
            session.saveChanges()
        }

        val newNamespace = build { it.addEventType(TypeMappingV2.CargoManifested::class.java) }

        newNamespace.querySession().use { query ->
            val events = query.events.fetchStream(streamId)
            assertEquals(TypeMappingV2.CargoManifested("Endurance"), events.single().data())

            val tally = shouldNotBeNull(query.events.aggregateStream<MappingCargoTally>(streamId))
            assertEquals("Endurance", tally.ship)
        }
    }

    // Marten: SchemaChange/NamespaceChange.EventsNamespaceChange.HavingEvents_WithSchemaChange_AggregationShouldWork
    // (the renamed type: "When type name has changed we need to define custom mapping")
    @Test
    fun a_renamed_event_type_reads_back_through_an_alias_for_the_name_it_was_stored_under() {
        val beforeTheRename = build {
            it.addEventType(TypeMappingV1.CargoManifested::class.java)
            // Named explicitly rather than left to the name each store derives from the class, so the fact does
            // not pin a store's naming convention
            it.mapEventType(TypeMappingV1.CargoLabelled::class.java, TypeMappingV2.CargoRelabelled.STORED_NAME)
        }
        val streamId = UUID.randomUUID()
        beforeTheRename.lightweightSession().use { session ->
            session.events.startStream(streamId, TypeMappingV1.CargoManifested("Endurance"), TypeMappingV1.CargoLabelled("fragile"))
            session.saveChanges()
        }

        val afterTheRename = build {
            it.addEventType(TypeMappingV2.CargoManifested::class.java)
            it.mapEventType(TypeMappingV2.CargoRelabelled::class.java, TypeMappingV2.CargoRelabelled.STORED_NAME)
        }

        afterTheRename.querySession().use { query ->
            val events = query.events.fetchStream(streamId)
            assertEquals(TypeMappingV2.CargoRelabelled("fragile"), events[1].data())

            val tally = shouldNotBeNull(query.events.aggregateStream<MappingCargoTally>(streamId))
            assertEquals("Endurance", tally.ship)
            assertEquals("fragile", tally.label)
        }
    }

    // Marten: SchemaChange/NamespaceChange (EventMappingFor<T>().EventTypeName = ...): the name a mapped type is
    // stored and reported under is the alias, not the one derived from the class
    @Test
    fun an_aliased_event_type_is_stored_and_reported_under_its_alias(aliased: ComplianceEventTypeMappingAliasedFixture) {
        use(aliased)
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(streamId, TypeMappingV2.CargoRelabelled("fragile"))
            session.saveChanges()
        }

        assertEquals(TypeMappingV2.CargoRelabelled.STORED_NAME,
            store.events.registry.eventMappingFor(TypeMappingV2.CargoRelabelled::class.java).eventTypeName())

        val events = openSession().use { query -> query.events.fetchStream(streamId) }
        assertEquals(TypeMappingV2.CargoRelabelled.STORED_NAME, events.single().eventTypeName())
        assertEquals(TypeMappingV2.CargoRelabelled("fragile"), events.single().data())
    }
}
