package net.jasperfx.marten.events

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.DefaultTenantUsageDisabledException
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** Marten's `QuestMonsters`: the monsters a quest slayed. */
class TenantMonsters {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var monsters: MutableList<String> = ArrayList()

    fun apply(e: MonsterSlayed) { monsters.add(e.name) }
}

/**
 * Events under conjoined tenancy (#49): one stream id is a stream of each tenant that uses it. Marten 10.7.0's tests,
 * by name, once per append mode:
 *
 * - `multi_tenancy_and_event_capture.cs`: all but `delete_all_tenant_data_catches_event_data` (the JVM deletes no
 *   tenant's data yet) and `tenanted_session_should_not_see_other_tenants_events`, a LINQ query over an event type,
 *   which asks `queryEvents` here. Marten's `…_async` twins are the same call on the JVM.
 * - `Bugs/Tenancy/Bug_3995…` (the first of two; the second is the daemon's session) and `Bug_6031…`;
 * - `FetchForWriting/always_enforce_consistency_conjoined_tenancy.cs`;
 * - the two `…_multi_tenanted` of `fetching_inline_aggregates_for_writing.cs`;
 * - the rows of `end_to_end_event_capture_and_fetching_the_stream.cs` that name tenants, for both stream identities;
 * - the `Conjoined` row of `inline_aggregation_by_stream_with_multiples.run_multiple_aggregates_sync`;
 * - `reading_the_event_store_with_the_default_tenant_disabled.cs` (the two with no query over stream states and no
 *   compaction).
 */
abstract class ConjoinedEventTenancyTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun theStore(tenancy: TenancyStyle, identity: StreamIdentity = StreamIdentity.AS_GUID, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        storeOptions { options ->
            options.events { it.tenancyStyle(tenancy).streamIdentity(identity) }
            if (tenancy == TenancyStyle.CONJOINED) options.allDocumentsAreMultiTenanted()
            more(options)
        }

    private fun conjoined(identity: StreamIdentity = StreamIdentity.AS_GUID, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        theStore(TenancyStyle.CONJOINED, identity, more)

    private fun newStream(identity: StreamIdentity): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "s-" + UUID.randomUUID()

    private fun DocumentSession.start(id: Any, vararg events: Any) {
        if (id is UUID) this.events.startStream(id, *events) else this.events.startStream(id as String, *events)
    }

    private fun DocumentSession.append(id: Any, vararg events: Any) {
        if (id is UUID) this.events.append(id, *events) else this.events.append(id as String, *events)
    }

    private fun QuerySession.fetch(id: Any): List<EventEnvelope<*>> = this.events.fetchStream(id)

    private fun typesOf(tenant: String, id: Any): List<Class<*>> =
        store.querySession(tenant).use { session -> session.fetch(id).map { it.data()!!.javaClass } }

    // =========== Marten: EventSourcingTests/multi_tenancy_and_event_capture.cs

    private fun captureForMultipleTenants(identity: StreamIdentity) {
        conjoined(identity)
        val id = newStream(identity)
        session.forTenant("one").start(id, AEvent(), BEvent())
        session.forTenant("two").start(id, CEvent(), DEvent(), QuestStarted())
        session.saveChanges()

        assertEquals(listOf(AEvent::class.java, BEvent::class.java), typesOf("one", id))
        assertEquals(listOf(CEvent::class.java, DEvent::class.java, QuestStarted::class.java), typesOf("two", id))
    }

    @Test
    fun capture_events_for_multiple_tenants_in_one_session_as_string_identified() = captureForMultipleTenants(StreamIdentity.AS_STRING)

    @Test
    fun capture_events_for_multiple_tenants_in_one_session_as_guid_identified() = captureForMultipleTenants(StreamIdentity.AS_GUID)

    private fun captureForATenant(tenancy: TenancyStyle, identity: StreamIdentity) {
        theStore(tenancy, identity)
        val stream = newStream(identity)
        store.lightweightSession("Green").use { it.append(stream, MembersJoined(), MembersJoined()); it.saveChanges() }

        val events = store.lightweightSession("Green").use { it.fetch(stream) }
        assertEquals(listOf("Green", "Green"), events.map { it.tenantId() })
    }

    @ParameterizedTest
    @EnumSource(TenancyStyle::class, names = ["CONJOINED", "SINGLE"])
    fun capture_events_for_a_tenant(tenancy: TenancyStyle) = captureForATenant(tenancy, StreamIdentity.AS_GUID)

    @ParameterizedTest
    @EnumSource(TenancyStyle::class, names = ["CONJOINED", "SINGLE"])
    fun capture_events_for_a_tenant_with_string_identifier(tenancy: TenancyStyle) = captureForATenant(tenancy, StreamIdentity.AS_STRING)

    @ParameterizedTest
    @EnumSource(TenancyStyle::class, names = ["CONJOINED", "SINGLE"])
    fun append_to_events_a_second_time_with_same_tenant_id(tenancy: TenancyStyle) {
        theStore(tenancy)
        val stream = UUID.randomUUID()
        repeat(2) { store.lightweightSession("Green").use { it.append(stream, MembersJoined(), MembersJoined()); it.saveChanges() } }

        val events = store.lightweightSession("Green").use { it.fetch(stream) }
        assertEquals(listOf("Green", "Green", "Green", "Green"), events.map { it.tenantId() })
        assertEquals(listOf(1L, 2L, 3L, 4L), events.map { it.version() })
    }

    @Test
    fun try_to_append_across_tenants_with_tenancy_style_conjoined() {
        conjoined()
        val stream = UUID.randomUUID()
        for (tenant in listOf("Green", "Red")) {
            store.lightweightSession(tenant).use { it.append(stream, MembersJoined(), MembersJoined()); it.saveChanges() }
        }
        assertEquals(listOf(listOf(2L, "Green"), listOf(2L, "Red")), rows.select("version, tenant_id", "mt_streams", "where id = ? order by tenant_id", stream))
    }

    @Test
    fun tenanted_session_should_not_see_other_tenants_events() {
        conjoined()
        for (tenant in listOf("Green", "Red")) {
            store.lightweightSession(tenant).use { it.append(UUID.randomUUID(), MembersJoined()); it.saveChanges() }
        }

        val green = store.querySession("Green").use { it.events.queryEvents(EventQuery.builder().eventTypeName("members_joined").build()) }
        assertEquals(1L, green.totalCount())
        assertEquals("Green", green.events().single().tenantId())
        store.querySession().use { assertEquals(0L, it.events.queryEvents(EventQuery.builder().build()).totalCount(), "the default tenant is a tenant like another") }
    }

    /** Marten's twelve rows: a plain, an optimistic and an exclusive append, by the default tenant and by Green, then by Red. */
    @ParameterizedTest
    @CsvSource("AS_GUID,plain", "AS_GUID,optimistic", "AS_GUID,exclusive", "AS_STRING,plain", "AS_STRING,optimistic", "AS_STRING,exclusive")
    fun will_parameterize_tenant_id_when_checking_stream_version(identity: StreamIdentity, append: String) {
        conjoined(identity)
        for (first in listOf(null, "Green")) {
            val stream = newStream(identity)
            for (tenant in listOf(first, "Red")) {
                fun open() = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
                open().use { it.start(stream, MembersJoined()); it.saveChanges() }
                open().use { session ->
                    when (append) {
                        "plain" -> session.append(stream, MembersJoined())
                        "optimistic" -> if (stream is UUID) session.events.appendOptimistic(stream, MembersJoined()) else session.events.appendOptimistic(stream as String, MembersJoined())
                        else -> if (stream is UUID) session.events.appendExclusive(stream, MembersJoined()) else session.events.appendExclusive(stream as String, MembersJoined())
                    }
                    session.saveChanges()
                }
                open().use { assertEquals(2L, it.events.fetchStreamState(stream)!!.version(), "$first, then $tenant") }
            }
        }
    }

    // =========== Marten: EventSourcingTests/Bugs/Tenancy/Bug_3995_start_stream_with_for_tenant_and_aggregate_type_mapper.cs

    @Test
    fun should_have_the_aggregate_type() {
        conjoined()
        val id = session.forTenant("one").events.startNewStream(SimpleAggregate::class.java, AEvent(), BEvent(), CEvent()).id()
        session.saveChanges()

        assertEquals(SimpleAggregate::class.java, session.forTenant("one").events.fetchStreamState(id)!!.aggregateType())
    }

    // =========== Marten: EventSourcingTests/Bugs/Tenancy/Bug_6031_two_tenants_appending_to_one_stream_id.cs

    private fun appendFromTwoTenants(identity: StreamIdentity) {
        conjoined(identity)
        val id = newStream(identity)
        session.forTenant("red").append(id, AEvent())
        session.forTenant("blue").append(id, BEvent())
        session.saveChanges()

        assertEquals(listOf(AEvent::class.java), typesOf("red", id))
        assertEquals(listOf(BEvent::class.java), typesOf("blue", id))
    }

    @Test
    fun append_by_guid_from_two_tenants_in_one_save_keeps_each_tenant_in_its_own_stream() = appendFromTwoTenants(StreamIdentity.AS_GUID)

    @Test
    fun append_by_string_from_two_tenants_in_one_save_keeps_each_tenant_in_its_own_stream() = appendFromTwoTenants(StreamIdentity.AS_STRING)

    // =========== Marten: EventSourcingTests/FetchForWriting/always_enforce_consistency_conjoined_tenancy.cs

    @Test
    fun enforce_consistency_no_events_scopes_to_tenant_happy_path() {
        conjoined(StreamIdentity.AS_STRING)
        // The other tenant's stream of the same key sorts first, is written first, and is at version 5
        session.forTenant("aaa-other").events.startStream(SimpleAggregateAsString::class.java, "shared-key", AEvent(), BEvent(), CEvent(), DEvent(), EEvent())
        session.forTenant("zzz-target").events.startStream(SimpleAggregateAsString::class.java, "shared-key", AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val stream = session.forTenant("zzz-target").events.fetchForWriting(SimpleAggregateAsString::class.java, "shared-key")
        assertEquals(3L, stream.currentVersion())
        stream.alwaysEnforceConsistency(true)

        session.saveChanges()
    }

    @Test
    fun enforce_consistency_no_events_scopes_to_tenant_sad_path() {
        conjoined(StreamIdentity.AS_STRING)
        for (tenant in listOf("aaa-other", "zzz-target")) {
            session.forTenant(tenant).events.startStream(SimpleAggregateAsString::class.java, "shared-key", AEvent(), BEvent(), CEvent())
        }
        session.saveChanges()

        val stream = session.forTenant("zzz-target").events.fetchForWriting(SimpleAggregateAsString::class.java, "shared-key")
        stream.alwaysEnforceConsistency(true)
        store.lightweightSession("zzz-target").use { it.events.append("shared-key", DEvent()); it.saveChanges() }

        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    // =========== Marten: EventSourcingTests/FetchForWriting/fetching_inline_aggregates_for_writing.cs

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_multi_tenanted() {
        conjoined { options -> options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), BEvent(), BEvent(), CEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting(SimpleAggregate::class.java, streamId)
        assertEquals(6L, stream.currentVersion())
        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(listOf(1, 3, 2), listOf(document.aCount, document.bCount, document.cCount))
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_multi_tenanted() {
        conjoined(StreamIdentity.AS_STRING) { options -> options.projections { it.snapshot(SimpleAggregateAsString::class.java, SnapshotLifecycle.INLINE) } }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, AEvent(), BEvent(), BEvent(), BEvent(), CEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting(SimpleAggregateAsString::class.java, streamId)
        assertEquals(6L, stream.currentVersion())
        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(listOf(1, 3, 2), listOf(document.aCount, document.bCount, document.cCount))
    }

    // =========== Marten: Projections/inline_aggregation_by_stream_with_multiples.cs

    @Test
    fun run_multiple_aggregates_sync_conjoined() {
        conjoined { options ->
            options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE).snapshot(TenantMonsters::class.java, SnapshotLifecycle.INLINE) }
        }
        val streamId = UUID.randomUUID()
        for ((tenant, monsters) in mapOf("one" to listOf("Troll", "Dragon"), "two" to listOf("Orc"))) {
            session.forTenant(tenant).events.startStream(SimpleAggregate::class.java, streamId, listOf<Any>(AEvent()) + monsters.map(::MonsterSlayed))
        }
        session.saveChanges()

        store.querySession("one").use {
            assertEquals(listOf("Troll", "Dragon"), it.load(TenantMonsters::class.java, streamId)!!.monsters)
            assertEquals(3, it.load(SimpleAggregate::class.java, streamId)!!.version)
        }
        store.querySession("two").use {
            assertEquals(listOf("Orc"), it.load(TenantMonsters::class.java, streamId)!!.monsters)
            assertEquals(2, it.load(SimpleAggregate::class.java, streamId)!!.version)
        }
        store.querySession().use { assertNull(it.load(TenantMonsters::class.java, streamId)) }
    }

    // =========== Marten: end_to_end_event_capture_and_fetching_the_stream[_with_string_identifiers].cs, the rows with tenants

    /**
     * Marten's `When.CalledForEachAsync(tenants, …).ShouldThrowIfAsync(…)` over a stream id all the tenants share. The
     * second start of it is refused where the two are one stream: with single tenancy whoever starts it, and under
     * conjoined tenancy when it is the same tenant.
     */
    private fun forTenants(row: String, identity: StreamIdentity, body: (DocumentSession, Any) -> Unit) {
        val tenancy = if (row.startsWith("conjoined")) TenancyStyle.CONJOINED else TenancyStyle.SINGLE
        theStore(tenancy, identity)
        val tenants = if (row.endsWith("same")) listOf("tenant", "tenant") else listOf("tenant", "differentTenant")
        val id = newStream(identity)
        store.lightweightSession(tenants[0]).use { body(it, id) }
        store.lightweightSession(tenants[1]).use { second ->
            if (row == "conjoined different") body(second, id)
            else assertThrows(ExistingStreamIdCollisionException::class.java) { body(second, id) }
        }
    }

    @ParameterizedTest
    @CsvSource(
        "conjoined same,AS_GUID", "conjoined different,AS_GUID", "single same,AS_GUID", "single different,AS_GUID",
        "conjoined same,AS_STRING", "conjoined different,AS_STRING", "single same,AS_STRING", "single different,AS_STRING",
    )
    fun capture_events_to_an_existing_stream_and_fetch_the_events_back(row: String, identity: StreamIdentity) = forTenants(row, identity) { session, id ->
        session.start(id, QuestStarted())
        session.saveChanges()

        store.lightweightSession(session.tenantId).use { again ->
            again.append(id, MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom")))
            again.append(id, MembersDeparted(members = listOf("Thom")))
            again.saveChanges()

            val events = again.fetch(id)
            assertEquals(listOf(QuestStarted::class.java, MembersJoined::class.java, MembersDeparted::class.java), events.map { it.data()!!.javaClass })
            assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
        }
    }

    @ParameterizedTest
    @CsvSource(
        "conjoined same,AS_GUID", "conjoined different,AS_GUID", "single same,AS_GUID", "single different,AS_GUID",
        "conjoined same,AS_STRING", "conjoined different,AS_STRING", "single same,AS_STRING", "single different,AS_STRING",
    )
    fun assert_on_max_event_id_on_event_stream_append(row: String, identity: StreamIdentity) = forTenants(row, identity) { session, id ->
        session.start(id, QuestStarted())
        session.saveChanges()

        val events = arrayOf<Any>(MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom")), MembersDeparted(members = listOf("Thom")))
        if (id is UUID) session.events.appendExpectingVersion(id, 3, *events) else session.events.appendExpectingVersion(id as String, 3, *events)
        session.saveChanges()
    }

    @ParameterizedTest
    @CsvSource("conjoined same,AS_GUID", "conjoined different,AS_GUID", "single same,AS_GUID", "single different,AS_GUID",
        "conjoined same,AS_STRING", "conjoined different,AS_STRING")
    fun aggregate_stream_async_has_the_id(row: String, identity: StreamIdentity) = forTenants(row, identity) { session, id ->
        session.start(id, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Merry")))
        session.saveChanges()

        if (id is UUID) assertEquals(id, session.events.aggregateStream(Quest::class.java, id)!!.id)
        else assertEquals(id, session.events.aggregateStream(KeyedQuest::class.java, id as String)!!.id)
    }

    // =========== Marten: EventSourcingTests/reading_the_event_store_with_the_default_tenant_disabled.cs

    private fun withoutADefaultTenant() = conjoined { it.defaultTenantUsageEnabled(false) }

    @Test
    fun the_tenant_less_overload_is_still_refused() {
        val store = withoutADefaultTenant()
        assertThrows(DefaultTenantUsageDisabledException::class.java) { store.querySession() }
        assertThrows(DefaultTenantUsageDisabledException::class.java) { store.lightweightSession() }
    }

    @Test
    fun the_readers_tenant_less_members_answer_within_the_tenant() {
        val store = withoutADefaultTenant()
        val streamId = UUID.randomUUID()
        store.lightweightSession("tenant_a").use { it.start(streamId, QuestStarted("a1"), QuestStarted("a2")); it.saveChanges() }
        store.lightweightSession("tenant_b").use { it.start(streamId, QuestStarted("b1")); it.saveChanges() }

        for ((tenant, version) in mapOf("tenant_a" to 2L, "tenant_b" to 1L)) store.querySession(tenant).use { reader ->
            assertEquals(version, reader.events.fetchStreamState(streamId)!!.version())
            assertEquals(version, reader.events.fetchStream(streamId).size.toLong())
        }
    }

    // =========== the JVM's own

    /**
     * One save starts one stream id for two tenants and one of them has the stream: a collision, as in Marten, though
     * the server's message names no tenant and either start could have been refused. Nothing of the save is stored.
     */
    @ParameterizedTest
    @CsvSource("AS_GUID,first", "AS_GUID,second", "AS_STRING,first", "AS_STRING,second")
    fun a_start_refused_beside_another_tenants_start_of_the_same_id_is_a_collision(identity: StreamIdentity, stored: String) {
        val aggregate: Class<out Any> = if (identity == StreamIdentity.AS_GUID) SimpleAggregate::class.java else SimpleAggregateAsString::class.java
        conjoined(identity) { options -> options.projections { it.snapshot(aggregate, SnapshotLifecycle.INLINE) } }
        val id = newStream(identity)
        val has = if (stored == "first") "red" else "blue"
        store.lightweightSession(has).use { it.start(id, AEvent()); it.saveChanges() }

        session.forTenant("red").start(id, BEvent())
        session.forTenant("blue").start(id, BEvent())
        val refused = assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }

        assertEquals(id, refused.id())
        assertEquals(listOf(listOf(1L, has)), rows.select("version, tenant_id", "mt_streams", "where id = ?", id))
    }

    /** The same for two fetches at one version, one of which has lost: a version that moved, with the version the server found. */
    @Test
    fun an_append_refused_beside_another_tenants_at_the_same_version_is_a_version_that_moved() {
        conjoined()
        val id = UUID.randomUUID()
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { it.start(id, AEvent(), BEvent()); it.saveChanges() }

        for (tenant in listOf("red", "blue")) session.forTenant(tenant).events.fetchForWriting(SimpleAggregate::class.java, id).appendOne(CEvent())
        store.lightweightSession("blue").use { it.append(id, DEvent()); it.saveChanges() }

        val refused = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(id, refused.id())
        assertEquals(listOf(listOf(3L, "blue"), listOf(2L, "red")), rows.select("version, tenant_id", "mt_streams", "where id = ? order by tenant_id", id))
    }

    /**
     * An exclusive append and an exclusive fetch of a nested tenant hold the lock in the transaction of the session
     * the save runs on, so the save goes through. On Marten 10.7.0 the nested session locks on a connection of its
     * own and the root's save waits behind it until its command times out (measured).
     */
    @ParameterizedTest
    @EnumSource(StreamIdentity::class)
    fun a_nested_tenants_exclusive_append_and_fetch_are_saved_by_the_session_they_came_from(identity: StreamIdentity) {
        val aggregate: Class<out Any> = if (identity == StreamIdentity.AS_GUID) SimpleAggregate::class.java else SimpleAggregateAsString::class.java
        conjoined(identity)
        val id = newStream(identity)
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { it.start(id, AEvent()); it.saveChanges() }

        session.forTenant("red").events.appendExclusive(id, BEvent())
        // the same stream id of another tenant is another row, and is not locked
        store.lightweightSession("blue").use { it.append(id, CEvent()); it.saveChanges() }
        session.saveChanges()

        session.forTenant("red").events.fetchForExclusiveWriting(aggregate, id).appendOne(DEvent())
        store.lightweightSession("blue").use { it.append(id, CEvent()); it.saveChanges() }
        session.saveChanges()

        assertEquals(listOf(AEvent::class.java, BEvent::class.java, DEvent::class.java), typesOf("red", id))
        assertEquals(listOf(AEvent::class.java, CEvent::class.java, CEvent::class.java), typesOf("blue", id))
    }

    /** The root session's save writes the events of every tenant with its own metadata; the nested sessions close with it. */
    @Test
    fun a_nested_tenants_events_carry_the_metadata_of_the_session_that_saves() {
        conjoined { options -> options.events { it.enableAllMetadata() } }
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { root ->
            root.forTenant("blue").start(id, AEvent())
            root.lastModifiedBy = "root"
            root.correlationId = "correlation"
            root.saveChanges()
        }

        val event = store.querySession("blue").use { it.fetch(id).single() }
        assertEquals(listOf("blue", "root", "correlation"), listOf(event.tenantId(), event.userName(), event.correlationId()))
        store.querySession("red").use { assertTrue(it.fetch(id).isEmpty()) }
    }

    /** Every call of a tenant costs what it costs with single tenancy, and a save for two tenants one composite and its commit. */
    @ParameterizedTest
    @EnumSource(StreamIdentity::class)
    fun a_tenant_costs_no_round_trip(identity: StreamIdentity) {
        val aggregate: Class<out Any> = if (identity == StreamIdentity.AS_GUID) SimpleAggregate::class.java else SimpleAggregateAsString::class.java
        conjoined(identity) { options -> options.projections { it.snapshot(aggregate, SnapshotLifecycle.INLINE) } }
        val id = newStream(identity)
        // the first use of the storage checks the schema
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { it.start(id, AEvent()); it.saveChanges(); it.load(aggregate, id) }

        store.lightweightSession("red").use { red ->
            fun costs(expected: Int, call: String, work: () -> Unit) = assertEquals(expected, WireCounter.roundTripsOf { work() }, call)
            costs(1, "fetchStream") { assertEquals(1, red.fetch(id).size) }
            costs(1, "fetchStreamState") { assertEquals(1L, red.events.fetchStreamState(id)!!.version()) }
            costs(1, "queryEvents") { red.events.queryEvents(EventQuery.builder().streamId(id.toString()).build()) }
            costs(1, "aggregateStream") { assertNotNull(red.events.aggregateStream(aggregate, id)) }
            costs(1, "fetchLatest") { assertNotNull(red.events.fetchLatest(aggregate, id)) }
            costs(1, "fetchForWriting") { red.events.fetchForWriting(aggregate, id).appendOne(BEvent()) }
            costs(1, "fetchForWriting by the nested tenant") { red.forTenant("blue").events.fetchForWriting(aggregate, id).appendOne(BEvent()) }
            costs(2, "the save of both") { red.saveChanges() }
            red.append(id, CEvent())
            red.forTenant("blue").append(id, CEvent())
            costs(2, "the save of an append by each, whose snapshots the session holds") { red.saveChanges() }
        }
        store.lightweightSession("red").use { red ->
            red.append(id, CEvent())
            red.forTenant("blue").append(id, CEvent())
            assertEquals(3, WireCounter.roundTripsOf { red.saveChanges() }, "both snapshots read in one round trip, the composite, the commit")
        }
    }
}

class ConjoinedEventTenancyTests : ConjoinedEventTenancyTestsBase("events_tenancy", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The `Quick` rows of Marten's theories. */
class QuickConjoinedEventTenancyTests : ConjoinedEventTenancyTestsBase("events_tenancy_quick", EventAppendMode.QUICK)
