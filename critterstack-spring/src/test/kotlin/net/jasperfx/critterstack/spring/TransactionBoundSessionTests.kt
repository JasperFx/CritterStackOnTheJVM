package net.jasperfx.critterstack.spring

import net.jasperfx.ConcurrencyException
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.ChangeSet
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.marten.WriteRetryRuleSet
import net.jasperfx.marten.load
import net.jasperfx.marten.query
import net.jasperfx.marten.sessions.JoinedSession
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.fetching.AggregateCacheKey
import net.jasperfx.events.fetching.AggregateWriteCache
import net.jasperfx.events.fetching.CachedAggregate
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.util.PSQLException
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.Ordered
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.UnexpectedRollbackException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

internal data class BoundOrder(var id: UUID = UUID.randomUUID(), var customer: String = "")
internal data class BoundAccount(var id: UUID = UUID.randomUUID(), var balance: Int = 0, @Version var version: UUID? = null)
internal data class BoundPlaced(val customer: String = "")
internal data class BoundShipped(val carrier: String = "")

/** What a stream's events amount to: an explicit `evolve`, so that the module needs no KSP. */
internal data class BoundTally(val shipped: Int)

internal class BoundTallyProjection : SingleStreamProjection<BoundTally, UUID, Any>() {
    override fun evolve(snapshot: BoundTally?, id: UUID, event: EventEnvelope<*>): BoundTally? =
        if (event.data() is BoundShipped) BoundTally((snapshot?.shipped ?: 0) + 1) else snapshot ?: BoundTally(0)
}

/** What is in it, for the tests: an [AggregateWriteCache] over a map. */
private class CountingWriteCache : AggregateWriteCache {
    private val entries = HashMap<AggregateCacheKey, CachedAggregate>()
    val size: Int get() = entries.size
    override fun take(key: AggregateCacheKey): CachedAggregate? = entries.remove(key)
    override fun store(key: AggregateCacheKey, aggregate: Any, version: Long) { entries[key] = CachedAggregate(aggregate, version) }
    override fun evict(key: AggregateCacheKey) { entries.remove(key) }
}

/** Mode C's [TransactionBoundSession] (#11), on a plain Spring Framework context: one test per rule. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransactionBoundSessionTests {
    private lateinit var ctx: ConfigurableApplicationContext
    private lateinit var svc: JoinedService
    private lateinit var ds: DataSource
    private lateinit var store: DocumentStore
    private lateinit var session: TransactionBoundSession

    @BeforeAll
    fun start() {
        TestSchemas.drop(TestDatabase.current().dataSource(), SCHEMA)
        Db.exec("create schema spring_bound_session")
        Db.exec("create table spring_bound_session.app_rows (id uuid primary key, note text)")
        ctx = SpringCtx.start(proxied = false)
        svc = ctx.getBean(JoinedService::class.java)
        ds = ctx.getBean(DataSource::class.java)
        store = StoreOptions.builder(ds).databaseSchemaName(SCHEMA)
            // Marten's own retry rules: the default ones ask the test's pool for a session timeout at startup
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .registerDocumentType(BoundOrder::class.java)
            .document(BoundAccount::class.java) { it.useOptimisticConcurrency(true) }
            .events { it.addEventType(BoundPlaced::class.java).addEventType(BoundShipped::class.java) }
            .projections { it.add(BoundTallyProjection(), ProjectionLifecycle.LIVE) }
            .buildStore()
        store.storage.applyAllConfiguredChangesToDatabase()
        session = TransactionBoundSession(store)
        // the first use of each type's storage, so that no later count holds it
        svc.inTransaction { session.store(BoundOrder(), BoundAccount()); session.events.startStream(UUID.randomUUID(), BoundPlaced("warm-up")) }
    }

    @AfterAll
    fun stop() {
        store.close()
        ctx.close()
    }

    private fun orders(id: UUID) = Db.scalarLong("select count(*) from spring_bound_session.mt_doc_boundorder where id = ?", id)
    private fun events(stream: UUID) = Db.scalarLong("select count(*) from spring_bound_session.mt_events where stream_id = ?", stream)
    private fun appRows(id: UUID) = Db.scalarLong("select count(*) from spring_bound_session.app_rows where id = ?", id)
    private fun insertAppRow(id: UUID) = svc.jdbc.update("insert into spring_bound_session.app_rows values (?, 'caller work')", id)
    private fun rule(text: String) = Results.line("bound-session", "- $text")

    /** Round trips of [block], with the pool's connection used just before, so that the pool does not check it. */
    private fun roundTrips(block: () -> Unit): Int {
        svc.jdbc.queryForObject("select 1", Int::class.java)
        return WireCounter.forThisThread().use { wire -> block(); wire.roundTrips() }
    }

    private fun causes(e: Throwable): List<Throwable> = generateSequence(e) { it.cause }.toList()

    private fun synchronize(order: Int = Ordered.LOWEST_PRECEDENCE, before: () -> Unit = {}, after: () -> Unit = {}) =
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun getOrder() = order
            override fun beforeCommit(readOnly: Boolean) = before()
            override fun afterCommit() = after()
        })

    // ---- what the store's observer hears (#15) ----

    /** Every save in the transaction is handed over, the one at its end included; `committed` is the transaction's. */
    @Test
    fun a_flush_is_handed_over_to_the_transaction_and_committed_with_it() {
        val lines = ArrayList<String>()
        val observer = object : StoreObserver {
            override fun commandStarted(kind: CommandKind) { lines.add("started") }
            override fun commandHandedOver(kind: CommandKind, attempts: Int, elapsedNanos: Long) { lines.add("handed over") }
            override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) { lines.add("committed") }
            override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) { lines.add("failed") }
        }
        StoreOptions.builder(ds).databaseSchemaName(SCHEMA).observer(observer)
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .registerDocumentType(BoundOrder::class.java).buildStore().use { observed ->
                val bound = TransactionBoundSession(observed)
                svc.inTransaction {
                    bound.store(BoundOrder())
                    bound.saveChanges()
                    bound.store(BoundOrder())
                    lines.add("returning")
                }
                assertEquals(listOf("started", "handed over", "returning", "started", "handed over", "committed", "committed"), lines)
                lines.clear()
                val order = BoundOrder()
                assertThrows(IllegalStateException::class.java) {
                    svc.inTransaction { bound.store(order); bound.saveChanges(); error("the caller gives up") }
                }
                assertEquals(listOf("started", "handed over"), lines)
                assertEquals(0, orders(order.id))
            }
    }

    // ---- one flush, and the round trips ----

    @Test
    fun a_transaction_is_flushed_once_in_one_round_trip_and_the_commit_is_the_other() {
        val order = BoundOrder(customer = "ada")
        val stream = UUID.randomUUID()
        val count = roundTrips {
            svc.inTransaction {
                session.store(order)
                session.events.startStream(stream, BoundPlaced("ada"))
                session.events.append(UUID.randomUUID(), BoundPlaced("grace"))
                session.store(BoundOrder(), BoundAccount(balance = 3))
            }
        }
        assertEquals(2, count)
        assertEquals(1, orders(order.id)); assertEquals(1, events(stream))
        rule("Three documents and two streams queued in one `@Transactional` method: $count round trips, the flush and the commit. ✓")
    }

    @Test
    fun nothing_is_sent_before_the_commit() {
        val count = svc.inTransaction {
            session.store(BoundOrder())
            WireCounter.forThisThread().use { wire ->
                session.store(BoundOrder(), BoundOrder())
                session.events.startStream(UUID.randomUUID(), BoundPlaced("ada"))
                wire.roundTrips()
            }
        }
        assertEquals(0, count)
    }

    @Test
    fun a_transaction_that_only_reads_is_not_flushed_and_one_that_never_uses_the_session_costs_nothing() {
        val order = BoundOrder()
        svc.inTransaction { session.store(order) }
        assertEquals(2, roundTrips { svc.inTransaction { assertNotNull(session.load<BoundOrder>(order.id)) } }, "the load and the commit")
        assertEquals(0, roundTrips { svc.inTransaction { session.toString() } })
    }

    @Test
    fun a_batch_and_a_rollback_cost_what_they_send() {
        val order = BoundOrder()
        svc.inTransaction { session.store(order) }
        val batch = roundTrips {
            svc.inTransaction {
                val batch = session.createBatchQuery()
                val found = batch.load(BoundOrder::class.java, order.id)
                val state = batch.events.fetchStreamState(UUID.randomUUID())
                batch.execute()
                assertEquals(order, found.get()); assertNull(state.get())
            }
        }
        assertEquals(2, batch, "the batch and the commit")
        // queued work is dropped without a word to the server: nothing was sent, so there is nothing to roll back
        val rolledBack = roundTrips {
            assertThrows(IllegalStateException::class.java) { svc.inTransaction { session.store(BoundOrder()); error("the caller fails") } }
        }
        assertEquals(0, rolledBack)
        rule("A rolled back transaction with queued work sends nothing ($rolledBack round trips). ✓")
    }

    // ---- no flush before a query, and an explicit flush ----

    @Test
    fun a_query_does_not_flush_and_an_explicit_save_does() {
        val order = BoundOrder(customer = "ada")
        svc.inTransaction {
            session.store(order)
            assertNull(session.load<BoundOrder>(order.id), "queued, and not written")
            assertEquals(0, session.query<BoundOrder>("where d.id = ?", order.id).size)
            session.saveChanges()
            assertEquals(order, session.load<BoundOrder>(order.id), "the transaction's own write")
            assertEquals(0, orders(order.id), "and nobody else's yet")
        }
        assertEquals(1, orders(order.id))
        val count = roundTrips { svc.inTransaction { session.store(BoundOrder()); session.saveChanges(); session.store(BoundOrder()) } }
        assertEquals(3, count, "the explicit flush, the flush of the rest, the commit")
        assertEquals(2, roundTrips { svc.inTransaction { session.store(BoundOrder()); session.saveChanges() } }, "nothing left to flush")
    }

    @Test
    fun a_document_saved_in_the_middle_can_be_stored_again_at_its_new_version() {
        val account = BoundAccount(balance = 1)
        svc.inTransaction { session.store(account) }
        val first = account.version
        svc.inTransaction {
            account.balance = 2; session.store(account); session.saveChanges()
            assertNotSame(first, account.version)
            account.balance = 3; session.store(account)
        }
        val stored = svc.inTransaction { session.load<BoundAccount>(account.id)!! }
        assertEquals(3, stored.balance); assertEquals(stored.version, account.version)
    }

    @Test
    fun the_version_of_the_last_flush_reaches_the_document_after_the_commit() {
        val account = BoundAccount()
        var atCommit: UUID? = UUID.randomUUID()
        svc.inTransaction {
            session.store(account)
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun beforeCompletion() { atCommit = account.version }
            })
        }
        assertNull(atCommit); assertNotNull(account.version)
    }

    // ---- one session per transaction ----

    @Test
    fun each_transaction_has_a_session_of_its_own() {
        val outer = BoundOrder(customer = "outer")
        val inner = BoundOrder(customer = "inner")
        assertThrows(IllegalStateException::class.java) {
            svc.inTransaction {
                session.store(outer)
                session.correlationId = "outer"
                svc.requiresNew {
                    assertFalse(session.pendingChanges.hasOutstandingWork(), "a new transaction, a new session")
                    assertNull(session.correlationId)
                    session.store(inner)
                }
                assertEquals(1, orders(inner.id), "committed by its own transaction")
                assertEquals("outer", session.correlationId, "the outer session is back")
                assertEquals(listOf(outer), session.pendingChanges.updated())
                error("the outer transaction fails")
            }
        }
        assertEquals(0, orders(outer.id)); assertEquals(1, orders(inner.id))
        svc.inTransaction { assertFalse(session.pendingChanges.hasOutstandingWork()) }
        rule("`REQUIRES_NEW` has a session of its own: its order is committed (1) and the outer transaction's, rolled back, is not (0). ✓")
    }

    @Test
    fun it_is_the_transaction_of_jdbc_template_on_the_same_connection() {
        val row = UUID.randomUUID()
        val order = BoundOrder()
        svc.inTransaction {
            val template = svc.jdbc.queryForObject("select pg_backend_pid()", Int::class.java)
            assertEquals(template, session.query<Int>("select pg_backend_pid()").single())
            insertAppRow(row)
            assertEquals(1L, session.query<Long>("select count(*) from spring_bound_session.app_rows where id = ?", row).single())
            session.store(order)
            session.saveChanges()
            assertEquals(1L, svc.jdbc.queryForObject("select count(*) from spring_bound_session.mt_doc_boundorder where id = ?", Long::class.java, order.id))
        }
        assertThrows(IllegalStateException::class.java) {
            svc.inTransaction { session.store(BoundOrder(id = row)); session.saveChanges(); error("the caller fails after the flush") }
        }
        assertEquals(0, orders(row))
    }

    @Test
    fun the_settings_of_the_session_are_the_proxys() {
        val identity = TransactionBoundSession(store, SessionOptions.builder().tracking(DocumentTracking.IDENTITY_ONLY).build())
        val order = BoundOrder()
        svc.inTransaction {
            identity.store(order)
            assertSame(order, identity.load<BoundOrder>(order.id))
            assertFalse(session.pendingChanges.hasOutstandingWork(), "another proxy, another session of the same transaction")
        }
        assertEquals(1, orders(order.id))
        assertThrows(IllegalArgumentException::class.java) {
            TransactionBoundSession(store, SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build())
        }.also { assertTrue(it.message!!.contains("@Transactional(isolation"), it.message) }
        assertThrows(IllegalArgumentException::class.java) { JoinedSession.open(store, SessionOptions.DEFAULTS, SpringStartedTransactions(ctx.getBean(JdbcTransactionManager::class.java), ds)) }
    }

    // ---- outside a transaction ----

    @Test
    fun outside_a_transaction_every_call_throws() {
        val calls = listOf<() -> Any?>(
            { session.load<BoundOrder>(UUID.randomUUID()) }, { session.store(BoundOrder()) }, { session.saveChanges() }, { session.events },
            { session.pendingChanges }, { session.tenantId }, { session.createBatchQuery() }, { session.forTenant("a") },
        )
        for (call in calls) {
            val e = assertThrows(IllegalTransactionStateException::class.java) { call() }
            assertTrue(e.message!!.contains("@Transactional"), e.message)
        }
        assertSame(store, session.store); assertSame(store.serializer, session.serializer)
        session.close()
        assertTrue(session.toString().startsWith("TransactionBoundSession("))
    }

    @Test
    fun a_session_kept_beyond_its_transaction_is_closed() {
        val kept = svc.inTransaction { session.forTenant("another") }
        assertThrows(IllegalStateException::class.java) { kept.load<BoundOrder>(UUID.randomUUID()) }
        val closed = svc.inTransaction { session.close(); session.store(BoundOrder()); session.pendingChanges.hasOutstandingWork() }
        assertTrue(closed, "close() leaves the transaction's session open")
    }

    @Test
    fun a_transaction_on_another_data_source_is_refused() {
        val other = Db.dataSource(maxPool = 1)
        try {
            val transaction = TransactionTemplate(JdbcTransactionManager(other))
            val order = BoundOrder()
            assertThrows(IllegalTransactionStateException::class.java) { transaction.execute { session.store(order) } }
                .also { assertTrue(it.message!!.contains("not a transaction on the store's DataSource"), it.message) }
            // JdbcTemplate has put an autocommit connection of the store's DataSource on the thread: still no transaction
            assertThrows(IllegalTransactionStateException::class.java) {
                transaction.execute { svc.jdbc.queryForObject("select 1", Int::class.java); session.store(order) }
            }
            assertEquals(0, orders(order.id))
        } finally {
            (other as AutoCloseable).close()
        }
    }

    // ---- failures ----

    @Test
    fun a_failed_flush_fails_the_commit_and_undoes_the_callers_work() {
        val account = BoundAccount(balance = 1)
        svc.inTransaction { session.store(account) }
        val stale = account.copy(balance = 5)
        svc.inTransaction { account.balance = 2; session.store(account) }
        val row = UUID.randomUUID()
        val e = assertThrows(ConcurrencyException::class.java) { svc.inTransaction { insertAppRow(row); session.store(stale) } }
        assertEquals(0, appRows(row))
        assertEquals(2, svc.inTransaction { session.load<BoundAccount>(account.id)!!.balance })
        rule("A stale document fails the flush: the caller of the `@Transactional` method gets `${e.javaClass.simpleName}`, and its own row is rolled back. ✓")
    }

    @Test
    fun a_failed_save_that_the_caller_swallowed_still_fails_the_commit() {
        val account = BoundAccount(balance = 1)
        svc.inTransaction { session.store(account) }
        val stale = account.copy(balance = 5)
        svc.inTransaction { account.balance = 2; session.store(account) }
        val row = UUID.randomUUID()
        val e = assertThrows(UnexpectedRollbackException::class.java) {
            svc.inTransaction {
                insertAppRow(row)
                session.store(stale)
                assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
                session.ejectAllPendingChanges()
            }
        }
        assertNotNull(e)
        assertEquals(0, appRows(row))
    }

    @Test
    fun an_exception_spring_would_not_roll_back_for_rolls_back_too() {
        val row = UUID.randomUUID()
        val listener = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { throw SQLException("a listener's checked exception") }
        }
        val e = assertThrows(SessionFlushException::class.java) {
            svc.inTransaction { insertAppRow(row); session.listeners.add(listener); session.store(BoundOrder()) }
        }
        assertTrue(e.cause is SQLException)
        assertEquals(0, appRows(row))
        // Spring takes one of its own exceptions for a failed COMMIT, and would not roll back
        val springs = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { throw IllegalTransactionStateException("a listener's TransactionException") }
        }
        assertThrows(SessionFlushException::class.java) {
            svc.inTransaction { insertAppRow(row); session.listeners.add(springs); session.store(BoundOrder()) }
        }
        assertEquals(0, appRows(row))
    }

    @Test
    fun a_read_only_transaction_refuses_the_flush() {
        val order = BoundOrder()
        val readOnly = TransactionTemplate(ctx.getBean(JdbcTransactionManager::class.java)).also { it.isReadOnly = true }
        val e = assertThrows(Exception::class.java) { readOnly.execute { session.store(order) } }
        assertEquals("25006", causes(e).filterIsInstance<PSQLException>().first().sqlState)
        assertEquals(0, orders(order.id))
        svc.inTransaction { session.store(order) }
        assertEquals(order, readOnly.execute { session.load<BoundOrder>(order.id) })
    }

    // ---- listeners ----

    @Test
    fun listeners_hear_of_a_commit_after_the_real_one_and_never_of_a_rollback() {
        val order = BoundOrder()
        val seen = ArrayList<Long>()
        val listener = object : DocumentSessionListener {
            override fun afterCommit(session: DocumentSession, commit: ChangeSet) { seen += orders(order.id) + commit.updated().size }
        }
        svc.inTransaction { session.listeners.add(listener); session.store(order); session.saveChanges(); assertEquals(0, seen.size) }
        assertEquals(listOf(2L), seen, "the row was visible to another connection")
        assertThrows(IllegalStateException::class.java) {
            svc.inTransaction { session.listeners.add(listener); session.store(order); session.saveChanges(); error("rolled back") }
        }
        assertEquals(1, seen.size)
    }

    // ---- other callbacks of the transaction ----

    @Test
    fun a_before_commit_callback_ahead_of_the_flush_is_part_of_it() {
        val order = BoundOrder()
        val count = roundTrips {
            svc.inTransaction { session.store(BoundOrder()); synchronize(order = 0, before = { session.store(order) }) }
        }
        assertEquals(2, count); assertEquals(1, orders(order.id))
    }

    @Test
    fun a_write_after_the_flush_is_refused_and_fails_the_commit() {
        val first = BoundOrder()
        val e = assertThrows(IllegalStateException::class.java) {
            svc.inTransaction { session.store(first); synchronize(before = { session.store(BoundOrder()) }) }
        }
        assertTrue(e.message!!.contains("@Order"), e.message)
        assertEquals(0, orders(first.id))
    }

    @Test
    fun a_session_first_used_while_committing_never_loses_work_silently() {
        val order = BoundOrder()
        val row = UUID.randomUUID()
        val e = assertThrows(UnexpectedRollbackException::class.java) { svc.inTransaction { insertAppRow(row); synchronize(before = { session.store(order) }) } }
        assertEquals(0, orders(order.id)); assertEquals(0, appRows(row))
        // the same callback with a save of its own is fine
        svc.inTransaction { synchronize(before = { session.store(order); session.saveChanges() }) }
        assertEquals(1, orders(order.id))
        rule("A `beforeCommit` callback that opens the session too late fails the commit with `${e.javaClass.simpleName}`, and the reason is logged; with `saveChanges()` it is stored. ✓")
    }

    @Test
    fun an_event_added_to_a_handle_after_the_flush_is_refused() {
        val stream = UUID.randomUUID()
        svc.inTransaction { session.events.startStream(stream, BoundPlaced("ada")) }
        assertThrows(IllegalStateException::class.java) {
            svc.inTransaction {
                val handle = session.events.fetchForWriting(BoundTally::class.java, stream)
                handle.appendOne(BoundShipped("one"))
                synchronize(before = { handle.appendOne(BoundShipped("two")) })
            }
        }
        assertEquals(1, events(stream))
        svc.inTransaction { session.events.fetchForWriting(BoundTally::class.java, stream).appendOne(BoundShipped("one")) }
        assertEquals(2, events(stream))
    }

    @Test
    fun a_write_after_the_commit_is_refused_and_a_new_transaction_takes_it() {
        val order = BoundOrder()
        var refused: Throwable? = null
        svc.inTransaction {
            session.store(BoundOrder())
            synchronize(after = {
                refused = runCatching { session.store(order) }.exceptionOrNull()
                svc.requiresNew { session.store(order) }
            })
        }
        assertTrue(refused is IllegalStateException, "got $refused")
        assertEquals(1, orders(order.id))
    }

    // ---- PROPAGATION_NESTED ----

    @Test
    fun a_nested_rollback_drops_what_the_nested_scope_queued() {
        val kept = BoundOrder(); val dropped = BoundOrder(); val later = BoundOrder()
        val stream = UUID.randomUUID(); val nestedStream = UUID.randomUUID()
        svc.inTransaction {
            session.store(kept)
            session.events.startStream(stream, BoundPlaced("ada"))
            assertThrows(IllegalStateException::class.java) {
                svc.nested { session.store(dropped); session.events.startStream(nestedStream, BoundPlaced("eve")); error("nested") }
            }
            svc.nested { session.store(later) }
        }
        assertEquals(listOf(1L, 0L, 1L), listOf(orders(kept.id), orders(dropped.id), orders(later.id)))
        assertEquals(1, events(stream)); assertEquals(0, events(nestedStream))
    }

    @Test
    fun a_nested_rollback_of_a_session_opened_inside_it_leaves_nothing() {
        val dropped = BoundOrder(); val later = BoundOrder()
        svc.inTransaction {
            assertThrows(IllegalStateException::class.java) { svc.nested { session.store(dropped); session.saveChanges(); session.store(dropped); error("nested") } }
            assertFalse(session.pendingChanges.hasOutstandingWork())
            session.store(later)
        }
        assertEquals(0, orders(dropped.id)); assertEquals(1, orders(later.id))
    }

    @Test
    fun a_nested_rollback_that_undid_the_outer_work_dooms_the_transaction() {
        val outer = BoundOrder()
        val row = UUID.randomUUID()
        val e = assertThrows(SessionFlushException::class.java) {
            svc.inTransaction {
                insertAppRow(row)
                session.store(outer)
                assertThrows(IllegalStateException::class.java) { svc.nested { session.saveChanges(); error("nested") } }
            }
        }
        assertTrue(e.message!!.contains("before starting a nested transaction"), e.message)
        assertEquals(0, appRows(row))
        // saved first, the outer work is safe
        svc.inTransaction {
            session.store(outer); session.saveChanges()
            assertThrows(IllegalStateException::class.java) { svc.nested { session.store(BoundOrder()); session.saveChanges(); error("nested") } }
        }
        assertEquals(1, orders(outer.id))
        // events added to a stream the outer scope had begun cannot be taken out again
        assertThrows(SessionFlushException::class.java) {
            val stream = UUID.randomUUID()
            svc.inTransaction {
                session.events.startStream(stream, BoundPlaced("ada"))
                assertThrows(IllegalStateException::class.java) { svc.nested { session.events.append(stream, BoundShipped("ups")); error("nested") } }
            }
        }
    }

    /** The session remembers the aggregate and the events of a fetch for writing (#48), and a savepoint takes them back. */
    @Test
    fun after_a_nested_rollback_the_latest_aggregate_has_none_of_the_nested_events() {
        val stream = UUID.randomUUID()
        svc.inTransaction { session.events.startStream(stream, BoundPlaced("ada"), BoundShipped("ups")) }
        for (saved in listOf(false, true)) svc.inTransaction {
            assertThrows(IllegalStateException::class.java) {
                svc.nested {
                    session.events.fetchForWriting(BoundTally::class.java, stream).appendOne(BoundShipped("dhl"))
                    if (saved) session.saveChanges()
                    assertEquals(BoundTally(2), session.events.fetchLatest(BoundTally::class.java, stream), "inside the scope, saved: $saved")
                    // a second handle, which nothing has read through yet
                    session.events.fetchForWriting(BoundTally::class.java, stream).appendOne(BoundShipped("post"))
                    error("nested")
                }
            }
            assertEquals(BoundTally(1), session.events.fetchLatest(BoundTally::class.java, stream), "after the rollback, saved: $saved")
        }
        assertEquals(2, events(stream))
    }

    /** The transaction is the framework's to commit, after the save, so nobody can say yet that the aggregate is stored. */
    @Test
    fun an_aggregate_fetched_in_a_frameworks_transaction_is_taken_from_the_write_cache_and_never_put_back() {
        val cache = CountingWriteCache()
        val cached = StoreOptions.builder(ds).databaseSchemaName(SCHEMA)
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .events { it.addEventType(BoundPlaced::class.java).addEventType(BoundShipped::class.java).cacheAggregatesForWriting(BoundTally::class.java).aggregateWriteCache(cache) }
            .projections { it.add(BoundTallyProjection(), ProjectionLifecycle.LIVE) }
            .buildStore()
        cached.use { store ->
            val bound = TransactionBoundSession(store)
            val stream = UUID.randomUUID()
            svc.inTransaction { bound.events.startStream(stream, BoundPlaced("ada")) }
            // the store's own transaction: the aggregate goes to the cache
            store.lightweightSession().use { own -> own.events.fetchForWriting(BoundTally::class.java, stream).appendOne(BoundShipped("ups")); own.saveChanges() }
            assertEquals(1, cache.size)
            svc.inTransaction {
                val handle = bound.events.fetchForWriting(BoundTally::class.java, stream)
                assertEquals(BoundTally(1), handle.aggregate())
                handle.appendOne(BoundShipped("dhl"))
            }
            assertEquals(0, cache.size, "taken by the fetch, and not put back by a save somebody else commits")
            svc.inTransaction { assertEquals(BoundTally(2), bound.events.fetchForWriting(BoundTally::class.java, stream).aggregate()) }
            assertEquals(0, cache.size, "nor by one with nothing to write")
        }
    }

    @Test
    fun a_failed_save_inside_a_nested_scope_leaves_the_outer_transaction_whole() {
        val account = BoundAccount(balance = 1)
        svc.inTransaction { session.store(account) }
        val stale = account.copy(balance = 5)
        svc.inTransaction { account.balance = 2; session.store(account) }
        val outer = BoundOrder()
        val told = ArrayList<Int>()
        svc.inTransaction {
            session.listeners.add(object : DocumentSessionListener {
                override fun afterCommit(session: DocumentSession, commit: ChangeSet) { told += commit.updated().size }
            })
            session.store(outer)
            session.saveChanges()
            assertThrows(ConcurrencyException::class.java) { svc.nested { session.store(BoundOrder()); session.saveChanges(); session.store(stale); session.saveChanges() } }
        }
        assertEquals(1, orders(outer.id))
        assertEquals(listOf(1), told, "nothing is said of the save the savepoint undid")
    }

    private companion object { const val SCHEMA = "spring_bound_session" }
}
