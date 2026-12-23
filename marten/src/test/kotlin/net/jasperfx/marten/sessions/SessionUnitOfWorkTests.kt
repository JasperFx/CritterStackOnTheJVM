package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.WireCounter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * The unit of work of a session (#33): `saveChanges()` is one composite in one round trip, a batched query is one
 * round trip, both counted on the wire, and what may be queued. The store runs over ONE connection
 * ([SingleConnectionDataSource]), so the counts are the session's own traffic, and a session that held the connection
 * between calls would fail the next call.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SessionUnitOfWorkTests : StoreContext<UnitOfWorkSessions>(UnitOfWorkSessions::class.java) {
    private val connection get() = fixture.connection

    /** A custom operation, as an outbox would queue one: Marten's `QueueOperation`. */
    private inner class RenameTarget(val id: UUID, val name: String) : StorageOperation {
        var affected = -1L
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("update ").appendIdentifier(fixture.targetsTable).append(" set data = jsonb_set(data, '{name}', to_jsonb(")
                .appendParameter(name).append("::text)) where id = ").appendParameter(id)
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) { affected = result.updateCount }
    }

    @Test
    fun saveChanges_with_several_pending_operations_is_one_composite_in_one_round_trip() {
        val first = Target(name = "first"); val second = Target(name = "second"); val invoice = Invoice(total = 7)
        fixture.seed(Target(name = "warm-up")) // the store's first use checks its schema, on its own connections
        store.lightweightSession().use { session ->
            session.storeDocument(first)
            session.storeDocument(second)
            session.storeDocument(invoice)
            val rename = RenameTarget(first.id, "renamed")
            session.queueOperation(rename)
            session.queueSqlCommand("update sessions_uow.mt_doc_invoice set data = jsonb_set(data, '{total}', to_jsonb(?)) where id = ?", 99, invoice.id)
            assertEquals(5, session.pendingChanges.operations().size)

            WireCounter().use { wire ->
                session.saveChanges()
                // pgJDBC sends BEGIN with the composite, so the unit of work is ONE round trip; the COMMIT is the second
                assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(1L, rename.affected, "the operation saw its own statement's count")
            assertEquals(1, session.requestCount, "one request: commits are not counted")
            assertFalse(session.pendingChanges.hasOutstandingWork())
            assertFalse(connection.isCheckedOut, "a read-committed session holds nothing between calls")
        }
        store.querySession().use { query ->
            assertEquals("renamed", query.load<Target>(first.id)!!.name)
            assertEquals("second", query.load<Target>(second.id)!!.name)
            assertEquals(99, query.load<Invoice>(invoice.id)!!.total)
        }
    }

    @Test
    fun the_round_trips_do_not_grow_with_the_number_of_operations() {
        store.lightweightSession().use { session ->
            repeat(40) { session.storeDocument(Target(name = "bulk-$it")) }
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(2, wire.roundTrips(), "forty operations, still one composite and the COMMIT")
            }
        }
    }

    @Test
    fun saveChanges_with_nothing_pending_makes_no_round_trip() {
        store.lightweightSession().use { session ->
            val before = connection.checkouts()
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(0, wire.roundTrips())
            }
            assertEquals(before, connection.checkouts(), "no connection was asked for")
            assertEquals(0, session.requestCount)
        }
    }

    @Test
    fun a_batched_query_is_one_round_trip() {
        val a = Target(name = "a"); val b = Target(name = "b"); val c = Target(name = "c"); val invoice = Invoice(total = 3)
        fixture.seed(a, b, c, invoice)
        store.querySession().use { session ->
            val batch = session.createBatchQuery()
            val loadedA = batch.load<Target>(a.id)
            val missing = batch.load<Target>(UUID.randomUUID())
            val many = batch.loadMany<Target>(listOf(b.id, c.id, UUID.randomUUID()))
            val loadedInvoice = batch.load<Invoice>(invoice.id)

            // a handle is readable only after execute(): reading earlier fails at once
            assertFalse(loadedA.isReady)
            assertThrows(IllegalStateException::class.java) { loadedA.get() }

            WireCounter().use { wire ->
                batch.execute()
                assertEquals(1, wire.roundTrips(), "four reads, one composite:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals("a", loadedA.get()!!.name)
            assertNull(missing.get())
            assertEquals(setOf("b", "c"), many.get().map { it.name }.toSet())
            assertEquals(3, loadedInvoice.get()!!.total)
            assertEquals(1, session.requestCount)
            assertFalse(connection.isCheckedOut)

            // a batch runs once
            assertThrows(IllegalStateException::class.java) { batch.execute() }
            assertThrows(IllegalStateException::class.java) { batch.load<Target>(a.id) }
        }
    }

    @Test
    fun any_query_handler_joins_a_batch_which_is_the_seam_for_the_event_reads() {
        val a = Target(name = "seam"); fixture.seed(a)
        store.querySession().use { session ->
            val batch = session.createBatchQuery() as QueryBatchImpl
            val loaded = batch.load(Target::class.java, a.id)
            val count = batch.query(object : net.jasperfx.weasel.QueryHandler<Long> {
                override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").appendIdentifier(fixture.targetsTable) }
                override fun handle(rs: java.sql.ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
            })
            WireCounter().use { wire ->
                batch.execute()
                assertEquals(1, wire.roundTrips())
            }
            assertEquals("seam", loaded.get()!!.name)
            assertTrue(count.get()!! >= 1)
        }
    }

    @Test
    fun load_and_loadMany_are_one_round_trip_each() {
        val a = Target(name = "one"); val b = Target(name = "two"); fixture.seed(a, b)
        store.querySession().use { session ->
            WireCounter().use { wire ->
                assertEquals("one", session.load<Target>(a.id)!!.name)
                assertEquals(1, wire.roundTrips())
                wire.reset()
                assertEquals(2, session.loadMany<Target>(listOf(a.id, b.id)).size)
                assertEquals(1, wire.roundTrips())
                wire.reset()
                assertTrue(session.loadMany<Target>(emptyList<UUID>()).isEmpty())
                assertEquals(0, wire.roundTrips(), "nothing to ask for")
            }
            assertNull(session.load<Target>(UUID.randomUUID()))
            assertEquals(3, session.requestCount)
        }
    }

    @Test
    fun a_queued_sql_command_is_one_statement_with_every_value_bound() {
        val target = Target(name = "before"); fixture.seed(target)
        val hostile = "x'); drop table sessions_uow.mt_doc_target; --"
        store.lightweightSession().use { session ->
            // Marten's QueueSqlCommand rules: a trailing semicolon is dropped, a second statement is refused
            assertThrows(IllegalArgumentException::class.java) { session.queueSqlCommand("select 1; select 2") }
            assertThrows(IllegalArgumentException::class.java) { session.queueSqlCommand("  ;  ") }
            session.queueSqlCommand("update sessions_uow.mt_doc_target set data = jsonb_set(data, '{name}', to_jsonb(?::text)) where id = ?;", hostile, target.id)
            session.saveChanges()
        }
        store.querySession().use { assertEquals(hostile, it.load<Target>(target.id)!!.name, "the value was bound, never written into the SQL") }

        // another placeholder, for SQL that uses ? itself (the jsonb operators)
        store.lightweightSession().use { session ->
            session.queueSqlCommand('^', "update sessions_uow.mt_doc_target set data = jsonb_set(data, '{number}', to_jsonb(^)) where data ? 'name' and id = ^", 42, target.id)
            // a null is bound without a type, so the SQL gives it one where PostgreSQL cannot tell
            session.queueSqlCommand("update sessions_uow.mt_doc_target set data = data where id = ? and ?::text is null and ?", target.id, null, true)
            session.saveChanges()
        }
        store.querySession().use { assertEquals(42, it.load<Target>(target.id)!!.number) }
    }

    @Test
    fun a_failed_save_commits_nothing_and_keeps_the_pending_work() {
        val kept = Target(name = "never-written")
        store.lightweightSession().use { session ->
            session.storeDocument(kept)
            session.queueSqlCommand("select 1 / ?", 0)
            val failure = assertThrows(CommandException::class.java) { session.saveChanges() }
            assertTrue(failure.message!!.contains("division by zero"), failure.message)
            assertFalse(connection.isCheckedOut, "the failed attempt gave its connection back")
            assertNull(fixture.json(fixture.targetsTable, kept.id), "the whole unit of work was rolled back")
            assertEquals(2, session.pendingChanges.operations().size, "the pending work is still there")

            // Marten's EjectAllPendingChanges: drop it all, and the next save has nothing to do
            session.ejectAllPendingChanges()
            assertFalse(session.pendingChanges.hasOutstandingWork())
            session.saveChanges()
        }
        assertNull(fixture.json(fixture.targetsTable, kept.id))

        // or drop what failed and save the rest: the kept operation is written again from the document
        store.lightweightSession().use { session ->
            session.storeDocument(kept)
            session.queueSqlCommand("select 1 / ?", 0)
            assertThrows(CommandException::class.java) { session.saveChanges() }
            kept.name = "written-on-the-second-save"
            session.ejectAllPendingChanges()
            session.storeDocument(kept)
            session.saveChanges()
        }
        assertTrue(fixture.json(fixture.targetsTable, kept.id)!!.contains("written-on-the-second-save"))
    }

    @Test
    fun pending_changes_report_what_a_save_would_write() {
        store.lightweightSession().use { session ->
            val target = Target(name = "pending"); val invoice = Invoice(total = 1)
            assertFalse(session.pendingChanges.hasOutstandingWork())
            session.storeDocument(target)
            session.storeDocument(invoice)
            session.queueSqlCommand("select 1")
            val pending = session.pendingChanges
            assertTrue(pending.hasOutstandingWork())
            assertEquals(3, pending.operations().size)
            assertEquals(listOf<Any>(target, invoice), pending.updated())
            assertTrue(pending.inserted().isEmpty() && pending.deleted().isEmpty())
            assertEquals(1, pending.operationsFor(Target::class.java).size)
            assertEquals(1, pending.operationsFor(Invoice::class.java).size)
            assertThrows(UnsupportedOperationException::class.java) { (pending.operations() as MutableList<StorageOperation>).clear() }
            // a snapshot: what is queued afterwards is not in it
            session.queueSqlCommand("select 2")
            assertEquals(3, pending.operations().size)
            assertEquals(4, session.pendingChanges.operations().size)
        }
    }

    @Test
    fun one_save_writes_the_work_of_every_tenant_session_in_one_composite() {
        val mine = TenantNote(text = "mine"); val theirs = TenantNote(text = "theirs")
        store.lightweightSession("alpha").use { session ->
            val other = session.forTenant("beta")
            session.storeDocument(mine)
            other.storeDocument(theirs)
            assertEquals(2, session.pendingChanges.operations().size, "the tenant session shares its parent's unit of work")
            WireCounter().use { wire ->
                other.saveChanges()
                assertEquals(2, wire.roundTrips(), "one composite for both tenants, and the COMMIT")
            }
            other.close() // closing a tenant session does nothing
            assertEquals("mine", session.load<TenantNote>(mine.id)!!.text)
            assertNull(session.load<TenantNote>(theirs.id), "a conjoined document belongs to its tenant")
            assertEquals("theirs", other.load<TenantNote>(theirs.id)!!.text)
        }
    }

    @Test
    fun the_composite_is_logged_at_debug_without_its_values() {
        val logger = Logger.getLogger(DocumentStore.SQL_LOGGER_NAME)
        val records = ArrayList<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { records.add(record) }
            override fun flush() {}
            override fun close() {}
        }
        val oldLevel = logger.level
        logger.level = Level.FINE; handler.level = Level.ALL; logger.addHandler(handler); logger.useParentHandlers = false
        try {
            store.lightweightSession().use { session ->
                session.queueSqlCommand("select ?::text", "a-secret-value")
                session.saveChanges()
            }
        } finally {
            logger.removeHandler(handler); logger.level = oldLevel; logger.useParentHandlers = true
        }
        val text = records.joinToString("\n") { it.message }
        assertTrue(text.contains("select ?::text"), text)
        assertFalse(text.contains("a-secret-value"), "bound values are never logged")
        assertNotNull(records.firstOrNull { it.level == Level.FINE })
    }
}

/**
 * The shared store of [SessionUnitOfWorkTests], over ONE connection, so that what is counted on the wire is the
 * session's own traffic.
 */
class UnitOfWorkSessions : SessionsFixture("sessions_uow") {
    internal val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun close() {
        super.close()
        connection.close()
    }
}
