package net.jasperfx.weasel.migrations

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Weasel.Postgresql.Tests `Migrations/finding_or_creating_a_database_synchronously` (weasel#839). The JVM has one
 * blocking `findOrCreateDatabase`, so "both paths" are the same call; the races are real (threads, and separate
 * collections sharing only the server).
 */
class finding_or_creating_a_database_synchronously {
    private val created = ArrayList<String>()
    private val factories = ArrayList<AutoCloseable>()

    @AfterEach
    fun tearDown() {
        factories.forEach { it.close() }
        for (name in created) M6.dropDatabase(name)
    }

    private fun newDatabaseName(): String = M6.newDatabaseName("sync_foc").also { created += it }

    private fun databases(): TestDatabases {
        val factory = M6.factory()
        factories += factory
        return TestDatabases(factory)
    }

    @Test
    fun creates_a_missing_database_and_caches_it_for_both_paths() {
        val databases = databases()
        val name = newDatabaseName()
        assertFalse(M6.databaseExists(name))
        val database = databases.findOrCreateDatabase(name)
        assertTrue(M6.databaseExists(name))
        assertSame(database, databases.findOrCreateDatabase(name))
        assertEquals(listOf(database), databases.allDatabases())
    }

    @Test
    fun finds_what_the_asynchronous_path_created() {
        val databases = databases()
        val name = newDatabaseName()
        val database = databases.findOrCreateDatabase(name)
        assertSame(database, databases.findOrCreateDatabase(name))
    }

    @Test
    fun an_existing_database_is_used_rather_than_created_again() {
        val name = newDatabaseName()
        databases().findOrCreateDatabase(name)
        val databases = databases()
        assertNotNull(databases.findOrCreateDatabase(name))
        assertEquals(1, databases.allDatabases().size)
    }

    @Test
    fun concurrent_synchronous_and_asynchronous_callers_get_one_database() {
        val databases = databases()
        val name = newDatabaseName()
        val results = ConcurrentLinkedQueue<TestDatabaseWithTables>()
        val start = CyclicBarrier(16)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            repeat(16) { executor.submit { start.await(10, TimeUnit.SECONDS); results += databases.findOrCreateDatabase(name) } }
        }
        assertEquals(16, results.size)
        assertEquals(1, results.distinct().size)
        assertEquals(1, databases.allDatabases().size)
        assertTrue(M6.databaseExists(name))
    }

    @Test
    fun two_collections_creating_one_database_at_once_both_succeed() {
        val name = newDatabaseName()
        repeat(5) {
            val collections = List(4) { databases() }
            val start = CyclicBarrier(collections.size)
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val futures = collections.map { c -> executor.submit<TestDatabaseWithTables> { start.await(10, TimeUnit.SECONDS); c.findOrCreateDatabase(name) } }
                futures.forEach { it.get(30, TimeUnit.SECONDS) }
            }
            factories.forEach { it.close() }
            factories.clear()
            M6.dropDatabase(name)
        }
    }
}
