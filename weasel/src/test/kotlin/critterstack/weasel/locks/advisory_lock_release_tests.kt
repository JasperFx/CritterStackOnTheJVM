package critterstack.weasel.locks

import critterstack.weasel.migrations.M6
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

/**
 * Weasel.Postgresql.Tests `advisory_lock_release_tests` (weasel#676): close releases every lock, bounded by the release
 * timeout; zero or negative waits for all of them (Weasel's -1 is `Timeout.InfiniteTimeSpan`).
 */
class advisory_lock_release_tests {
    @ParameterizedTest
    @ValueSource(ints = [5, 0, -1, -5])
    fun dispose_releases_every_held_lock(releaseTimeoutSeconds: Int) {
        M6.dataSource().use { source ->
            val theLock = AdvisoryLockTesting.createLock(source, false, true, Duration.ofSeconds(releaseTimeoutSeconds.toLong()))
            val lockIds = List(8) { AdvisoryLockTesting.nextLockId() }
            for (lockId in lockIds) assertTrue(theLock.tryAttainLock(lockId))
            for (lockId in lockIds) assertTrue(theLock.hasLock(lockId))

            theLock.close()

            for (lockId in lockIds) {
                AdvisoryLockTesting.waitFor("lock $lockId was not released by close") { AdvisoryLockTesting.isFree(lockId) }
            }
        }
    }

    @Test
    fun dispose_with_nothing_held_is_a_no_op() {
        M6.dataSource().use { source -> AdvisoryLockTesting.createLock(source, false, true).close() }
    }
}
