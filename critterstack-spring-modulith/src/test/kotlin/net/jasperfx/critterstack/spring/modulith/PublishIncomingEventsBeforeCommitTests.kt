package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.critterstack.spring.modulith.PublicationFoldInTests.Companion.eventually
import net.jasperfx.events.Event
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.Decider
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.NewEvent
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.WireCounter
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.modulith.events.FailedEventPublications
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.modulith.events.ResubmissionOptions
import java.util.UUID

/**
 * #13: every save in a Spring transaction publishes its events, through the session listener: on the sessions of
 * `execute` and `handle` in modes B and C, and on mode C's transaction-bound session.
 */
class PublishIncomingEventsBeforeCommitTests {
    companion object {
        lateinit var app: FoldInApplication

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset()
            Db.exec("drop schema if exists modulith_published cascade")
            app = FoldInApplication("modulith_published")
        }

        @JvmStatic @AfterAll fun stop() = app.close()
    }

    private fun publications(order: UUID) = Db.scalarLong("select count(*) from modulith_published.event_publication where serialized_event like ?", "%$order%")
    private fun open(order: UUID) = Db.scalarLong("select count(*) from modulith_published.event_publication where serialized_event like ? and status <> 'COMPLETED'", "%$order%")
    private fun events(order: UUID) = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ?", order)

    /** Each of the quantities reached each of the two listeners once, and the envelopes say these versions. */
    private fun toldOnce(order: UUID, quantities: List<Int>, versions: List<Long> = (1L..quantities.size).toList()) {
        assertEquals(2L * quantities.size, publications(order))
        eventually("completed") { open(order) == 0L }
        assertEquals(quantities, app.listeners.placed.filter { it.order == order }.map { it.quantity }.sorted())
        val envelopes = app.listeners.envelopes.filter { it.streamId() == order }.sortedBy { it.data().quantity }
        assertEquals(quantities, envelopes.map { it.data().quantity })
        assertEquals(versions, envelopes.map { it.version() })
        assertTrue(envelopes.all { it.sequence() > 0 && it.eventTypeName() == "order_placed" })
    }

    /** Every way to append, each in a save of its own. */
    private val appends: List<(DocumentSession, UUID) -> Unit> = listOf(
        { s, o -> s.events.startStream(o, OrderPlaced(o, 1), OrderPlaced(o, 2)) },
        { s, o -> s.events.append(o, OrderPlaced(o, 3)) },
        { s, o -> s.events.append(o, listOf(OrderPlaced(o, 4), OrderPlaced(o, 5))) },
        { s, o -> s.events.appendExpectingVersion(o, 6, OrderPlaced(o, 6)) },
        { s, o -> s.events.appendOptimistic(o, OrderPlaced(o, 7)) },
        { s, o -> s.events.appendExclusive(o, OrderPlaced(o, 8)) },
        { s, o -> s.events.append(o, s.events.buildEvent(OrderPlaced(o, 9))) },
        { s, o -> s.events.fetchForWriting(Order::class.java, o).appendOne(OrderPlaced(o, 10)) },
    )

    @ParameterizedTest
    @ValueSource(chars = ['B', 'C'])
    fun each_event_of_a_command_reaches_each_listener_once_however_it_was_appended(mode: Char) {
        val order = UUID.randomUUID()
        for (append in appends) app.execute(mode) { append(it, order) }
        toldOnce(order, (1..10).toList())
    }

    @Test
    fun each_event_of_the_bound_session_does_too() {
        val order = UUID.randomUUID()
        for (append in appends) app.transactions.executeWithoutResult { append(app.session, order) }
        toldOnce(order, (1..10).toList())
    }

    @Test
    fun several_saves_in_one_transaction_publish_each_event_once() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult { for (append in appends) { append(app.session, order); app.session.saveChanges() } }
        toldOnce(order, (1..10).toList())

        // the bound session, a command and a second command in one transaction of the caller's
        val mixed = UUID.randomUUID()
        val pipeline = app.pipeline('C')
        app.transactions.executeWithoutResult {
            app.session.events.startStream(mixed, OrderPlaced(mixed, 1))
            app.session.saveChanges()
            pipeline.execute("", net.jasperfx.marten.SessionHandler<String, Any> { _, s -> s.events.append(mixed, OrderPlaced(mixed, 2)) })
            pipeline.handle(Bursts, Bursts.Burst(mixed, 1))
            app.session.events.append(mixed, OrderPlaced(mixed, 4))
        }
        eventually("completed") { open(mixed) == 0L }
        assertEquals(8, publications(mixed))
        assertEquals(listOf(1, 2, 4), app.listeners.placed.filter { it.order == mixed }.map { it.quantity }.sorted())
        assertEquals(listOf(1L, 2L, 4L), app.listeners.envelopes.filter { it.streamId() == mixed }.map { it.version() }.sorted())
        assertEquals(listOf(3L), app.listeners.first.filter { it.streamId() == mixed }.map { it.version() })
    }

    @Test
    fun the_round_trips_do_not_grow_with_the_events_the_listeners_or_the_saves_work() {
        fun syncs(count: Int, call: (UUID, List<OrderPlaced>) -> Unit): Int {
            val order = UUID.randomUUID()
            return WireCounter(onlyThread = Thread.currentThread()).use { wire -> call(order, List(count) { OrderPlaced(order, it) }); wire.syncs.get() }
                .also { assertEquals(2L * count, publications(order)) }
        }
        val b = app.pipeline('B'); val c = app.pipeline('C')
        for (count in listOf(1, 6)) {
            // BEGIN with the composite, and the COMMIT
            assertEquals(2, syncs(count) { order, events -> app.transactions.executeWithoutResult { app.session.events.startStream(order, events) } }, "bound, $count events")
            assertEquals(2, syncs(count) { order, events -> app.execute('B', b) { it.events.startStream(order, events) } }, "B, $count events")
            assertEquals(2, syncs(count) { order, events -> app.execute('C', c) { it.events.startStream(order, events) } }, "C, $count events")
        }
    }

    @Test
    fun an_event_nobody_listens_to_costs_no_row() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult { app.session.events.startStream(order, OrderChecked(order)) }
        app.execute('B') { it.events.append(order, OrderChecked(order)) }
        assertEquals(2, events(order))
        assertEquals(0, publications(order))
    }

    @Test
    fun a_session_opened_from_the_store_publishes_nothing() {
        val order = UUID.randomUUID()
        app.store.lightweightSession().use { it.events.startStream(order, OrderPlaced(order, 1)); it.saveChanges() }
        assertEquals(1, events(order))
        assertEquals(0, publications(order))
        assertTrue(app.listeners.placed.none { it.order == order })
    }

    @Test
    fun an_event_of_another_tenants_session_is_published_with_its_tenant() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult { app.session.forTenant("acme").events.startStream(order, OrderPlaced(order, 1)) }
        toldOnce(order, listOf(1))
        assertEquals("acme", app.listeners.envelopes.single { it.streamId() == order }.tenantId())
    }

    // ---- nothing is left of what did not happen ----

    @Test
    fun a_rollback_leaves_no_publication_and_tells_nobody() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult { status ->
            app.session.events.startStream(order, OrderPlaced(order, 1))
            app.session.saveChanges()
            app.pipeline('C').execute("", net.jasperfx.marten.SessionHandler<String, Any> { _, s -> s.events.append(order, OrderPlaced(order, 2)) })
            status.setRollbackOnly()
        }
        assertThrows(IllegalStateException::class.java) { app.execute('B') { it.events.startStream(order, OrderPlaced(order, 3)); it.saveChanges(); error("the handler refuses") } }
        nothing(order)
    }

    private fun nothing(order: UUID) {
        assertEquals(0, events(order))
        assertEquals(0, publications(order))
        assertTrue(app.listeners.placed.none { it.order == order })
        assertTrue(app.listeners.envelopes.none { it.streamId() == order })
    }

    @ParameterizedTest
    @ValueSource(chars = ['B', 'C', 'S'])
    fun a_refused_save_leaves_no_publication(way: Char) {
        val order = UUID.randomUUID()
        val refused: (DocumentSession) -> Unit = { it.events.appendExpectingVersion(order, 5, OrderPlaced(order, 5)) } // no such stream
        assertThrows(net.jasperfx.ConcurrencyException::class.java) {
            if (way == 'S') app.transactions.executeWithoutResult { refused(app.session) } else app.execute(way) { refused(it) }
        }
        nothing(order)
    }

    @Test
    fun a_command_that_is_run_again_publishes_the_events_of_the_attempt_that_stood() {
        val order = UUID.randomUUID()
        app.append('B', app.pipeline('B'), order, 1)
        val pipeline = app.pipeline('B')
        var attempts = 0
        pipeline.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> attempts = attempt; if (attempt == 1) app.byAnother(order) }
        app.execute('B', pipeline) { s -> s.events.fetchForWriting(Order::class.java, order).let { it.appendOne(OrderPlaced(order, it.startingVersion()!!.toInt())) } }
        assertEquals(2, attempts)
        eventually("completed") { open(order) == 0L }
        assertEquals(listOf(OrderPlaced(order, 2)), app.listeners.placed.filter { it.order == order })
        assertEquals(listOf(3L), app.listeners.envelopes.filter { it.streamId() == order }.map { it.version() })
        assertEquals(2 + 2, publications(order))
    }

    @ParameterizedTest
    @ValueSource(chars = ['B', 'C', 'S'])
    fun a_synchronous_listener_that_throws_fails_the_transaction_whatever_the_caller_does_with_it(way: Char) {
        val order = UUID.randomUUID()
        app.listeners.vetoed.add(order)
        val swallowed: (DocumentSession) -> Unit = { s ->
            s.events.startStream(order, OrderPlaced(order, 1))
            assertThrows(IllegalStateException::class.java) { s.saveChanges() }
            app.listeners.vetoed.remove(order)
            s.ejectAllPendingChanges()
            s.events.startStream(order, OrderPlaced(order, 2))
        }
        val failure = assertThrows(RuntimeException::class.java) {
            if (way == 'S') app.transactions.executeWithoutResult { swallowed(app.session) } else app.execute(way) { swallowed(it) }
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message == "vetoed" }, failure.toString())
        nothing(order)
    }

    // ---- what the event says ----

    @Test
    fun a_publication_holds_the_version_only_when_it_is_known_before_the_save() {
        val order = UUID.randomUUID()
        app.listeners.refused.add(order)
        fun envelope(quantity: Int) = app.dataSource.connection.use { c ->
            c.prepareStatement("select serialized_event from modulith_published.event_publication where event_type = 'net.jasperfx.events.Event' and serialized_event like ? and serialized_event like ?").use { s ->
                s.setString(1, "%$order%"); s.setString(2, "%\"quantity\":$quantity}%")
                s.executeQuery().use { rs -> assertTrue(rs.next()); rs.getString(1).also { assertFalse(rs.next()) } }
            }
        }
        for (append in appends) app.execute('C') { append(it, order) }
        for ((quantity, version) in listOf(1 to 1, 2 to 2, 6 to 6, 7 to 7, 8 to 8, 10 to 10)) assertTrue(envelope(quantity).contains("\"version\":$version,"), envelope(quantity))
        for (quantity in listOf(3, 4, 5, 9)) assertFalse(envelope(quantity).contains("\"version\""), envelope(quantity))
        for (quantity in 1..10) assertFalse(envelope(quantity).contains("\"sequence\""))

        // submitted again, the event is read back: it finds its listener, and asks the store for the version it lacks
        eventually("failed") { open(order) == 10L && Db.scalarLong("select count(*) from modulith_published.event_publication where serialized_event like ? and status = 'FAILED'", "%$order%") == 10L }
        app.listeners.refused.remove(order)
        app.context.getBean(FailedEventPublications::class.java).resubmit(ResubmissionOptions.defaults())
        toldOnce(order, (1..10).toList())
        assertTrue(app.listeners.envelopes.filter { it.streamId() == order }.all { it is PublishedEvent })
    }

    @Test
    fun an_event_read_back_asks_the_store_once_and_only_when_it_has_to() {
        val order = UUID.randomUUID()
        val saved = app.store.lightweightSession().use { s -> s.events.append(order, OrderPlaced(order, 1)).also { s.saveChanges() }.events().single() }
        val serializer = app.context.getBean(EventSerializer::class.java)
        fun roundTrips(work: () -> Unit) = WireCounter(onlyThread = Thread.currentThread()).use { wire -> work(); wire.syncs.get() }

        fun published(event: Event<*>, version: Long) = serializer.serialize(Event.of(event.data() as Any).id(event.id()).streamId(event.streamId()).tenantId(event.tenantId()).version(version))
        lateinit var read: Event<*>
        // with no transaction open; reading the publication itself costs nothing
        assertEquals(0, roundTrips { read = serializer.deserialize(published(saved, 0), Event::class.java); assertEquals(order, read.streamId()) })
        assertEquals(1, roundTrips { repeat(3) { assertEquals(1, read.version()); assertEquals(saved.sequence(), read.sequence()) } })
        assertEquals(0, roundTrips { assertEquals(1, serializer.deserialize(published(saved, 1), Event::class.java).version()) })

        // an event that is gone says so, and is asked for once too
        val gone = serializer.deserialize(published(Event.of(OrderPlaced(order, 2)).id(UUID.randomUUID()).streamId(order).tenantId(saved.tenantId()), 0), Event::class.java)
        assertEquals(1, roundTrips { repeat(2) { assertThrows(IllegalStateException::class.java) { gone.version() } } })
    }

    @Test
    fun a_before_commit_listener_hears_of_an_explicit_save_and_not_of_the_flush() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult {
            app.session.events.startStream(order, OrderPlaced(order, 1)); app.session.saveChanges()
            app.session.events.append(order, OrderPlaced(order, 2))
        }
        // the flush is itself a before-commit callback, and Spring asks for those callbacks once, before it
        assertEquals(listOf(1), app.listeners.beforeCommit.filter { it.order == order }.map { it.quantity })
        toldOnce(order, listOf(1, 2))
    }

    @Test
    fun a_savepoint_rolled_back_takes_back_the_rows_and_spring_tells_the_listeners_all_the_same() {
        val order = UUID.randomUUID()
        app.transactions.executeWithoutResult {
            TransactionTemplate(app.transactions.transactionManager!!, DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED)).executeWithoutResult { nested ->
                app.session.events.startStream(order, OrderPlaced(order, 1)); app.session.saveChanges()
                nested.setRollbackOnly()
            }
        }
        assertEquals(0, events(order))
        assertEquals(0, publications(order))
        // Spring's own rule: the listener registered itself with the outer transaction, which committed
        eventually("told") { app.listeners.placed.any { it.order == order } }
    }

    // ---- what is refused ----

    @Test
    fun a_save_outside_a_spring_transaction_is_refused() {
        val order = UUID.randomUUID()
        val owned = CommandPipeline.builder(app.store).sessionOptions(app.publishing()).build()
        val refused = assertThrows(IllegalStateException::class.java) { owned.execute("", net.jasperfx.marten.SessionHandler<String, Any> { _, s -> s.events.startStream(order, OrderPlaced(order, 1)) }) }
        assertTrue(refused.message!!.contains("not part of a Spring transaction"), refused.message)
        nothing(order)
    }

    /** Appends an event under a name no class has. */
    private object Unnamed : Decider<UUID, Int> {
        override fun streamId(command: UUID) = command
        override fun initial() = 0
        override fun evolve(state: Int, type: String, json: String) = state
        override fun decide(command: UUID, state: Int) = listOf(NewEvent("nobody_registered_this", "{}"))
    }

    @Test
    fun a_deciders_event_under_a_name_no_class_has_is_refused() {
        val stream = UUID.randomUUID()
        val refused = assertThrows(UnknownEventTypeException::class.java) { app.pipeline('B').handle(Unnamed, stream) }
        assertTrue(refused.message!!.contains("nobody_registered_this") && refused.message!!.contains("addEventType"), refused.message)
        assertEquals(0, events(stream))
    }

    @Test
    fun with_nobody_publishing_a_deciders_event_needs_no_class() {
        val stream = UUID.randomUUID()
        CommandPipeline.builder(app.store).build().handle(Unnamed, stream)
        assertEquals(1, Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'nobody_registered_this' and data = '{}'::jsonb", stream))
    }

    @Test
    fun what_a_decider_wrote_is_what_is_stored() {
        val stream = UUID.randomUUID()
        app.append('B', app.pipeline('B'), stream, 1)
        assertEquals(1, Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'burst_counted' and mt_dotnet_type is null and data = jsonb_build_object('stream', ?::text, 'number', 0)", stream, stream.toString()))
    }
}
