package net.jasperfx.marten.test

import net.jasperfx.marten.testing.DocumentTesting
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.SQLException
import javax.sql.DataSource

/** Request counting on a session, and the wire counter over a store on one connection. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WireCounterTests : OneOffConfigurationsContext("marten_test_wire") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    @AfterAll fun closeConnection() = connection.close()

    private fun warmStore() {
        storeOptions { it.registerDocumentType(Declared::class.java) }
        DocumentTesting.store(session, Declared(name = "warm-up")) // the store's first use checks and creates its schema
        session.saveChanges()
    }

    @Test
    fun a_save_is_one_composite_and_the_commit() {
        warmStore()
        repeat(10) { DocumentTesting.store(session, Declared(name = "n$it")) }
        WireCounter().use { wire ->
            session.saveChanges()
            assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            assertTrue(wire.binds() >= 10, "ten upserts were bound")
            assertTrue(wire.messages().any { it.contains("Sync") })
        }
    }

    @Test
    fun the_round_trips_of_a_piece_of_work_and_the_sessions_own_request_count_agree() {
        warmStore()
        val id = Declared(name = "read").also { DocumentTesting.store(session, it); session.saveChanges() }.id
        var requests = -1
        val roundTrips = WireCounter.roundTripsOf {
            requests = SessionRequests.during(session) {
                session.load(Declared::class.java, id)
                session.load(Declared::class.java, id)
            }
        }
        assertEquals(2, requests, "two loads are two requests")
        assertEquals(2, roundTrips, "and two round trips on the wire")
    }

    @Test
    fun a_counter_for_this_thread_ignores_other_threads_and_reset_starts_again() {
        warmStore()
        WireCounter.forThisThread().use { wire ->
            val other = Thread { session.load(Declared::class.java, java.util.UUID.randomUUID()) }
            other.start(); other.join()
            assertEquals(0, wire.roundTrips(), "another thread's load is not counted")
            session.load(Declared::class.java, java.util.UUID.randomUUID())
            assertEquals(1, wire.roundTrips())
            wire.reset()
            assertEquals(0, wire.roundTrips())
            assertEquals(emptyList<String>(), wire.messages())
        }
        WireCounter.excluding(Thread.currentThread()).use { wire ->
            session.load(Declared::class.java, java.util.UUID.randomUUID())
            assertEquals(0, wire.roundTrips(), "the excluded thread is not counted")
        }
    }

    @Test
    fun the_single_connection_is_handed_to_one_caller_at_a_time() {
        warmStore()
        assertFalse(connection.isCheckedOut, "a read-committed session holds nothing between calls")
        val before = connection.checkouts()
        session.load(Declared::class.java, java.util.UUID.randomUUID())
        assertEquals(before + 1, connection.checkouts())

        connection.connection.use {
            assertTrue(connection.isCheckedOut)
            assertThrows(SQLException::class.java) { connection.connection }
        }
        assertFalse(connection.isCheckedOut)
    }
}
