package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingAliasedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventTypeMappingStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.UUID

data class MappingCrateCounted(val crates: Int = 0)
data class MappingCrateLost(val crates: Int = 0)

/** `TypeMappingV2.CargoRelabelled`: a renamed event, mapped onto the name its events were stored under. */
class TypeMappingV2 {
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
 * `an_event_type_moved_to_another_namespace_reads_back_as_the_type_registered_under_its_name` and
 * `a_renamed_event_type_reads_back_through_an_alias_for_the_name_it_was_stored_under` aggregate live and are the
 * aggregation node's.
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
