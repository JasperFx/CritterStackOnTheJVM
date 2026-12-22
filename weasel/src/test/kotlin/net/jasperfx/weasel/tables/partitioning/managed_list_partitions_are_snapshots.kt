package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.DbObjectName
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Weasel's managed_list_partitions_are_snapshots (weasel#583): readers of the registry never see it being reloaded.
 * The writer here is [ManagedListPartitions.publishValues], the in-memory end of `InitializeAsync` (the database read
 * is issue #6), republishing the same 400 tenants while readers enumerate.
 */
class managed_list_partitions_are_snapshots {
    private val tenantCount = 400

    @Test
    fun readers_never_see_the_registry_being_reloaded() {
        val manager = ManagedListPartitions("Partitions", DbObjectName("part_snapshots", "partitions"))
        val values: Map<String, String?> = (0 until tenantCount).associate { "tenant$it" to "tenant$it" }
        manager.publishValues(values)

        val failures = ConcurrentLinkedQueue<Throwable>()
        val tornReads = AtomicInteger()
        val done = AtomicBoolean(false)

        val writer = Thread {
            repeat(200) { manager.publishValues(values) }
            done.set(true)
        }
        val readers = (0 until 3).map {
            Thread {
                while (!done.get()) {
                    try {
                        // The DDL read side: ListPartitioning resolves its partitions straight through here
                        if (manager.partitions().size != tenantCount) tornReads.incrementAndGet()
                        // and the published map, which callers enumerate directly
                        var counted = 0
                        for (entry in manager.values) counted++
                        if (counted != tenantCount) tornReads.incrementAndGet()
                    } catch (e: Throwable) {
                        failures.add(e)
                    }
                }
            }
        }

        readers.forEach { it.start() }
        writer.start()
        writer.join()
        readers.forEach { it.join() }

        failures.peek()?.let { throw AssertionError("A reader threw while the partition registry was being reloaded underneath it", it) }
        assertEquals(0, tornReads.get(), "A reader observed an incomplete partition registry")
    }
}
