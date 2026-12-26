package net.jasperfx.critterstack.spring

import jakarta.persistence.EntityManager
import net.jasperfx.ConcurrencyException
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.WriteRetryRuleSet
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import javax.sql.DataSource

/**
 * Mode C's [TransactionBoundSession] (#11) under `JpaTransactionManager`, which every Spring Boot JPA application has:
 * the rules that depend on the transaction manager. The others are in [TransactionBoundSessionTests].
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JpaBoundSessionTests {
    private lateinit var ctx: ConfigurableApplicationContext
    private lateinit var svc: JoinedService
    private lateinit var store: DocumentStore
    private lateinit var session: TransactionBoundSession
    private lateinit var em: EntityManager

    @BeforeAll
    fun start() {
        TestSchemas.drop(TestDatabase.current().dataSource(), SCHEMA)
        AppEntry.createTable()
        ctx = JpaCtx.start()
        svc = ctx.getBean(JoinedService::class.java)
        em = JpaCtx.entityManager(ctx)
        store = StoreOptions.builder(ctx.getBean(DataSource::class.java)).databaseSchemaName(SCHEMA)
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .registerDocumentType(BoundOrder::class.java)
            .document(BoundAccount::class.java) { it.useOptimisticConcurrency(true) }
            .buildStore()
        store.storage.applyAllConfiguredChangesToDatabase()
        session = TransactionBoundSession(store)
        svc.inTransaction { session.store(BoundOrder(), BoundAccount()) }
    }

    @AfterAll
    fun stop() {
        store.close()
        ctx.close()
    }

    private fun orders(id: UUID) = Db.scalarLong("select count(*) from spring_bound_jpa.mt_doc_boundorder where id = ?", id)
    private fun entries(id: UUID) = Db.scalarLong("select count(*) from spring_jpa.app_entry where id = ?", id)
    private fun entity(id: UUID) = em.persist(AppEntry(id, id, "bound-$id"))
    private fun rule(text: String) = Results.line("bound-session-jpa", "- $text")

    /** An account at its second version, and a copy still at its first. */
    private fun stale(): BoundAccount {
        val account = BoundAccount(balance = 1)
        svc.inTransaction { session.store(account) }
        val stale = account.copy(balance = 5)
        svc.inTransaction { account.balance = 2; session.store(account) }
        return stale
    }

    @Test
    fun documents_and_entities_commit_together() {
        val order = BoundOrder(customer = "both"); val id = UUID.randomUUID()
        svc.inTransaction { session.store(order); entity(id) }
        assertEquals(1, orders(order.id)); assertEquals(1, entries(id))

        val undone = BoundOrder(); val undoneId = UUID.randomUUID()
        assertThrows(IllegalStateException::class.java) {
            svc.inTransaction { session.store(undone); entity(undoneId); session.saveChanges(); em.flush(); throw IllegalStateException("the caller refuses") }
        }
        assertEquals(0, orders(undone.id)); assertEquals(0, entries(undoneId))
    }

    @Test
    fun the_flush_is_one_round_trip_and_the_commit_the_other() {
        svc.jdbc.queryForObject("select 1", Int::class.java)
        val counter = WireCounter.forThisThread()
        svc.inTransaction { session.store(BoundOrder(), BoundOrder(), BoundAccount()) }
        assertEquals(2, counter.roundTrips())
        rule("Three documents in one `@Transactional` method under `JpaTransactionManager`: 2 round trips, the flush and the commit.")
    }

    @Test
    fun a_failed_flush_fails_the_commit_and_undoes_the_entities() {
        val stale = stale(); val id = UUID.randomUUID()
        assertThrows(ConcurrencyException::class.java) { svc.inTransaction { entity(id); em.flush(); session.store(stale) } }
        assertEquals(0, entries(id))
        rule("A stale document fails the flush: the caller gets the `ConcurrencyException`, and the entity is rolled back.")
    }

    @Test
    fun a_failed_save_that_the_caller_swallowed_still_fails_the_commit() {
        val stale = stale(); val id = UUID.randomUUID(); val order = BoundOrder()
        val e = assertThrows(SessionFlushException::class.java) {
            svc.inTransaction {
                entity(id); em.flush()
                session.store(order); session.saveChanges()
                session.store(stale)
                assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
                session.ejectAllPendingChanges()
            }
        }
        assertInstanceOf(ConcurrencyException::class.java, e.cause)
        assertEquals(0, entries(id)); assertEquals(0, orders(order.id))
        rule("A failed `saveChanges()` the caller swallowed: the commit fails with `${e.javaClass.simpleName}` around the `${e.cause!!.javaClass.simpleName}`, 0 rows.")
    }

    @Test
    fun an_exception_spring_would_not_roll_back_for_rolls_back_too() {
        val id = UUID.randomUUID(); val order = BoundOrder()
        val refusing = TransactionBoundSession(store, SessionOptions.builder().listener(object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { throw IllegalTransactionStateException("a listener's TransactionException") }
        }).build())
        assertThrows(SessionFlushException::class.java) { svc.inTransaction { entity(id); em.flush(); refusing.store(order) } }
        assertEquals(0, entries(id)); assertEquals(0, orders(order.id))
    }

    /** The one case with no exception: the transaction manager never learns why the server rolled back. Logged as an ERROR. */
    @Test
    fun a_session_first_used_while_committing_stores_nothing_and_neither_does_the_rest() {
        val id = UUID.randomUUID(); val order = BoundOrder()
        val e = runCatching {
            svc.inTransaction {
                entity(id); em.flush()
                TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                    override fun beforeCommit(readOnly: Boolean) = session.store(order)
                })
            }
        }.exceptionOrNull()
        assertNull(e)
        assertEquals(0, entries(id)); assertEquals(0, orders(order.id))
        rule("A `beforeCommit` callback that opens the session too late: everything is rolled back, the caller's commit ${if (e == null) "SUCCEEDED" else "failed with ${e.javaClass.simpleName}"}, and the reason is logged.")
    }

    private companion object { const val SCHEMA = "spring_bound_jpa" }
}
