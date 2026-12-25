package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventNamingStyle
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** Marten's `MonsterSlayed`, `IssueAssigned`. */
class MonsterSlayed(var name: String = "")
class IssueAssigned(var issueId: UUID = UUID(0L, 0L), var userId: UUID = UUID(0L, 0L))

/** Marten's Bug_3880 events: two types of one simple name. */
class GroupEvents { data class Created(val name: String = "") }
class UserEvents { data class Created(val name: String = "") }

/** Marten's Bug_4178 events: two versions of one event, each nested under its version. */
class VersionedCustomerEvents {
    class V1 { data class CustomerCreated(val id: UUID = UUID(0L, 0L), val name: String = "") }
    class V2 { data class CustomerCreated(val id: UUID = UUID(0L, 0L), val name: String = "", val email: String = "") }
}

/** Marten's Bug_4680 events: two types mapped to one event type name. */
data class SharedNameVariantA(val label: String = "")
data class SharedNameVariantB(val label: String = "")

/**
 * Marten's Bug_1069 events. .NET keeps `Envelope<Created>` and `Envelope<Updated>` apart; the JVM erases the type
 * argument, so an event type that carries one is a class of its own that fixes it.
 */
open class Envelope<T>(var value: T? = null, var executingUserId: UUID = UUID(0L, 0L))
class EnvelopedCreated(var id: UUID = UUID(0L, 0L))
class EnvelopedUpdated(var updateValue: String = "")
class CreatedEnvelope : Envelope<EnvelopedCreated>()
class UpdatedEnvelope : Envelope<EnvelopedUpdated>()

/** Marten's Bug_2465 event: a member that is a JSON tree. */
class JsonTreeEvent(var data: JsonNode? = null)

/** A family of events registered by its sealed root. */
sealed interface ParcelEvent
data class ParcelSent(val to: String = "") : ParcelEvent
data class ParcelDelivered(val signedBy: String = "") : ParcelEvent
sealed class ParcelFault : ParcelEvent
data class ParcelLost(val where: String = "") : ParcelFault()
data class ParcelDamaged(val what: String = "") : ParcelFault()

/** A class renamed between two builds of an application. */
data class CargoLabelled(val label: String = "")
data class CargoRelabelled(val label: String = "")

/**
 * The event store's two optional indexes and the indexes a migration leaves alone (#43): Marten's
 * `opting_into_index_on_event_id`, `event_type_index_tests` and `ignoring_indexes_on_event_store_tables`.
 */
class EventIndexOptionTests : OneOffConfigurationsContext("events_index_options") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun modelled(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = StoreOptions.builder(NoDatabase).also(configure).buildStore()
    private fun DocumentStore.table(name: String): Table = storage.allObjects().filterIsInstance<Table>().first { it.identifier.name.value == name }

    // Marten: opting_into_index_on_event_id.opt_into_the_event
    @Test
    fun opt_into_the_event() {
        storeOptions { it.events { e -> e.enableUniqueIndexOnEventId(true) } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.ensureEventStorageExists()

        assertTrue(rows.indexNames("mt_events").contains("idx_mt_events_event_id"), rows.indexNames("mt_events").toString())
    }

    // Marten: EventGraphTests.enable_unique_index_on_event_id_is_false_by_default
    @Test
    fun enable_unique_index_on_event_id_is_false_by_default() {
        assertFalse(StoreOptions.builder(NoDatabase).build().events.enableUniqueIndexOnEventId)
        assertFalse(StoreOptions.builder(NoDatabase).build().events.enableEventTypeIndex)
    }

    // Marten: event_type_index_tests.event_type_index_is_created_when_enabled
    @Test
    fun event_type_index_is_created_when_enabled() {
        storeOptions { it.events { e -> e.enableEventTypeIndex(true).addEventType(AEvent::class.java) } }
        store.storage.ensureEventStorageExists()
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(listOf("idx_mt_events_event_type_seq_id"), rows.indexNames("mt_events").filter { it.contains("event_type") })
    }

    // Marten: event_type_index_tests.event_type_index_is_not_created_by_default
    @Test
    fun event_type_index_is_not_created_by_default() {
        storeOptions { it.events { e -> e.addEventType(AEvent::class.java) } }
        store.storage.ensureEventStorageExists()
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(emptyList<String>(), rows.indexNames("mt_events").filter { it.contains("event_type") })
    }

    /** What the unique index is for: with it two events of one id are refused, and nothing of the save is written. */
    @Test
    fun the_unique_index_refuses_a_second_event_of_one_id() {
        storeOptions { it.events { e -> e.enableUniqueIndexOnEventId(true) } }
        val eventId = UUID.randomUUID()
        session.events.startStream(UUID.randomUUID(), Event.of(QuestStarted("First")).id(eventId))
        session.saveChanges()

        val second = UUID.randomUUID()
        store.lightweightSession().use { other ->
            other.events.startStream(second, Event.of(QuestStarted("Second")).id(eventId))
            // weasel's CommandException over 23505, the twin of Marten's MartenCommandException (measured on both sides)
            val refused = assertThrows(CommandException::class.java) { other.saveChanges() }
            assertTrue(generateSequence<Throwable>(refused) { it.cause }.any { it.message.orEmpty().contains("idx_mt_events_event_id") }, refused.toString())
        }
        assertNull(rows.streamVersion(second))
        assertEquals(1L, rows.count("mt_events"))
    }

    /** Without the index the id is the application's to keep unique, as in Marten. */
    @Test
    fun without_the_unique_index_two_events_can_carry_one_id() {
        val eventId = UUID.randomUUID()
        session.events.startStream(UUID.randomUUID(), Event.of(QuestStarted("First")).id(eventId))
        session.events.startStream(UUID.randomUUID(), Event.of(QuestStarted("Second")).id(eventId))
        session.saveChanges()

        assertEquals(2L, rows.select("count(*)", "mt_events", "where id = ?", eventId)[0][0])
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignored_index_is_propagated_to_events_table
    @Test
    fun ignored_index_is_propagated_to_events_table() {
        assertTrue(modelled { it.events { e -> e.ignoreIndex("custom_idx") } }.table("mt_events").hasIgnoredIndex("custom_idx"))
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignored_index_is_propagated_to_streams_table
    @Test
    fun ignored_index_is_propagated_to_streams_table() {
        assertTrue(modelled { it.events { e -> e.ignoreIndex("custom_idx") } }.table("mt_streams").hasIgnoredIndex("custom_idx"))
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignored_index_is_propagated_to_event_progression_table
    @Test
    fun ignored_index_is_propagated_to_event_progression_table() {
        val store = modelled { it.events { e -> e.ignoreIndex("custom_idx") } }
        assertTrue(store.table("mt_event_progression").hasIgnoredIndex("custom_idx"))
        // and to the daemon's other tables Marten 10.7.0 hands the list to
        for (name in listOf("mt_event_projection_floors", "mt_event_range_marks", "mt_rebuild_plan", "mt_rebuild_queue", "mt_parked_identities")) {
            assertTrue(store.table(name).hasIgnoredIndex("custom_idx"), name)
        }
        assertFalse(modelled().table("mt_events").hasIgnoredIndex("custom_idx"))
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignore_index_through_configuration
    @Test
    fun ignore_index_through_configuration() {
        val store = modelled { it.events { e -> e.ignoreIndex("mt_events_headers_gin_idx") } }
        assertTrue(store.options.events.ignoredIndexes.contains("mt_events_headers_gin_idx"))
        assertEquals(store.options.events.ignoredIndexes, store.options.toBuilder().build().events.ignoredIndexes, "kept by a copy of the options")
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignore_index_is_idempotent
    @Test
    fun ignore_index_is_idempotent() {
        val events = StoreOptions.builder(NoDatabase).events { it.ignoreIndex("custom_idx").ignoreIndex("custom_idx") }.build().events
        assertEquals(1, events.ignoredIndexes.count { it == "custom_idx" })
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignore_index_returns_options_for_chaining
    @Test
    fun ignore_index_returns_options_for_chaining() {
        StoreOptions.builder(NoDatabase).events { e -> assertSame(e, e.ignoreIndex("custom_idx")) }
    }

    // Marten: ignoring_indexes_on_event_store_tables.ignore_index_rejects_blank_names
    @Test
    fun ignore_index_rejects_blank_names() {
        StoreOptions.builder(NoDatabase).events { e ->
            assertThrows(IllegalArgumentException::class.java) { e.ignoreIndex("") }
            assertThrows(IllegalArgumentException::class.java) { e.ignoreIndex("   ") }
        }
    }

    /** What ignoring is for: an index made outside the store stays through a migration, and the schema still matches. */
    @Test
    fun an_ignored_index_made_outside_the_store_survives_a_migration() {
        storeOptions { it.events { e -> e.ignoreIndex("mt_events_headers_outside_idx") } }
        store.storage.ensureEventStorageExists()
        rows.createIndex("mt_events_headers_outside_idx", "mt_events", "headers")

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        assertTrue(rows.indexNames("mt_events").contains("mt_events_headers_outside_idx"))

        // a store that does not ignore it takes it for an index to drop
        storeOptions(false) { }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertFalse(rows.indexNames("mt_events").contains("mt_events_headers_outside_idx"))
    }
}

/**
 * Event type names (#43): the naming styles, aliases given by hand, with a suffix and with a schema version, two
 * types of one name, families registered by a sealed root, and stores that never saw a type. Marten's
 * `EventGraphTests`, `EventMappingTests` and the event type bugs named on each test.
 */
class EventTypeMappingTests : OneOffConfigurationsContext("events_type_mapping") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun registryOf(configure: (net.jasperfx.marten.EventStoreOptions.Builder) -> Unit = {}) =
        StoreOptions.builder(NoDatabase).events { configure(it) }.buildStore().events.registry

    private fun storedTypes(streamId: Any): List<Any?> = rows.select("type", "mt_events", "where stream_id = ? order by version", streamId).map { it[0] }

    // Marten: EventMappingTests.event_name_for_event_type
    @Test
    fun event_name_for_event_type() {
        assertEquals("members_joined", registryOf().eventMappingFor(MembersJoined::class.java).eventTypeName())
    }

    // Marten: EventGraphTests.default_naming_style_is_classic
    @Test
    fun default_naming_style_is_classic() {
        assertEquals(EventNamingStyle.CLASSIC_TYPE_NAME, StoreOptions.builder(NoDatabase).build().events.namingStyle)
        assertEquals(EventNamingStyle.CLASSIC_TYPE_NAME, registryOf().namingStyle())
    }

    // Marten: EventGraphTests.override_the_naming_style_1
    @Test
    fun override_the_naming_style_1() {
        assertEquals("a_event", registryOf { it.namingStyle(EventNamingStyle.CLASSIC_TYPE_NAME) }.eventMappingFor(AEvent::class.java).eventTypeName())
    }

    // Marten: EventGraphTests.override_the_naming_style_2
    @Test
    fun override_the_naming_style_2() {
        val registry = registryOf { it.namingStyle(EventNamingStyle.SMARTER_TYPE_NAME) }
        assertEquals("user_events.created", registry.eventMappingFor(UserEvents.Created::class.java).eventTypeName())
    }

    // Marten: EventGraphTests.override_the_naming_style_3 (the full name is the JVM's: the class's canonical name)
    @Test
    fun override_the_naming_style_3() {
        val registry = registryOf { it.namingStyle(EventNamingStyle.FULL_TYPE_NAME) }
        assertEquals("net.jasperfx.marten.events.UserEvents.Created", registry.eventMappingFor(UserEvents.Created::class.java).eventTypeName())
    }

    /** The style is kept by a copy of the options, and a type given an alias by hand keeps it under every style. */
    @Test
    fun the_naming_style_survives_a_copy_and_never_renames_a_mapped_type() {
        val options = StoreOptions.builder(NoDatabase).events { it.namingStyle(EventNamingStyle.FULL_TYPE_NAME).mapEventType(AEvent::class.java, "kept") }.build()
        val copy = options.toBuilder().build()
        assertEquals(EventNamingStyle.FULL_TYPE_NAME, copy.events.namingStyle)
        assertEquals("kept", DocumentStore.forOptions(copy).events.registry.eventMappingFor(AEvent::class.java).eventTypeName())
    }

    /**
     * Marten names an event type where it is added: `EventGraph.AddEventType` builds the mapping, and the mapping's
     * constructor reads the naming style. A type added before the style is set keeps the earlier style's name, and
     * so it does here, whichever call registered it; a copy of the options keeps it too. The interop harness's
     * `event-names-smarter` shape measures the same on Marten.
     */
    @Test
    fun a_type_registered_before_the_naming_style_is_set_keeps_the_style_of_its_own_call() {
        val options = StoreOptions.builder(NoDatabase).events {
            it.addEventType(GroupEvents.Created::class.java)
                .namingStyle(EventNamingStyle.SMARTER_TYPE_NAME)
                .addEventType(UserEvents.Created::class.java)
                .addEventType(GroupEvents.Created::class.java)
        }.build()

        for (built in listOf(options, options.toBuilder().build())) {
            val registry = DocumentStore.forOptions(built).events.registry
            assertEquals("created", registry.eventMappingFor(GroupEvents.Created::class.java).eventTypeName())
            assertEquals("user_events.created", registry.eventMappingFor(UserEvents.Created::class.java).eventTypeName())
            // a type first seen later is named by the style the store was built with
            assertEquals("v1.customer_created", registry.eventMappingFor(VersionedCustomerEvents.V1.CustomerCreated::class.java).eventTypeName())
            assertEquals(EventNamingStyle.SMARTER_TYPE_NAME, registry.namingStyle())
        }
    }

    // Marten: EventGraphTests.build_event
    @Test
    fun build_event() {
        val store = StoreOptions.builder(NoDatabase).buildStore()
        val slayed = MonsterSlayed("The Gorgon")
        val event = store.lightweightSession().use { it.events.buildEvent(slayed) }

        assertSame(slayed, event.data())
        val mapping = store.events.registry.eventMappingFor(MonsterSlayed::class.java)
        assertEquals(mapping.eventTypeName(), event.eventTypeName())
        assertEquals(mapping.javaTypeName(), event.javaTypeName())
    }

    // Marten: EventGraphTests.add_event_directly
    @Test
    fun add_event_directly() {
        val store = StoreOptions.builder(NoDatabase).buildStore()
        val event = Event.of(AEvent())
        assertSame(event, store.lightweightSession().use { it.events.buildEvent(event) })
        assertNotNull(event.eventTypeName())
    }

    /** `buildEvent` is held to what an append takes: a scalar or a collection is no event. */
    @Test
    fun build_event_refuses_what_an_append_refuses() {
        val store = StoreOptions.builder(NoDatabase).buildStore()
        store.lightweightSession().use { session ->
            assertThrows(IllegalArgumentException::class.java) { session.events.buildEvent(5) }
            assertThrows(IllegalArgumentException::class.java) { session.events.buildEvent("text") }
            assertThrows(IllegalArgumentException::class.java) { session.events.buildEvent(listOf(AEvent())) }
        }
    }

    // Marten: EventGraphTests.register_event_types_and_retrieve
    @Test
    fun register_event_types_and_retrieve() {
        val registry = registryOf { it.addEventType(IssueAssigned::class.java).addEventType(IssueCreated::class.java).addEventType(MembersJoined::class.java).addEventType(MembersDeparted::class.java) }
        assertSame(registry.eventMappingFor(IssueAssigned::class.java), registry.eventMappingFor(IssueAssigned::class.java))
    }

    // Marten: EventGraphTests.find_event_by_event_type_name
    @Test
    fun find_event_by_event_type_name() {
        val registry = registryOf { it.addEventTypes(listOf(IssueAssigned::class.java, IssueCreated::class.java, MembersJoined::class.java, MembersDeparted::class.java)) }
        assertEquals(MembersJoined::class.java, registry.eventMappingForAlias("members_joined")!!.eventType())
        assertEquals(IssueCreated::class.java, registry.eventMappingForAlias("issue_created")!!.eventType())
    }

    // Marten: EventGraphTests.generic_add_event_type_registers_the_same_mapping_as_the_type_overload
    @Test
    fun add_event_type_registers_the_type() {
        val registry = registryOf { it.addEventType(AEvent::class.java) }
        assertTrue(registry.isEventTypeRegistered(AEvent::class.java))
        assertFalse(registry.isEventTypeRegistered(BEvent::class.java), "and nothing is scanned")
    }

    // Marten: Bug_3880_able_to_use_different_event_types_with_same_name.append_and_load
    @ParameterizedTest
    @EnumSource(EventNamingStyle::class, names = ["SMARTER_TYPE_NAME", "FULL_TYPE_NAME"])
    fun append_and_load(namingStyle: EventNamingStyle) {
        storeOptions { it.events { e -> e.namingStyle(namingStyle) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, GroupEvents.Created("foo"), UserEvents.Created("bar"))
        session.saveChanges()

        val events = session.events.fetchStream(streamId)
        assertEquals(GroupEvents.Created("foo"), events[0].data())
        assertEquals(UserEvents.Created("bar"), events[1].data())
        val expected = if (namingStyle == EventNamingStyle.SMARTER_TYPE_NAME) listOf("group_events.created", "user_events.created")
        else listOf("net.jasperfx.marten.events.GroupEvents.Created", "net.jasperfx.marten.events.UserEvents.Created")
        assertEquals(expected, storedTypes(streamId))
    }

    // Marten: Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload
    // .classic_naming_raw_event_types_round_trip_correctly
    @Test
    fun classic_naming_raw_event_types_round_trip_correctly() {
        storeOptions { it.events { e -> e.namingStyle(EventNamingStyle.CLASSIC_TYPE_NAME) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(
            streamId,
            VersionedCustomerEvents.V1.CustomerCreated(streamId, "Alice"),
            VersionedCustomerEvents.V2.CustomerCreated(streamId, "Bob", "bob@example.com"),
        )
        session.saveChanges()

        assertEquals(listOf<Any?>("customer_created", "customer_created"), storedTypes(streamId), "the classic name is the simple name: both carry it")
        val events = store.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(2, events.size)
        assertEquals(VersionedCustomerEvents.V1.CustomerCreated(streamId, "Alice"), events[0].data(), "the first event is read as V1.CustomerCreated")
        assertEquals(VersionedCustomerEvents.V2.CustomerCreated(streamId, "Bob", "bob@example.com"), events[1].data(), "the second as V2.CustomerCreated")
    }

    // Marten: Bug_4680_upcaster_shadowed_by_typed_append.alt_mapping_swap_still_works_when_no_upcaster_registered
    @Test
    fun alt_mapping_swap_still_works_when_no_upcaster_registered() {
        storeOptions {
            it.events { e -> e.mapEventType(SharedNameVariantA::class.java, "shared_event_name").mapEventType(SharedNameVariantB::class.java, "shared_event_name") }
        }
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { write ->
            write.events.startStream(streamId, SharedNameVariantB("b-shape"))
            write.saveChanges()
        }

        val events = store.lightweightSession().use { it.events.fetchStream(streamId) }
        assertEquals(1, events.size)
        // The stored class name picks SharedNameVariantB although SharedNameVariantA claims the name too
        assertEquals(SharedNameVariantB("b-shape"), events[0].data())
        assertEquals(listOf<Any?>("shared_event_name"), storedTypes(streamId))
    }

    /** Marten's comment on the test above: with no stored class name, the type that took the name first reads the row. */
    @Test
    fun a_row_with_no_stored_class_is_read_as_the_first_type_of_its_name() {
        storeOptions {
            it.events { e -> e.mapEventType(SharedNameVariantA::class.java, "shared_event_name").mapEventType(SharedNameVariantB::class.java, "shared_event_name") }
        }
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, SharedNameVariantB("b-shape"))
        session.saveChanges()
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = null", "where stream_id = ?", streamId))

        assertEquals(SharedNameVariantA("b-shape"), store.querySession().use { it.events.fetchStream(streamId) }.single().data())

        // and a stored class the store has not registered changes nothing: a .NET name is one
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = 'Some.Other.Shape, SomeAssembly'", "where stream_id = ?", streamId))
        assertEquals(SharedNameVariantA("b-shape"), store.querySession().use { it.events.fetchStream(streamId) }.single().data())
    }

    // Marten: Bug_1069_using_generic_event_types_because_why_not.try_to_save_then_load_events
    @Test
    fun try_to_save_then_load_events() {
        val streamId = UUID.randomUUID()
        val created = CreatedEnvelope().also { it.value = EnvelopedCreated(UUID.randomUUID()) }
        val updated = UpdatedEnvelope().also { it.value = EnvelopedUpdated("something") }
        store.lightweightSession().use { s ->
            s.events.startStream(streamId, created, updated)
            s.saveChanges()
        }

        val events = store.lightweightSession().use { it.events.fetchStream(streamId) }
        assertEquals(listOf<Class<*>>(CreatedEnvelope::class.java, UpdatedEnvelope::class.java), events.map { it.data().javaClass })
        assertEquals(created.value!!.id, (events[0].data() as CreatedEnvelope).value!!.id, "the value is read as the type the class fixes")
        assertEquals("something", (events[1].data() as UpdatedEnvelope).value!!.updateValue)
    }

    // Marten: Bug_1069_using_generic_event_types_because_why_not.try_to_save_then_load_events_across_stores
    @Test
    fun try_to_save_then_load_events_across_stores() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { s ->
            s.events.startStream(streamId, CreatedEnvelope().also { it.value = EnvelopedCreated(UUID.randomUUID()) }, UpdatedEnvelope().also { it.value = EnvelopedUpdated("something") })
            s.saveChanges()
        }

        val store2 = separateStore { it.autoCreate(AutoCreate.ALL) }
        val events = store2.lightweightSession().use { it.events.fetchStream(streamId) }
        assertEquals(listOf<Class<*>>(CreatedEnvelope::class.java, UpdatedEnvelope::class.java), events.map { it.data().javaClass })
    }

    /**
     * Where the JVM cannot follow Marten's Bug_1069: an event of a generic class, handed over as it is, carries no
     * type argument. It is stored under the class's own name and its value is read back as plain JSON.
     */
    @Test
    fun an_event_of_a_generic_class_itself_loses_its_type_argument() {
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, Envelope(EnvelopedUpdated("something")))
        session.saveChanges()

        assertEquals(listOf<Any?>("envelope"), storedTypes(streamId))
        val read = store.querySession().use { it.events.fetchStream(streamId) }.single().data() as Envelope<*>
        assertEquals(mapOf("updateValue" to "something"), read.value)
    }

    // Marten: Bug_2465_make_event_serialization_strategy_be_lazy.try_it_out
    @Test
    fun try_it_out() {
        storeOptions {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING).addEventType(JsonTreeEvent::class.java) }
            // set after the event type was added
            it.serialization { s -> s.enumStorage(EnumStorage.AS_STRING) }
        }
        session.events.append("test-id", JsonTreeEvent(JsonMapper.builder().build().readTree("{\"Value\":1}")))
        session.saveChanges()

        val read = session.events.fetchStream("test-id").single().data() as JsonTreeEvent
        assertEquals(1, read.data!!.get("Value").asInt())
    }

    /** Marten's `MapEventTypeWithNameSuffix` and `MapEventTypeWithSchemaVersion`, each with and without a name. */
    @Test
    fun a_suffix_or_a_schema_version_is_part_of_the_stored_name() {
        val configure: (StoreOptions.Builder) -> Unit = {
            it.events { e ->
                e.mapEventTypeWithNameSuffix(AEvent::class.java, "legacy")
                    .mapEventTypeWithNameSuffix(BEvent::class.java, "b_named", "old")
                    .mapEventTypeWithSchemaVersion(CEvent::class.java, 2)
                    .mapEventTypeWithSchemaVersion(DEvent::class.java, "d_named", 3)
            }
        }
        storeOptions(configure)
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AEvent(), BEvent(), CEvent(), DEvent(), EEvent())
        session.saveChanges()

        assertEquals(listOf<Any?>("a_event_legacy", "b_named_old", "c_event_v2", "d_named_v3", "e_event"), storedTypes(streamId))

        // a store of the same mapping that never appended reads them by those names
        val other = separateStore { configure(it) }
        assertFalse(other.events.registry.isEventTypeRegistered(EEvent::class.java))
        val read = other.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(listOf<Class<*>>(AEvent::class.java, BEvent::class.java, CEvent::class.java, DEvent::class.java, EEvent::class.java), read.map { it.data().javaClass })
        assertEquals(listOf("a_event_legacy", "b_named_old", "c_event_v2", "d_named_v3", "e_event"), read.map { it.eventTypeName() })
    }

    @Test
    fun a_negative_schema_version_and_an_empty_alias_are_refused() {
        StoreOptions.builder(NoDatabase).events { e ->
            assertThrows(IllegalArgumentException::class.java) { e.mapEventTypeWithSchemaVersion(AEvent::class.java, -1) }
            assertThrows(IllegalArgumentException::class.java) { e.mapEventTypeWithSchemaVersion(AEvent::class.java, "a_event", -1) }
            assertThrows(IllegalArgumentException::class.java) { e.mapEventType(AEvent::class.java, "") }
        }
    }

    /** A renamed class keeps reading its events when it is mapped to the name they were stored under. */
    @Test
    fun a_renamed_class_mapped_to_the_stored_name_reads_the_events_of_the_old_class() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { s ->
            s.events.startStream(streamId, CargoLabelled("fragile"))
            s.saveChanges()
        }
        assertEquals(listOf<Any?>("cargo_labelled"), storedTypes(streamId))

        // the new build: the old class is not registered, the new one carries its name
        val newBuild = separateStore { it.events { e -> e.mapEventType(CargoRelabelled::class.java, "cargo_labelled") } }
        newBuild.lightweightSession().use { s ->
            assertEquals(CargoRelabelled("fragile"), s.events.fetchStream(streamId).single().data())
            s.events.append(streamId, CargoRelabelled("this way up"))
            s.saveChanges()
        }
        assertEquals(listOf<Any?>("cargo_labelled", "cargo_labelled"), storedTypes(streamId))
    }

    /** A sealed root registers the concrete types it permits, at every depth, and nothing else is scanned. */
    @Test
    fun a_sealed_root_registers_its_family() {
        val registry = registryOf { it.addEventType(ParcelEvent::class.java) }
        for (type in listOf(ParcelSent::class.java, ParcelDelivered::class.java, ParcelLost::class.java, ParcelDamaged::class.java)) {
            assertTrue(registry.isEventTypeRegistered(type), type.simpleName)
        }
        assertFalse(registry.isEventTypeRegistered(ParcelEvent::class.java), "the root is never stored")
        assertFalse(registry.isEventTypeRegistered(ParcelFault::class.java), "nor an abstract case")
        assertEquals(ParcelLost::class.java, registry.eventMappingForAlias("parcel_lost")!!.eventType())
        assertNull(registry.eventMappingForAlias("parcel_event"))
    }

    /** What registering a family is for: a store that only reads finds each case by its alias, whatever class wrote it. */
    @Test
    fun a_store_that_registered_a_family_reads_rows_by_alias_alone() {
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, ParcelSent("Bree"), ParcelLost("the Old Forest"), ParcelDelivered("Butterbur"))
        session.saveChanges()
        // as another runtime writes them: no class name the JVM can load
        assertEquals(3, rows.update("mt_events", "mt_dotnet_type = null", "where stream_id = ?", streamId))

        val reader = separateStore { it.events { e -> e.addEventType(ParcelEvent::class.java) } }
        val read = reader.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(listOf(ParcelSent("Bree"), ParcelLost("the Old Forest"), ParcelDelivered("Butterbur")), read.map { it.data() })
    }
}
