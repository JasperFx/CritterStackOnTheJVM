package net.jasperfx.marten.sessions

import net.jasperfx.documents.DocumentChangeSet
import net.jasperfx.documents.DocumentCommitListener
import net.jasperfx.documents.DocumentSaveListener
import net.jasperfx.documents.DocumentSessionOperations
import net.jasperfx.marten.ChangeSet
import net.jasperfx.marten.CorrelationSource
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.CommandException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * Listeners and the correlation interface (#33). Marten's `document_session_listener_tests` for the two callbacks
 * the JVM has (before-save, after-commit), store-wide and per session, and JasperFx's `IDocumentCommitListener`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SessionListenerTests : StoreContext<ListenerSessions>(ListenerSessions::class.java) {
    private val calls get() = fixture.calls
    private val storeWide get() = fixture.storeWide

    private fun Recording(name: String) = RecordingListener(calls, name)

    @Test
    fun before_save_and_after_commit_run_once_each_store_listeners_first() {
        val own = Recording("session")
        val added = Recording("added")
        val target = Target(name = "listened")
        store.lightweightSession(SessionOptions.builder().listener(own).build()).use { session ->
            session.listeners.add(added)
            assertEquals(listOf<DocumentSessionListener>(storeWide, own, added), session.listeners)
            session.storeDocument(target)
            session.queueSqlCommand("select 1")
            calls.clear()
            session.saveChanges()
            assertEquals(listOf("store:before", "session:before", "added:before", "store:after", "session:after", "added:after"), calls)
            assertSame(session, own.lastSession)
            val commit = own.lastCommit!!
            assertEquals(listOf<Any>(target), commit.updated())
            assertTrue(commit.inserted().isEmpty() && commit.deleted().isEmpty())
            assertEquals(2, commit.operations().size)
        }
    }

    @Test
    fun nothing_pending_calls_no_listener() {
        store.lightweightSession().use { session ->
            calls.clear()
            session.saveChanges()
            assertTrue(calls.isEmpty(), calls.toString())
        }
    }

    @Test
    fun a_failed_save_never_fires_after_commit() {
        store.lightweightSession().use { session ->
            session.queueSqlCommand("select 1 / ?", 0)
            calls.clear()
            assertThrows(CommandException::class.java) { session.saveChanges() }
            assertEquals(listOf("store:before"), calls)
        }
    }

    @Test
    fun a_before_save_listener_may_queue_work_and_its_exception_stops_the_save() {
        val target = Target(name = "added-by-a-listener")
        val adding = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { session.storeDocument(target) }
        }
        store.lightweightSession(SessionOptions.builder().listener(adding).build()).use { session ->
            session.queueSqlCommand("select 1")
            session.saveChanges()
            assertEquals("added-by-a-listener", session.load(Target::class.java, target.id)!!.name)
        }

        val refusing = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { throw IllegalStateException("not today") }
        }
        val never = Target(name = "never")
        store.lightweightSession(SessionOptions.builder().listener(refusing).build()).use { session ->
            session.storeDocument(never)
            calls.clear()
            assertEquals("not today", assertThrows(IllegalStateException::class.java) { session.saveChanges() }.message)
            assertEquals(listOf("store:before"), calls, "no after-commit: nothing was sent")
            assertTrue(session.pendingChanges.hasOutstandingWork(), "the pending work is kept")
        }
        assertNull(fixture.json(fixture.targetsTable, never.id))
    }

    @Test
    fun an_after_commit_exception_reaches_the_caller_but_the_commit_stands() {
        val throwing = object : DocumentSessionListener {
            override fun afterCommit(session: DocumentSession, commit: ChangeSet) { throw IllegalStateException("after the fact") }
        }
        val target = Target(name = "committed-anyway")
        store.lightweightSession(SessionOptions.builder().listener(throwing).build()).use { session ->
            session.storeDocument(target)
            assertThrows(IllegalStateException::class.java) { session.saveChanges() }
            assertTrue(!session.pendingChanges.hasOutstandingWork(), "the unit of work is clean: it committed")
        }
        assertTrue(fixture.json(fixture.targetsTable, target.id)!!.contains("committed-anyway"))
    }

    @Test
    fun a_tenant_sessions_save_calls_the_listeners_with_the_session_it_came_from() {
        val own = Recording("session")
        store.lightweightSession(SessionOptions.builder().tenantId("alpha").listener(own).build()).use { session ->
            val beta = session.forTenant("beta")
            beta.storeDocument(TenantNote(text = "beta's"))
            beta.saveChanges()
            assertSame(session, own.lastSession)
            assertSame(session.listeners, beta.listeners)
        }
    }

    @Test
    fun jasperfx_commit_and_save_listeners_run_with_the_stores_own() {
        val seen = ArrayList<String>()
        val commitOnly = DocumentCommitListener { _, commit -> seen += "commit:${commit.updated().size}" }
        val saveToo = object : DocumentSaveListener {
            override fun beforeSaveChanges(session: DocumentSessionOperations) { seen += "save:before" }
            override fun afterCommit(session: DocumentSessionOperations, commit: DocumentChangeSet) { seen += "save:after:${commit.updated().size}" }
        }
        val agnostic = sessionStore("sessions_listeners") { it.commitListener(commitOnly).commitListener(saveToo) }
        agnostic.lightweightSession().use { session ->
            // and one registered on the session through the store-agnostic interface
            (session as DocumentSessionOperations).addSaveListener(object : DocumentSaveListener {
                override fun beforeSaveChanges(session: DocumentSessionOperations) { seen += "added:before" }
                override fun afterCommit(session: DocumentSessionOperations, commit: DocumentChangeSet) { seen += "added:after" }
            })
            session.storeDocument(Target(name = "agnostic"))
            session.saveChanges()
        }
        assertEquals(listOf("save:before", "added:before", "commit:1", "save:after:1", "added:after"), seen)
    }

    @Test
    fun a_new_session_asks_the_correlation_source_and_a_value_the_caller_sets_wins() {
        // the default returns nothing
        StoreOptions.builder(NoDatabase).buildStore().lightweightSession().use {
            assertNull(it.correlationId); assertNull(it.causationId)
        }
        var asked = 0
        val source = object : CorrelationSource {
            override fun correlationId(): String { asked++; return "trace-$asked" }
            override fun causationId(): String = "span-$asked"
        }
        val traced = StoreOptions.builder(NoDatabase).correlationSource(source).buildStore()
        traced.lightweightSession().use { session ->
            assertEquals("trace-1", session.correlationId)
            assertEquals("span-1", session.causationId)
            assertEquals("trace-1", session.correlationId, "asked once, when the session was opened")
            session.correlationId = "mine"
            session.causationId = null
            assertEquals("mine", session.correlationId)
            assertNull(session.causationId)
            assertEquals("mine", session.forTenant("other").correlationId, "a tenant session shares it")
        }
        traced.querySession().use { assertEquals("trace-2", it.correlationId) }
        // a source that implements only one of the two
        val half = StoreOptions.builder(NoDatabase).correlationSource(object : CorrelationSource {
            override fun correlationId(): String = "only-this"
        }).buildStore()
        half.lightweightSession().use { assertEquals("only-this", it.correlationId); assertNull(it.causationId) }
    }
}

/** A listener that writes what it was told to a list the test reads. */
internal class RecordingListener(private val calls: MutableList<String>, val name: String) : DocumentSessionListener {
    var lastSession: DocumentSession? = null
    var lastCommit: ChangeSet? = null
    override fun beforeSaveChanges(session: DocumentSession) { calls += "$name:before"; lastSession = session }
    override fun afterCommit(session: DocumentSession, commit: ChangeSet) { calls += "$name:after"; lastSession = session; lastCommit = commit }
}

/** The shared store of [SessionListenerTests], with one store-wide listener. */
class ListenerSessions : SessionsFixture("sessions_listeners") {
    internal val calls = ArrayList<String>()
    internal val storeWide = RecordingListener(calls, "store")

    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.listener(storeWide)
    }
}
