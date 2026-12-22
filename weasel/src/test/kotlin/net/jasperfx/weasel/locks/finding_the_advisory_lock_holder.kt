package net.jasperfx.weasel.locks

import net.jasperfx.weasel.migrations.M6
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Weasel.Postgresql.Tests `finding_the_advisory_lock_holder`. */
class finding_the_advisory_lock_holder {
    private lateinit var source: com.zaxxer.hikari.HikariDataSource

    @BeforeEach
    fun setUp() { source = M6.dataSource() }

    @AfterEach
    fun tearDown() = source.close()

    private fun lockFor(transactional: Boolean = false) =
        AdvisoryLock(source, "holder-tests", AdvisoryLockOptions().apply { transactionalLockEnabled = transactional })

    private val base = 76_000_000

    @Test
    fun an_unheld_lock_has_no_holder() = lockFor().use { assertNull(it.findHolder(base + 918_271)) }

    @Test
    fun a_held_lock_reports_its_holder() = lockFor().use { advisory ->
        assertTrue(advisory.tryAttainLock(base + 918_272))
        val holder = advisory.findHolder(base + 918_272)
        assertNotNull(holder)
        assertEquals(base + 918_272, holder!!.lockId)
        assertNotNull(holder.sessionId, "the backend pid should be reported")
        assertNotNull(holder.heldSince)
    }

    @Test
    fun a_negative_lock_id_is_found_too() = lockFor().use { advisory ->
        assertTrue(advisory.tryAttainLock(-(base + 918_273)))
        val holder = advisory.findHolder(-(base + 918_273))
        assertNotNull(holder, "a negative lock id was reported as unheld")
        assertEquals(-(base + 918_273), holder!!.lockId)
    }

    @Test
    fun a_transactional_lock_reports_its_holder_too() = lockFor(transactional = true).use { advisory ->
        assertTrue(advisory.tryAttainLock(base + 918_274))
        assertNotNull(advisory.findHolder(base + 918_274))
    }

    @Test
    fun the_holder_is_this_node_when_this_node_holds_it() = lockFor().use { advisory ->
        assertTrue(advisory.tryAttainLock(base + 918_275))
        assertTrue(advisory.findHolder(base + 918_275)!!.isCurrentNode)
    }

    @Test
    fun another_node_can_see_who_holds_the_lock() = lockFor().use { holderNode ->
        lockFor().use { otherNode ->
            assertTrue(holderNode.tryAttainLock(base + 918_276))
            assertFalse(otherNode.tryAttainLock(base + 918_276), "the lock should be contended")
            val seen = otherNode.findHolder(base + 918_276)
            assertNotNull(seen)
            assertEquals(holderNode.findHolder(base + 918_276)!!.sessionId, seen!!.sessionId)
            assertFalse(seen.isCurrentNode)
        }
    }

    @Test
    fun a_released_lock_has_no_holder_again() = lockFor().use { advisory ->
        assertTrue(advisory.tryAttainLock(base + 918_277))
        assertNotNull(advisory.findHolder(base + 918_277))
        advisory.releaseLock(base + 918_277)
        assertNull(advisory.findHolder(base + 918_277))
    }

    @Test
    fun a_lock_held_in_another_database_is_not_this_database_s_holder() = NeighbouringDatabase().use { neighbour ->
        neighbour.advisoryLock().use { theirs ->
            assertTrue(theirs.tryAttainLock(base + 918_278))
            assertNotNull(theirs.findHolder(base + 918_278), "the neighbour does hold it")
            lockFor().use { ours -> assertNull(ours.findHolder(base + 918_278), "a holder in another database was reported as this database's") }
        }
    }

    @Test
    fun each_database_reports_its_own_holder_for_the_same_lock_id() = NeighbouringDatabase().use { neighbour ->
        neighbour.advisoryLock().use { theirs ->
            lockFor().use { ours ->
                assertTrue(theirs.tryAttainLock(base + 918_279))
                assertTrue(ours.tryAttainLock(base + 918_279), "the id is held per database, so this acquire should not be contended")
                val theirHolder = theirs.findHolder(base + 918_279)
                val ourHolder = ours.findHolder(base + 918_279)
                assertNotNull(theirHolder)
                assertNotNull(ourHolder)
                assertNotEquals(theirHolder!!.sessionId, ourHolder!!.sessionId)
                assertTrue(ourHolder.isCurrentNode)
            }
        }
    }

    /** A database of its own on the same server (`m6_` prefixed), dropped afterwards. */
    private class NeighbouringDatabase : AutoCloseable {
        val name = M6.newDatabaseName("holder_scope")
        private val source: com.zaxxer.hikari.HikariDataSource

        init {
            PostgresqlMigrator().ensureDatabaseExists(M6.url(name), Db.props())
            source = M6.dataSource(name)
        }

        fun advisoryLock() = AdvisoryLock(source, name)

        override fun close() {
            source.close()
            M6.dropDatabase(name)
        }
    }
}
