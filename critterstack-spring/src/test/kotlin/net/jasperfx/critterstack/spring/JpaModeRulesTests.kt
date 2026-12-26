package net.jasperfx.critterstack.spring

import net.jasperfx.critterstack.spring.testing.FaultMatrix
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.testing.Accounts
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.PGConnection
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.UnexpectedRollbackException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import javax.sql.DataSource

/**
 * Issue #14: what holds when a JPA application's `JpaTransactionManager` runs the store's transaction, beside the
 * fault matrix ([JpaFaultMatrixTests]). No toxics, so it runs with every check.
 */
class JpaModeRulesTests {
    companion object {
        lateinit var jpa: ConfigurableApplicationContext
        lateinit var jdbc: ConfigurableApplicationContext
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); AppEntry.createTable()
            jpa = JpaCtx.start(); jdbc = SpringCtx.start()
            direct = Db.dataSource(maxPool = 4)
        }

        @JvmStatic @AfterAll fun stop() { jpa.close(); jdbc.close(); (direct as AutoCloseable).close() }
        private fun rule(text: String) = Results.line("s2-jpa-rules", "- $text")
    }

    private fun newStream() = UUID.randomUUID().also { PipelineStore.pipeline(direct).handle(Accounts, Accounts.Open(it)) }
    private fun deposits(stream: UUID) = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'deposited'", stream)
    private fun entries(stream: UUID) = Db.scalarLong("select count(*) from spring_jpa.app_entry where stream_id = ?", stream)

    @Test
    fun the_store_and_the_entity_manager_share_one_connection_and_one_transaction() {
        val ds = jpa.getBean(DataSource::class.java)
        val em = JpaCtx.entityManager(jpa)
        val stream = newStream()
        var storePid = -1; var jpaPid = -2
        val p = PipelineStore.pipeline(ds)
        p.transactions = SpringStartedTransactions(jpa.getBean(PlatformTransactionManager::class.java), ds)
        p.eventSink = CommandPipeline.EventSink { s, _, _, _ ->
            em.persist(AppEntry(UUID.randomUUID(), s, "shared-$s"))
            jpaPid = (em.createNativeQuery("select pg_backend_pid()").singleResult as Number).toInt()
        }
        p.beforeAppend = CommandPipeline.AttemptHook { _, conn -> storePid = conn.unwrap(PGConnection::class.java).backendPID }
        p.handle(Accounts, Accounts.Deposit(stream, 1))
        assertEquals(storePid, jpaPid)
        assertEquals(1, deposits(stream)); assertEquals(1, entries(stream))

        // A handler that writes an entity and then throws leaves neither.
        val refused = newStream()
        assertThrows(IllegalStateException::class.java) {
            p.execute(refused, SessionHandler { id, _ ->
                em.persist(AppEntry(UUID.randomUUID(), id, "refused-$id")); em.flush()
                throw IllegalStateException("the handler refuses")
            })
        }
        assertEquals(0, deposits(refused)); assertEquals(0, entries(refused))
        rule("Mode B under JPA: the store and the EntityManager use one connection (backend pid equal) and one transaction; the events and the entity commit together, and a handler that throws after a flush leaves neither.")
    }

    @Test
    fun a_transaction_manager_on_another_data_source_leaves_the_store_outside_the_transaction() {
        // The store's pool is not the transaction manager's DataSource object: a second pool, or the pool behind a proxy.
        for ((name, manager) in listOf(
            "JpaTransactionManager" to jpa.getBean(PlatformTransactionManager::class.java),
            "JdbcTransactionManager" to JdbcTransactionManager(jdbc.getBean(DataSource::class.java)),
        )) {
            val stream = newStream()
            val p = PipelineStore.pipeline(direct)
            p.transactions = SpringStartedTransactions(manager, direct)
            p.beforeAppend = CommandPipeline.AttemptHook { _, _ ->
                TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                    override fun beforeCommit(readOnly: Boolean): Unit = throw IllegalStateException("the application refuses the commit")
                })
            }
            assertThrows(IllegalStateException::class.java) { p.handle(Accounts, Accounts.Deposit(stream, 1)) }
            assertEquals(1, deposits(stream), "pins today's behaviour: the append committed on its own (#14, question for the lead)")
            rule("Mode B whose $name is on another `DataSource` object than the store: the application refused the commit, Spring rolled back, and the store's deposit was committed all the same (1 row). Silent, and not particular to JPA.")
        }
    }

    /** An operation whose statement succeeds and whose result the store refuses, as a guarded document write is. */
    private class RefusedByItsResult(val stream: UUID) : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("insert into spring_jpa.app_entry (id, stream_id, code, touched, version) values (")
                .appendParameter(UUID.randomUUID()).append(", ").appendParameter(stream).append(", ").appendParameter("refused-$stream").append(", 0, 0)")
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) { failures.add(IllegalStateException("refused by its result")) }
    }

    /**
     * Mode C marks the transaction rollback-only on the DataSource's connection holder. `JdbcTransactionManager` reads
     * that mark at commit; `JpaTransactionManager` asks the EntityTransaction only. Pins today's behaviour (#14, question
     * for the lead): a fix in mode C changes the JPA half of this test.
     */
    @Test
    fun mode_c_rollback_only_is_not_seen_by_jpa_transaction_manager() {
        for ((name, ctx) in listOf("JdbcTransactionManager" to jdbc, "JpaTransactionManager" to jpa)) {
            val jpaManager = ctx === jpa
            val ds = ctx.getBean(DataSource::class.java)
            val svc = ctx.getBean(JoinedService::class.java)
            fun callersCommit(p: CommandPipeline, id: UUID, work: (CommandPipeline) -> Unit): Throwable? = runCatching {
                svc.inTransaction {
                    svc.jdbc.update("insert into spring_jpa.app_entry (id, stream_id, code, touched, version) values (?, ?, ?, 0, 0)", id, id, "caller-$id")
                    assertThrows(RuntimeException::class.java) { work(p) } // swallowed
                }
            }.exceptionOrNull()
            fun outcome(e: Throwable?) = if (e == null) "SUCCEEDED" else "failed with ${FaultMatrix.chain(e)}"

            // The statement succeeded and the store refused its result, so PostgreSQL's transaction is healthy.
            val refused = PipelineStore.pipeline(ds).also { it.transactions = JoinedTransactions(ds) }
            val target = UUID.randomUUID(); val caller1 = UUID.randomUUID()
            val commit1 = callersCommit(refused, caller1) { it.execute(target, SessionHandler { id, session -> session.queueOperation(RefusedByItsResult(id)) }) }
            assertEquals(!jpaManager, commit1 is UnexpectedRollbackException)
            assertEquals(if (jpaManager) 1 else 0, entries(target)); assertEquals(entries(target), entries(caller1))
            rule("Mode C under $name, the store refused a statement's result (no SQL error) and the caller swallowed it: the caller's commit ${outcome(commit1)}; ${entries(target)} row of the failed save and ${entries(caller1)} of the caller's committed.")

            // A SQL error: PostgreSQL's transaction is aborted, and COMMIT rolls it back without an error of the driver's.
            val stream = newStream(); val caller2 = UUID.randomUUID()
            val conflicted = PipelineStore.pipeline(ds).also { it.transactions = JoinedTransactions(ds) }
            conflicted.beforeAppend = CommandPipeline.AttemptHook { _, _ -> PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
            val commit2 = callersCommit(conflicted, caller2) { it.handle(Accounts, Accounts.Deposit(stream, 1)) }
            assertEquals(!jpaManager, commit2 is UnexpectedRollbackException)
            assertEquals(1, deposits(stream)); assertEquals(0, entries(caller2)) // the interfering deposit only
            rule("Mode C under $name, a version conflict (MT003) the caller swallowed: the caller's commit ${outcome(commit2)}; 0 rows of the failed save and ${entries(caller2)} of the caller's committed.")
        }
    }
}
