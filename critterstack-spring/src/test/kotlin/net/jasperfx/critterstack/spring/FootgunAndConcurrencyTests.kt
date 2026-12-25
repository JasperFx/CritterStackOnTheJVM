package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.*

import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.PGConnection
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/**
 * Spike 2 Q6: the footgun guard (owned mode inside an active Spring transaction on the same DataSource) and mode B's
 * refusal to start inside one. Q1 in mode B with Modulith is critterstack-spring-modulith's ModulithConcurrencyTests.
 */
class FootgunAndConcurrencyTests {
    companion object {
        lateinit var ctx: ConfigurableApplicationContext
        lateinit var ds: DataSource
        lateinit var svc: JoinedService
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            ctx = SpringCtx.start(proxied = false, maxPool = 16, connectionTimeoutMs = 10_000)
            ds = ctx.getBean(DataSource::class.java); svc = ctx.getBean(JoinedService::class.java)
            direct = Db.dataSource(maxPool = 4)
        }

        @JvmStatic @AfterAll fun stop() { ctx.close(); (direct as AutoCloseable).close() }
    }

    private fun newStream(): UUID = UUID.randomUUID().also { PipelineStore.pipeline(direct).handle(Accounts, Accounts.Open(it)) }
    private fun deposits(stream: UUID) = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'deposited'", stream)

    // ---------------- #40: a bulk insert is owned mode too ----------------

    @Test
    fun a_bulk_insert_inside_an_active_transaction_on_the_same_data_source_is_refused() {
        Db.exec("drop schema if exists documents_bulk_insert_spring cascade")
        fun storeOver(dataSource: DataSource) = StoreOptions.builder(dataSource).databaseSchemaName("documents_bulk_insert_spring")
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .registerDocumentType(BulkGuarded::class.java).buildStore()
        val store = storeOver(ds)
        store.storage.applyAllConfiguredChangesToDatabase()
        fun stored() = Db.scalarLong("select count(*) from documents_bulk_insert_spring.mt_doc_bulkguarded")
        val document = BulkGuarded(UUID.randomUUID(), "inside the caller's transaction")

        // the copy would commit on a second connection whatever the caller's transaction does: refused, as a
        // session's save in owned mode is, before a connection is taken
        val e = assertThrows(AmbientTransactionException::class.java) { svc.inTransaction { store.bulkInsert(listOf(document)) } }
        assertTrue(e.message!!.contains("mode C") && e.message!!.contains("mode B"))
        assertEquals(0, stored())

        // outside the transaction it goes through, and so does a store on another data source inside it
        store.bulkInsert(listOf(document))
        svc.inTransaction { storeOver(direct).bulkInsert(listOf(BulkGuarded(UUID.randomUUID(), "another data source"))) }
        assertEquals(2, stored())
    }

    // ---------------- Q6 ----------------

    @Test
    fun q6_owned_mode_inside_an_active_transaction_on_the_same_data_source() {
        val stream = newStream()
        // 1. What it would do with the guard off: a second connection, a second transaction, committed independently.
        val unguarded = PipelineStore.pipeline(ds, PipelineOptions.builder().allowAmbientTransaction(true).build())
        var storePid = -1
        unguarded.beforeAppend = CommandPipeline.AttemptHook { _, c -> storePid = c.unwrap(PGConnection::class.java).backendPID }
        var outerPid = -1
        runCatching {
            svc.inTransaction {
                outerPid = svc.jdbc.queryForObject("select pg_backend_pid()", Int::class.java)!!
                unguarded.handle(Accounts, Accounts.Deposit(stream, 1))
                throw IllegalStateException("the caller rolls back")
            }
        }
        val survived = deposits(stream)
        Results.line("s2-q6", "Owned mode inside `@Transactional` on the same DataSource, guard OFF: the store ran on backend $storePid, the caller on $outerPid; the caller rolled back and the store's deposit survived ($survived row). Two transactions, silently.")
        assertNotEquals(outerPid, storePid); assertEquals(1, survived)

        // 2. The guard (default): fail fast, naming the opt-ins.
        val guarded = PipelineStore.pipeline(ds)
        val guardedAttempts = java.util.concurrent.atomic.AtomicInteger()
        guarded.observer = PhaseHooks.attemptsFailed { _, _, _ -> guardedAttempts.incrementAndGet() }
        val e = assertThrows(AmbientTransactionException::class.java) { svc.inTransaction { guarded.handle(Accounts, Accounts.Deposit(stream, 2)) } }
        assertTrue(e.message!!.contains("mode C") && e.message!!.contains("mode B"))
        assertEquals(1, deposits(stream))
        // #10: the refusal is Deterministic and attempted once. Before, it was classified NotStarted (Phase.Acquire)
        // and re-run until the pipeline's 12 attempts ran out.
        assertEquals(1, guardedAttempts.get())
        Results.line("s2-q6", "Guard ON (the default): `AmbientTransactionException` before anything is acquired or sent; the message names both opt-ins and `allowAmbientTransaction`.")

        // 3. A transaction on a DIFFERENT DataSource is not this store's business.
        svc.inTransaction { PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 3)) }
        assertEquals(2, deposits(stream))
        // 4. Mode B refuses to start inside an existing transaction too.
        val b = PipelineStore.pipeline(ds).also { it.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds) }
        assertThrows(IllegalStateException::class.java) { svc.inTransaction { b.handle(Accounts, Accounts.Deposit(stream, 4)) } }
        Results.line("s2-q6", "A Spring transaction on a different DataSource does not trip the guard; mode B also refuses to start inside an active transaction (it would silently become mode C).")

        // Cost of the guard: two MethodHandle calls and a ThreadLocal map lookup.
        val n = 2_000_000
        var hits = 0
        repeat(200_000) { if (AmbientSpring.transactionBoundTo(ds)) hits++ }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val b0 = mx.currentThreadAllocatedBytes
        val t0 = System.nanoTime()
        repeat(n) { if (AmbientSpring.transactionBoundTo(ds)) hits++ }
        val ns = (System.nanoTime() - t0).toDouble() / n
        val bytes = (mx.currentThreadAllocatedBytes - b0).toDouble() / n
        Results.line("s2-q6", "Guard cost, no transaction active: ${"%.1f".format(ns)} ns and ${"%.2f".format(bytes)} B per check (ThreadMXBean, $n checks). Spring is found reflectively, so the core keeps no Spring dependency.")
        assertEquals(0, hits)
    }
}

/** #40: the document of the bulk insert guard test. */
class BulkGuarded(var id: UUID = UUID(0L, 0L), var name: String = "")
