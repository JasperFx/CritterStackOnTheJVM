package net.jasperfx.spikes

import net.jasperfx.weasel.*

import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException

/**
 * Spike 1, Q2: attribution of a mid-composite failure through the public API versus pgJDBC's unsupported internal
 * `QueryExecutor` ([InternalApiAttribution]). Moved out of the marten module's ExecutionTests because the internal
 * route is an experiment, not library code.
 */
class InternalApiAttributionTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() }
    }

    @Test
    fun q2_what_pgjdbc_gives_back_for_a_failure_mid_composite() {
        Results.line("q2", "| failing statement | failure | SQLSTATE | table | constraint | routine / where | public API: table/constraint/routine | public API + key value in detail/message | internal API (counting ResultHandler) |")
        Results.line("q2", "|---|---|---|---|---|---|---|---|---|")
        var publicOk = 0; var internalOk = 0; var total = 0; var valueOk = 0
        for (kind in listOf("unique violation", "check violation", "function raising (MT003)")) {
            for (position in listOf("first", "middle", "last")) {
                val (uow, expected, _) = Fixtures.failingUow(position, kind)
                val page = uow.pages[0]
                val raw = Db.connect().use { c ->
                    c.autoCommit = false
                    val ex = runCatching { c.prepareStatement(page.sql).use { ps -> page.builder.bind(ps); ps.execute() } }.exceptionOrNull() as PSQLException
                    c.rollback(); ex
                }
                val sem = raw.serverErrorMessage!!
                val attributed = Attribution.statementIndexOf(page, raw, useValues = false)
                val byValue = Attribution.statementIndexOf(page, raw, useValues = true)
                if (byValue == expected) valueOk++
                val internal = InternalApiAttribution.failingStatementIndex(page) { Db.connect() }
                total++
                if (attributed == expected) publicOk++
                if (internal == expected) internalOk++
                Results.line("q2", "| $position ($expected) | $kind | ${raw.sqlState} | ${sem.table} | ${sem.constraint} | ${sem.routine} / ${sem.where?.replace("\n", " ")} | ${if (attributed < 0) "ambiguous" else attributed.toString()}${if (attributed == expected) " ✓" else " ✗"} | ${if (byValue < 0) "ambiguous" else byValue.toString()}${if (byValue == expected) " ✓" else " ✗"} | $internal${if (internal == expected) " ✓" else " ✗"} |")
                assertEquals(expected, internal)
            }
        }
        Results.line("q2", "\nPublic API by table/constraint/routine attributed $publicOk/$total (every case has a sibling on the same table or function, the normal Marten shape); adding the key value PostgreSQL echoes in DETAIL (23505 `Key (id)=(...)`, 23514 `Failing row contains (...)`) or the stream id in the MT003 message attributed $valueOk/$total; the internal QueryExecutor + counting ResultHandler attributed $internalOk/$total.")
    }
}
