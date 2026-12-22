package net.jasperfx.weasel.locks

import net.jasperfx.weasel.migrations.M6
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Weasel.Postgresql.Tests `advisory_lock_behavior`: every scenario in both lock modes. */
class advisory_lock_behavior {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun attains_a_free_lock_and_excludes_other_sessions(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                val lockId = AdvisoryLockTesting.nextLockId()
                assertFalse(theLock.hasLock(lockId))
                assertTrue(theLock.tryAttainLock(lockId))
                assertTrue(theLock.hasLock(lockId))
                assertFalse(AdvisoryLockTesting.isFree(lockId))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun does_not_attain_a_lock_held_by_another_node(transactional: Boolean) {
        M6.dataSource().use { source ->
            M6.dataSource().use { otherSource ->
                AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                    AdvisoryLockTesting.createLock(otherSource, transactional).use { otherNode ->
                        val lockId = AdvisoryLockTesting.nextLockId()
                        assertTrue(otherNode.tryAttainLock(lockId))
                        assertFalse(theLock.tryAttainLock(lockId))
                        assertFalse(theLock.hasLock(lockId))
                        otherNode.releaseLock(lockId)
                        assertTrue(theLock.tryAttainLock(lockId))
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun nodes_sharing_a_data_source_still_exclude_each_other(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { first ->
                AdvisoryLockTesting.createLock(source, transactional).use { second ->
                    val lockId = AdvisoryLockTesting.nextLockId()
                    assertTrue(first.tryAttainLock(lockId))
                    assertFalse(second.tryAttainLock(lockId))
                    first.releaseLock(lockId)
                    assertTrue(second.tryAttainLock(lockId))
                    assertFalse(first.tryAttainLock(lockId))
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun releasing_one_lock_keeps_the_others_held(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                val (first, second, third) = List(3) { AdvisoryLockTesting.nextLockId() }
                for (lockId in listOf(first, second, third)) assertTrue(theLock.tryAttainLock(lockId))
                theLock.releaseLock(second)
                assertFalse(theLock.hasLock(second))
                assertTrue(AdvisoryLockTesting.isFree(second))
                assertTrue(theLock.hasLock(first))
                assertTrue(theLock.hasLock(third))
                assertFalse(AdvisoryLockTesting.isFree(first))
                assertFalse(AdvisoryLockTesting.isFree(third))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun attaining_a_lock_it_already_holds_keeps_the_original_hold(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                val lockId = AdvisoryLockTesting.nextLockId()
                assertTrue(theLock.tryAttainLock(lockId))
                // The second attempt runs on another session, which cannot get past the first hold
                assertFalse(theLock.tryAttainLock(lockId))
                assertTrue(theLock.hasLock(lockId))
                assertFalse(AdvisoryLockTesting.isFree(lockId))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun releasing_a_lock_that_is_not_held_is_a_no_op(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                val held = AdvisoryLockTesting.nextLockId()
                assertTrue(theLock.tryAttainLock(held))
                theLock.releaseLock(AdvisoryLockTesting.nextLockId())
                assertTrue(theLock.hasLock(held))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun disposal_releases_every_held_lock(transactional: Boolean) {
        M6.dataSource().use { source ->
            val theLock = AdvisoryLockTesting.createLock(source, transactional)
            val lockIds = List(3) { AdvisoryLockTesting.nextLockId() }
            for (lockId in lockIds) assertTrue(theLock.tryAttainLock(lockId))
            theLock.close()
            for (lockId in lockIds) {
                assertFalse(theLock.hasLock(lockId))
                assertTrue(AdvisoryLockTesting.isFree(lockId))
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,1", "true,3")
    fun held_locks_share_a_connection_only_when_multiplexing(transactional: Boolean, expectedBackends: Int) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional).use { theLock ->
                val lockIds = IntArray(3) { AdvisoryLockTesting.nextLockId() }
                for (lockId in lockIds) assertTrue(theLock.tryAttainLock(lockId))
                assertEquals(expectedBackends, AdvisoryLockTesting.backendsHolding(*lockIds).size)
            }
        }
    }

    /** A multi-host JDBC URL (the same server twice) still multiplexes onto one connection. */
    @Test
    fun multiplexes_across_lock_ids_on_a_multi_host_data_source() {
        val url = "jdbc:postgresql://localhost:${Db.directPort},localhost:${Db.directPort}/${Db.database}?targetServerType=primary"
        M6.dataSourceFor(url).use { source ->
            AdvisoryLockTesting.createLock(source, transactional = false).use { theLock ->
                val lockIds = IntArray(3) { AdvisoryLockTesting.nextLockId() }
                for (lockId in lockIds) assertTrue(theLock.tryAttainLock(lockId))
                assertEquals(1, AdvisoryLockTesting.backendsHolding(*lockIds).size)
            }
        }
    }
}

/**
 * Weasel.Postgresql.Tests `advisory_lock_behavior.cs` (class `advisory_lock_connection_loss`). The connection is dropped
 * client side (in-process) rather than by terminating its backend.
 */
class advisory_lock_connection_loss {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun monitoring_reports_every_lock_lost_with_the_connection(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional, monitored = true).use { theLock ->
                val lockIds = IntArray(2) { AdvisoryLockTesting.nextLockId() }
                for (lockId in lockIds) {
                    assertTrue(theLock.tryAttainLock(lockId))
                    assertTrue(theLock.hasLock(lockId))
                }
                AdvisoryLockTesting.dropConnectionsHolding(theLock, *lockIds)
                for (lockId in lockIds) {
                    AdvisoryLockTesting.waitFor("hasLock($lockId) still reports a lock whose connection was dropped") { !theLock.hasLock(lockId) }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun reattains_a_lock_after_losing_its_connection(transactional: Boolean) {
        M6.dataSource().use { source ->
            AdvisoryLockTesting.createLock(source, transactional, monitored = true).use { theLock ->
                val lockId = AdvisoryLockTesting.nextLockId()
                assertTrue(theLock.tryAttainLock(lockId))
                AdvisoryLockTesting.dropConnectionsHolding(theLock, lockId)
                AdvisoryLockTesting.waitFor("the dropped connection was never reported lost") { !theLock.hasLock(lockId) }

                assertTrue(theLock.tryAttainLock(lockId))
                assertTrue(theLock.hasLock(lockId))
                assertFalse(AdvisoryLockTesting.isFree(lockId))

                theLock.releaseLock(lockId)
                assertTrue(AdvisoryLockTesting.isFree(lockId))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun another_node_can_take_a_lock_lost_with_its_connection(transactional: Boolean) {
        M6.dataSource().use { source ->
            M6.dataSource().use { otherSource ->
                AdvisoryLockTesting.createLock(source, transactional, monitored = true).use { theLock ->
                    AdvisoryLockTesting.createLock(otherSource, transactional, monitored = true).use { otherNode ->
                        val lockId = AdvisoryLockTesting.nextLockId()
                        assertTrue(theLock.tryAttainLock(lockId))
                        AdvisoryLockTesting.dropConnectionsHolding(theLock, lockId)
                        AdvisoryLockTesting.waitFor("the dropped connection was never reported lost") { !theLock.hasLock(lockId) }
                        assertTrue(otherNode.tryAttainLock(lockId))
                        assertFalse(theLock.tryAttainLock(lockId))
                    }
                }
            }
        }
    }
}
