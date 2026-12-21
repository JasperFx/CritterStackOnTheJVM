package critterstack.weasel.locks

import critterstack.weasel.migrations.M6
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** Weasel.Postgresql.Tests `advisory_lock_contention` (weasel#908). Dropped connections are aborted in-process. */
class advisory_lock_contention {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun two_holders_contending_for_one_lock_never_both_win(transactional: Boolean) {
        // A transactional lock holds a connection per lock id: twenty rounds need twenty connections between them
        M6.dataSource(maxPool = 24).use { source ->
            M6.dataSource(maxPool = 24).use { otherSource ->
                AdvisoryLockTesting.createLock(source, transactional).use { first ->
                    AdvisoryLockTesting.createLock(otherSource, transactional).use { second ->
                        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                            for (i in 0 until 20) {
                                val lockId = AdvisoryLockTesting.nextLockId()
                                val a = CompletableFuture.supplyAsync({ first.tryAttainLock(lockId) }, executor)
                                val b = CompletableFuture.supplyAsync({ second.tryAttainLock(lockId) }, executor)
                                val results = listOf(a.join(), b.join())
                                assertEquals(1, results.count { it }, "round $i: exactly one holder should win lock $lockId")
                                assertEquals(results[0], first.hasLock(lockId))
                                assertEquals(results[1], second.hasLock(lockId))
                            }
                        }
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun releasing_one_of_several_held_locks_hands_just_that_one_to_another_node(transactional: Boolean) {
        M6.dataSource().use { source ->
            M6.dataSource().use { otherSource ->
                AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                    AdvisoryLockTesting.createLock(otherSource, transactional).use { otherNode ->
                        val lockIds = List(3) { AdvisoryLockTesting.nextLockId() }
                        for (lockId in lockIds) {
                            assertTrue(theLock.tryAttainLock(lockId))
                            assertFalse(otherNode.tryAttainLock(lockId))
                        }
                        theLock.releaseLock(lockIds[1])
                        assertTrue(otherNode.tryAttainLock(lockIds[1]))
                        assertFalse(otherNode.tryAttainLock(lockIds[0]))
                        assertFalse(otherNode.tryAttainLock(lockIds[2]))
                        assertTrue(theLock.hasLock(lockIds[0]))
                        assertFalse(theLock.hasLock(lockIds[1]))
                        assertTrue(theLock.hasLock(lockIds[2]))
                    }
                }
            }
        }
    }

    /** Without monitoring HasLock keeps answering true; the server let go, and the next acquire is not stuck on the dead connection. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_dropped_connection_releases_its_locks_without_monitoring(transactional: Boolean) {
        M6.dataSource().use { source ->
            M6.dataSource().use { otherSource ->
                AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                    AdvisoryLockTesting.createLock(otherSource, transactional).use { otherNode ->
                        val lockId = AdvisoryLockTesting.nextLockId()
                        assertTrue(theLock.tryAttainLock(lockId))
                        assertFalse(otherNode.tryAttainLock(lockId))

                        AdvisoryLockTesting.dropConnectionsHolding(theLock, lockId)

                        assertTrue(otherNode.tryAttainLock(lockId))
                        assertFalse(theLock.tryAttainLock(lockId))

                        // A new lock goes on a live connection, not the dropped one
                        val next = AdvisoryLockTesting.nextLockId()
                        assertTrue(theLock.tryAttainLock(next))
                        assertFalse(AdvisoryLockTesting.isFree(next))

                        // And releasing the lost lock is quiet: the server already released it
                        theLock.releaseLock(lockId)
                        assertTrue(otherNode.hasLock(lockId))
                        assertFalse(AdvisoryLockTesting.isFree(lockId))
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_monitor_never_holds_up_a_lock_or_an_unlock(transactional: Boolean) {
        M6.dataSource(maxPool = 16).use { source ->
            AdvisoryLockTesting.createLock(source, transactional, monitored = true).use { theLock ->
                val first = AdvisoryLockTesting.nextLockId()
                assertTrue(theLock.tryAttainLock(first))
                Thread.sleep(250)

                val started = System.nanoTime()
                val more = List(10) { AdvisoryLockTesting.nextLockId() }
                for (lockId in more) {
                    assertTrue(theLock.tryAttainLock(lockId))
                    assertTrue(theLock.hasLock(lockId))
                    Thread.sleep(50)
                }
                for (lockId in more) {
                    theLock.releaseLock(lockId)
                    Thread.sleep(50)
                }
                assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(20), "a lock or unlock waited out the monitor")
                for (lockId in more) assertTrue(AdvisoryLockTesting.isFree(lockId))

                assertTrue(theLock.hasLock(first))
                assertFalse(AdvisoryLockTesting.isFree(first))

                AdvisoryLockTesting.dropConnectionsHolding(theLock, first)
                AdvisoryLockTesting.waitFor("the monitor stopped watching") { !theLock.hasLock(first) }
            }
        }
    }
}
