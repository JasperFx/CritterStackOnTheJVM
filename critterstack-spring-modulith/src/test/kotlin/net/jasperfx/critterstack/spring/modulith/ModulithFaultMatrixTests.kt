package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.critterstack.spring.testing.FaultMatrix
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import java.util.UUID
import javax.sql.DataSource

/**
 * Spike 2 Q4: spike 1's fault injections through mode B (pipeline-started Spring transaction) and mode C (joined) with
 * Modulith's JDBC registry on, and mode A with a listener that publishes all the same (phantom publications). Each fault fires on attempt 1
 * only. The harness ([FaultMatrix]) is critterstack-spring's; its Q2 rows (A vs B, no Modulith) run there.
 */
@Tag("disruptive") // every scenario injects Toxiproxy toxics, shared across lanes
@TestMethodOrder(MethodOrderer.MethodName::class)
class ModulithFaultMatrixTests {
    companion object {
        lateinit var main: ConfigurableApplicationContext
        lateinit var tiny: ConfigurableApplicationContext // pool of 1 for exhaustion
        lateinit var direct: DataSource
        lateinit var matrix: FaultMatrix
        val rows = ArrayList<FaultMatrix.Row>()

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            main = SpringCtx.start()
            tiny = SpringCtx.start(maxPool = 1, connectionTimeoutMs = 300, extra = mapOf("spring.modulith.events.jdbc.schema-initialization.enabled" to false))
            direct = Db.dataSource(maxPool = 4)
            matrix = FaultMatrix(main, tiny, direct, ModulithRows)
        }

        @JvmStatic @AfterAll fun stop() {
            Toxi.clear(); main.close(); tiny.close(); (direct as AutoCloseable).close()
            FaultMatrix.write("s2-q4", rows)
        }
    }

    /** The session listener, Modulith's publication rows and the @ApplicationModuleListener's deliveries for a stream. */
    object ModulithRows : FaultMatrix.Modulith {
        /** What [PublishIncomingEventsBeforeCommit] refuses to do outside a Spring transaction, for mode A's rows. */
        var unguarded = false

        override fun sessionListener(ctx: ApplicationContext): DocumentSessionListener =
            if (!unguarded) PublishIncomingEventsBeforeCommit(ctx) else object : DocumentSessionListener {
                override fun beforeSaveChanges(session: DocumentSession) = session.pendingChanges.events().forEach(ctx::publishEvent)
            }
        override fun publications(stream: UUID) = Db.scalarLong("select count(*) from event_publication where serialized_event like ?", "%$stream%")
        override fun received(ctx: ApplicationContext, stream: UUID) = ctx.getBean(Recorder::class.java).count(stream).toLong()
    }

    @Test
    fun q4_modulith_rows_always_agree_with_event_rows_in_modes_b_and_c() {
        for (f in matrix.faults) {
            for (mode in listOf("B", "C")) {
                val r = matrix.runOne(f, mode, withModulith = true)
                rows.add(r)
                assertEquals(r.deposits, r.publications, "events and publications disagree: $r")
                assertTrue(r.deposits <= 1, "written twice: $r")
                if (!f.name.startsWith("commit response lost")) assertEquals(r.deposits, r.received, "listener: $r")
                if (mode == "C") assertEquals(1, r.attempts, "mode C must not retry: $r")
            }
        }
        // Mode A, published all the same: there is no Spring transaction, so Modulith writes the publication row through
        // JdbcTemplate on ANOTHER, autocommitted connection, before our append, and the @TransactionalEventListener
        // never runs. Not atomic, and a re-run publishes again: phantom publications.
        ModulithRows.unguarded = true
        val a = matrix.runOne(matrix.faults[0], "A", withModulith = true)
        rows.add(a)
        assertEquals(1, a.deposits); assertEquals(1L, a.publications); assertEquals(0L, a.received)
        val conflict = matrix.runOne(matrix.fault("version conflict"), "A", withModulith = true)
        rows.add(conflict)
        assertEquals(1, conflict.deposits); assertEquals(2L, conflict.publications, "the failed attempt's publication survives"); assertEquals(0L, conflict.received)
    }
}
