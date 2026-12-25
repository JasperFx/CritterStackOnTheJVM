package net.jasperfx.critterstack.spring

import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.critterstack.spring.testing.FaultMatrix
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.context.ConfigurableApplicationContext
import javax.sql.DataSource

/**
 * Spike 2 Q2: spike 1's fault injections through mode A (owned) and mode B (pipeline-started Spring transaction), on
 * a plain Spring Framework context. Each fault fires on attempt 1 only. The Modulith rows (Q4) are
 * critterstack-spring-modulith's ModulithFaultMatrixTests, on the same harness ([FaultMatrix]).
 */
@Tag("disruptive") // every scenario injects Toxiproxy toxics, shared across lanes
@TestMethodOrder(MethodOrderer.MethodName::class)
class FaultMatrixTests {
    companion object {
        lateinit var main: ConfigurableApplicationContext
        lateinit var tiny: ConfigurableApplicationContext // pool of 1 for exhaustion
        lateinit var direct: DataSource
        lateinit var matrix: FaultMatrix
        val rows = ArrayList<FaultMatrix.Row>()

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            main = SpringCtx.start()
            tiny = SpringCtx.start(maxPool = 1, connectionTimeoutMs = 300)
            direct = Db.dataSource(maxPool = 4)
            matrix = FaultMatrix(main, tiny, direct)
        }

        @JvmStatic @AfterAll fun stop() {
            Toxi.clear(); main.close(); tiny.close(); (direct as AutoCloseable).close()
            FaultMatrix.write("s2-q2", rows)
        }
    }

    @Test
    fun q2_mode_b_classifies_every_fault_like_mode_a() {
        for (f in matrix.faults) {
            val a = matrix.runOne(f, "A", withModulith = false)
            val b = matrix.runOne(f, "B", withModulith = false)
            rows.add(a); rows.add(b)
            assertEquals(a.firstOutcome, b.firstOutcome, "outcome differs for ${f.name}: A=${a.firstFailure} B=${b.firstFailure}")
            assertEquals(a.result.substringBefore(':'), b.result.substringBefore(':'), f.name) // committed / failed
            assertEquals(a.deposits, b.deposits, f.name)
        }
    }

    /**
     * Added with #11, so this module has mode C's fault rows of its own: spike 2 ran mode C's matrix only with Modulith
     * on (Q4, now in critterstack-spring-modulith). Same faults and the same mode-C invariants as Q4, without the
     * publication columns: written at most once, never re-run.
     */
    @Test
    fun q2c_mode_c_never_retries_and_never_writes_twice() {
        for (f in matrix.faults) {
            val c = matrix.runOne(f, "C", withModulith = false)
            rows.add(c)
            assertTrue(c.deposits <= 1, "written twice: $c")
            assertEquals(1, c.attempts, "mode C must not retry: $c")
        }
    }
}
