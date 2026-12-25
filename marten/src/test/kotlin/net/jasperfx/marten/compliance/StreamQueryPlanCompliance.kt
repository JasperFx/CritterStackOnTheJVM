package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamState
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.compliance.fixture.ComplianceStreamPlansFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStreamPlansStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.FetchStreamPlan
import net.jasperfx.marten.events.FetchStreamStatePlan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

// ---- Stream query plan events ----

data class ExpeditionStarted(val name: String = "")

data class ExplorerJoined(val explorer: String = "")

/**
 * The two stream-fetch query plans, a stream *state* plan and a raw *event* plan, executed standalone and inside a
 * batched query: JasperFx.Events.ComplianceTests' `Suites/StreamQueryPlanCompliance.cs` at JasperFx 3.35.0.
 *
 * The `batched` axis is the point of the suite rather than thoroughness for its own sake. A plan implements two
 * interfaces with two separate implementations: standalone it owns the whole command, batched it contributes a
 * fragment to someone else's. Every behaviour is therefore asserted twice, and the version cap, the one parameter
 * that has to survive into the batched fragment's own SQL, is the one most likely to drift between the two.
 *
 * Deliberately out of scope: proving that several plans share *one* round trip. What is portable is that a plan
 * executed *through* the batched path answers identically to the standalone one, and that is what every fact below
 * asserts twice. The round trips are counted in `EventBatchedReadRoundTripTests`.
 *
 * C#'s two seam members (`FetchStreamStateByPlanAsync`, `FetchStreamByPlanAsync`) are the two private functions
 * below, on the store's own `queryByPlan` of a session and of a batch.
 */
class StreamQueryPlanCompliance : EventStoreComplianceSuite<ComplianceStreamPlansFixture>(ComplianceStreamPlansFixture::class.java) {
    private fun anExpedition(): UUID {
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(streamId, ExpeditionStarted("Erebor"), ExplorerJoined("Bilbo"), ExplorerJoined("Thorin"))
            session.saveChanges()
        }

        return streamId
    }

    private fun anExpeditionByKey(): String {
        val key = "expedition/" + UUID.randomUUID().toString().replace("-", "")

        openSession().use { session ->
            session.events.startStream(key, ExpeditionStarted("Erebor"), ExplorerJoined("Bilbo"), ExplorerJoined("Thorin"))
            session.saveChanges()
        }

        return key
    }

    private fun statePlan(identity: Any): FetchStreamStatePlan =
        if (identity is String) FetchStreamStatePlan(identity) else FetchStreamStatePlan(identity as UUID)

    private fun streamPlan(identity: Any, version: Long): FetchStreamPlan =
        if (identity is String) FetchStreamPlan(identity, version) else FetchStreamPlan(identity as UUID, version)

    private fun stateByPlan(session: QuerySession, identity: Any, batched: Boolean): StreamState? {
        if (!batched) return session.queryByPlan(statePlan(identity))

        val batch = session.createBatchQuery()
        val state = batch.queryByPlan(statePlan(identity))
        batch.execute()
        return state.get()
    }

    private fun eventsByPlan(session: QuerySession, identity: Any, batched: Boolean, version: Long = 0): List<EventEnvelope<*>> {
        if (!batched) return session.queryByPlan(streamPlan(identity, version))

        val batch = session.createBatchQuery()
        val events = batch.queryByPlan(streamPlan(identity, version))
        batch.execute()
        return events.get()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_stream_state_plan_returns_the_stream_state(batched: Boolean) {
        val streamId = anExpedition()

        val session = openSession()
        val state = shouldNotBeNull(stateByPlan(session, streamId, batched))

        assertEquals(streamId, state.id())
        assertEquals(3, state.version())
        assertFalse(state.isArchived())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_stream_state_plan_is_null_for_a_stream_that_does_not_exist(batched: Boolean) {
        val session = openSession()
        val state = stateByPlan(session, UUID.randomUUID(), batched)

        assertNull(state)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_stream_plan_returns_the_events_in_version_order(batched: Boolean) {
        val streamId = anExpedition()

        val session = openSession()
        val events = eventsByPlan(session, streamId, batched)

        assertEquals(3, events.size)
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
        assertEquals("Erebor", (events[0].data() as ExpeditionStarted).name)
        for (event in events) assertEquals(streamId, event.streamId())
    }

    /**
     * The parameter most likely to survive standalone and be dropped in the batched fragment, since the batched item
     * composes its own SQL.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_stream_plan_honours_the_version_cap(batched: Boolean) {
        val streamId = anExpedition()

        val session = openSession()
        val events = eventsByPlan(session, streamId, batched, version = 2)

        assertEquals(2, events.size)
        assertEquals(2, events.last().version())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_stream_plan_is_empty_for_a_stream_that_does_not_exist(batched: Boolean) {
        val session = openSession()
        val events = eventsByPlan(session, UUID.randomUUID(), batched)

        assertTrue(events.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_plans_work_against_string_stream_identity(batched: Boolean, stringConfiguration: ComplianceStreamPlansStringFixture) {
        use(stringConfiguration)

        val key = anExpeditionByKey()

        val session = openSession()

        val state = shouldNotBeNull(stateByPlan(session, key, batched))
        assertEquals(key, state.key())
        assertEquals(3, state.version())

        val events = eventsByPlan(session, key, batched)
        assertEquals(3, events.size)
        for (event in events) assertEquals(key, event.streamKey())
    }

    /**
     * The plans read; they must not write. Running one inside a session with queued, uncommitted work leaves that
     * work queued.
     */
    @Test
    fun running_a_plan_does_not_commit_pending_session_work() {
        val streamId = anExpedition()

        val session = openSession()
        session.events.append(streamId, ExplorerJoined("Balin"))

        val state = shouldNotBeNull(stateByPlan(session, streamId, batched = false))

        // The plan reads what is persisted, and the pending append is still pending.
        assertEquals(3, state.version())
    }
}
