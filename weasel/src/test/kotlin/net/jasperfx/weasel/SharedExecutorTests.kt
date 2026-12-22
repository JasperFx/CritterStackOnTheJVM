package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.RawStatement
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * #18 at the database layer: [BatchExecutor.executePage] keeps no state of its own, so one executor serves concurrent
 * callers (marten's singleton command pipeline shares one). Before the fix every page dispatched its results through
 * the executor's single result holder, so concurrent callers read each other's result sets. Each statement here
 * returns a row count unique to its command, so a misdispatched, consumed or nulled result shows up as a wrong count.
 */
class SharedExecutorTests {
    @Test
    fun one_executor_executes_pages_for_concurrent_callers() {
        Db.dataSource(maxPool = 16, connectionTimeoutMs = 10_000).use { ds ->
            val exec = BatchExecutor(ds) // ONE executor, shared by every thread
            val next = AtomicInteger(1)
            val problems: MutableList<String> = Collections.synchronizedList(ArrayList())
            Executors.newVirtualThreadPerTaskExecutor().use { ex ->
                repeat(32) {
                    ex.submit {
                        repeat(50) {
                            val a = next.getAndIncrement() % 97 + 1
                            val b = next.getAndIncrement() % 89 + 1
                            val first = RawStatement("select generate_series(1, ?::int)", true, null, listOf(a))
                            val second = RawStatement("select generate_series(1, ?::int)", true, null, listOf(b))
                            val uow = UnitOfWork().add(first).add(second)
                            uow.build()
                            try {
                                ds.connection.use { c -> exec.executePage(c, uow.page(0), uow.failures) }
                                if (first.rowsSeen != a || second.rowsSeen != b || uow.failures.isNotEmpty())
                                    problems.add("expected $a and $b rows, saw ${first.rowsSeen} and ${second.rowsSeen}, failures ${uow.failures}")
                            } catch (e: Throwable) {
                                problems.add("${e.javaClass.simpleName}: ${e.message}")
                            } finally {
                                uow.reset()
                            }
                        }
                    }
                }
            }
            assertTrue(problems.isEmpty(), "${problems.size} of 1600 pages went wrong, e.g.\n" + problems.take(5).joinToString("\n"))
        }
    }
}
