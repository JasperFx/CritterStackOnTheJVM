package net.jasperfx.critterstack.micrometer

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.Handles
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

data class ObservedOrder(var id: UUID? = null, var number: Int = 0)

/** The observer on a real store: what a save, a command and a trace look like from the outside. */
class MicrometerStoreTests : OneOffConfigurationsContext("micrometer_store") {
    private val recorded = Recorded()

    private fun observed(more: (StoreOptions.Builder) -> Unit = {}) = storeOptions {
        it.observer(recorded.observer).projections { p -> p.add(ObservedCountProjection(), ProjectionLifecycle.LIVE) }
        more(it)
    }

    /** Creates the store's tables ahead of the test, so its own first command is not the one that migrates. */
    private fun ready(more: (StoreOptions.Builder) -> Unit = {}) {
        observed(more)
        session.store(ObservedOrder())
        session.events.startStream(UUID.randomUUID(), MeteredStarted("a"))
        session.saveChanges()
        recorded.meters.clear()
        recorded.started.clear()
        recorded.stopped.clear()
    }

    @Test
    fun a_save_is_one_observation_with_its_operations_and_its_round_trip() {
        ready()
        session.store(ObservedOrder(), ObservedOrder())
        session.saveChanges()

        assertEquals(mapOf("unit_of_work/owned/committed/1/none" to 1L), recorded.commands())
        assertEquals(2, recorded.stopped.single().operations)
        assertEquals(1, recorded.stopped.single().roundTrips)
        assertEquals("Marten", recorded.stopped.single().storeName)
    }

    @Test
    fun a_refused_save_names_no_id_anywhere() {
        ready { it.listener(EventAppendMetrics(recorded.meters)) }
        val order = ObservedOrder(UUID.randomUUID())
        session.insert(order)
        session.saveChanges()
        store.lightweightSession("a-tenant").use { second ->
            second.insert(ObservedOrder(order.id))
            val stream = UUID.randomUUID()
            second.events.startStream(stream, MeteredStarted("a"))
            val failure = assertThrows(RuntimeException::class.java) { second.saveChanges() }
            assertTrue(failure.message!!.contains(order.id.toString()), failure.message)
        }

        assertEquals(1L, recorded.commands()["unit_of_work/owned/deterministic/1/DocumentAlreadyExistsException"])
        val error = recorded.stopped.last().error!!
        assertFalse(error.message!!.contains(order.id.toString()), error.message)
        // a save that commits, for the one metric that does name a tenant
        store.lightweightSession("a-tenant").use {
            it.events.startStream(UUID.randomUUID(), MeteredStarted("a"))
            it.saveChanges()
        }
        val append = recorded.meters.get(EventAppendMetrics.EVENT_APPEND).counter()
        assertEquals("a-tenant", append.id.getTag("tenant.id"))
        recorded.meters.remove(append)
        val values = recorded.values()
        assertFalse(values.any { it.contains(order.id.toString()) || it.contains("a-tenant") }, values.toString())
    }

    @Test
    fun a_command_re_run_after_a_conflict_is_one_observation() {
        ready()
        val pipeline = CommandPipeline(store)
        val stream = UUID.randomUUID()
        session.events.startStream(stream, MeteredStarted("a"))
        session.saveChanges()
        recorded.stopped.clear()
        var runs = 0
        pipeline.execute(stream, SessionHandler<UUID, Unit> { id, inner ->
            val handle = inner.events.fetchForWriting(ObservedCount::class.java, id)
            if (runs++ == 0) Thread.ofVirtual().start { // another writer, between the fetch and the save
                store.lightweightSession().use { it.events.append(id, MeteredStepped(1)); it.saveChanges() }
            }.join()
            handle.appendOne(MeteredStepped(2))
        })

        val command = recorded.stopped.single { it.kind == net.jasperfx.weasel.CommandKind.Command }
        assertEquals(2, command.attempts)
        assertTrue(command.committed)
        assertEquals(1L, recorded.commands()["command/owned/committed/2/none"])
        assertEquals("conflict", recorded.meters.get("marten.command.attempt.failed").counter().id.getTag("command.outcome"))
    }

    @Test
    fun a_repeatable_read_save_is_observed_up_to_its_commit() {
        ready()
        Db.exec("create table micrometer_store.at_commit (id int unique deferrable initially deferred); insert into micrometer_store.at_commit values (1)")
        store.lightweightSession(SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()).use {
            it.store(ObservedOrder())
            it.saveChanges()
            it.queueSqlCommand("insert into micrometer_store.at_commit values (?)", 1)
            assertThrows(Exception::class.java) { it.saveChanges() }
        }
        assertEquals(listOf("committed", "deterministic"), recorded.stopped.map { it.getLowCardinalityKeyValue("command.outcome")!!.value })
        assertTrue(recorded.commands().keys.all { it.startsWith("unit_of_work/owned/") }, recorded.commands().toString())
        assertEquals(0, recorded.active())
    }

    @Test
    fun a_handler_that_throws_an_error_leaves_no_observation_open() {
        ready()
        assertThrows(AssertionError::class.java) {
            CommandPipeline(store).execute(1, SessionHandler<Int, Unit> { _, _ -> throw AssertionError("not an Exception") })
        }
        assertEquals(mapOf("command/owned/deterministic/1/AssertionError" to 1L), recorded.commands())
        assertEquals(0, recorded.active())
    }

    @Test
    fun a_fetch_for_writing_records_the_events_it_replayed() {
        ready()
        val stream = UUID.randomUUID()
        session.events.startStream(stream, MeteredStarted("a"), MeteredStepped(1), MeteredStepped(2))
        session.saveChanges()
        session.events.fetchForWriting(ObservedCount::class.java, stream)
        val summary = recorded.meters.get(MicrometerStoreObserver.EVENTS_REPLAYED).tags("fetch.plan", "Live", "aggregate.type", ObservedCount::class.java.name).summary()
        assertEquals(3.0, summary.totalAmount())
        assertEquals(1, summary.count())
    }

    @Test
    fun a_command_in_the_callers_transaction_is_observed_up_to_its_return() {
        ready()
        val pipeline = CommandPipeline(store)
        dataSource().connection.use { connection ->
            val transaction = CallerOwnedTransaction(connection)
            pipeline.execute(1, SessionHandler<Int, Unit> { _, inner -> inner.store(ObservedOrder()) }, transaction)
            pipeline.execute(1, SessionHandler<Int, Unit> { _, _ -> }, transaction)
            assertEquals(mapOf("command/joined/handed_over/1/none" to 2L), recorded.commands())
            transaction.commit()
        }
        session.store(ObservedOrder())
        session.saveChanges()
        assertEquals(mapOf("command/joined/handed_over/1/none" to 2L, "unit_of_work/owned/committed/1/none" to 1L), recorded.commands())
    }

    @ParameterizedTest
    @ValueSource(strings = ["otel", "brave"])
    fun a_saves_span_is_the_callers_child_and_holds_no_id(bridge: String) = (if (bridge == "otel") TestTracing.otel() else TestTracing.brave()).use { tracing ->
        val traced = Recorded(tracing)
        storeOptions { it.observer(traced.observer) }
        val id = UUID.randomUUID()
        var caller = ""
        tracing.inSpan("caller") { span ->
            caller = span.context().spanId()
            session.insert(ObservedOrder(id))
            session.saveChanges()
        }
        store.lightweightSession().use {
            it.insert(ObservedOrder(id))
            assertThrows(RuntimeException::class.java) { it.saveChanges() }
        }

        val (saved, refused) = tracing.spans.filter { it.name == "marten unit of work" }
        assertEquals(caller, saved.parentId)
        assertEquals("committed", saved.tags["command.outcome"])
        assertEquals("1", saved.tags["flush.operations"])
        assertNull(refused.parentId)
        assertEquals("deterministic", refused.tags["command.outcome"])
        assertTrue(refused.texts.contains("DocumentAlreadyExistsException (deterministic"), refused.texts)
        assertFalse(tracing.spans.any { it.texts.contains(id.toString()) })
    }

    /** The command's span opens no scope, so a handler's session starts with the caller's ids, as any other session. */
    @Test
    fun a_session_inside_a_command_starts_with_the_callers_trace() = TestTracing.otel().use { tracing ->
        val traced = Recorded(tracing)
        storeOptions { it.observer(traced.observer).correlationSource(TraceContextCorrelationSource(tracing.tracer)) }
        tracing.inSpan("request") { request ->
            tracing.inSpan("controller") {
                val ids = CommandPipeline(store).execute(1, SessionHandler<Int, List<String?>> { _, inner -> listOf(inner.correlationId, inner.causationId) })
                val trace = request.context().traceId()
                assertEquals(listOf(trace, "00-$trace-${request.context().spanId()}-01"), ids)
                store.lightweightSession().use { assertEquals(ids, listOf(it.correlationId, it.causationId)) }
            }
        }
    }

    @Test
    fun two_stores_share_an_observer_and_not_a_tag() {
        observed { it.storeName("Orders") }
        session.store(ObservedOrder())
        session.saveChanges()
        val second = separateStore { it.storeName("Billing").observer(recorded.observer) }
        second.lightweightSession().use { it.store(ObservedOrder()); it.saveChanges() }
        assertEquals(listOf("Billing", "Orders"), recorded.meters.find(MicrometerStoreObserver.COMMAND).timers().map { it.id.getTag("store.name")!! }.sorted())
    }
}

/** A live aggregate for the fetch for writing above. */
class ObservedCount { var id: UUID? = null; var steps: Int = 0 }

@Handles(MeteredStarted::class, MeteredStepped::class)
class ObservedCountProjection : SingleStreamProjection<ObservedCount, UUID, Any>() {
    override fun evolve(snapshot: ObservedCount?, id: UUID, event: EventEnvelope<out Any>): ObservedCount =
        (snapshot ?: ObservedCount()).also { if (event.data() is MeteredStepped) it.steps++ }
}
