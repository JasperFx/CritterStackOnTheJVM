package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.SchemaObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port of Weasel.Postgresql.Tests `Tables/correcting_a_foreign_key_for_its_linked_primary_key`: `Table.postProcess`
 * widens a key to its linked table's primary key exactly once, however many migrations run it at once over the same
 * instances (Marten's sharded tenancy applies its databases in parallel).
 */
class correcting_a_foreign_key_for_its_linked_primary_key {
    private fun buildEvents(): Table = Table(DbObjectName("public", "mt_events")).apply {
        addColumn("seq_id", "bigint").asPrimaryKey()
        addColumn("tenant_id", "varchar").asPrimaryKey()
    }

    private fun addTagColumnsAndKey(tags: Table, events: Table): ForeignKey {
        tags.addColumn("value", "varchar").asPrimaryKey()
        tags.addColumn("tenant_id", "varchar").asPrimaryKey()
        tags.addColumn("seq_id", "bigint").asPrimaryKey()
        val fk = ForeignKey("fkey_mt_event_tag_probe_seq_id").apply {
            linkedTable = events.identifier
            columnNames = listOf("seq_id")
            linkedNames = listOf("seq_id")
        }
        tags.foreignKeys += fk
        return fk
    }

    @Test
    fun post_processing_widens_the_key_to_the_linked_primary_key_once() {
        val events = buildEvents()
        val tags = Table(DbObjectName("public", "mt_event_tag_probe"))
        val fk = addTagColumnsAndKey(tags, events)

        tags.postProcess(listOf(events, tags))
        assertEquals(listOf("seq_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("seq_id", "tenant_id"), fk.linkedNames)

        // The next migration post-processes the same instance again
        tags.postProcess(listOf(events, tags))
        assertEquals(listOf("seq_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("seq_id", "tenant_id"), fk.linkedNames)
    }

    /**
     * Runs [onColumnLookup] the first time each thread looks a column up by name, which `tryToCorrectForLink` does for
     * every column it adds. Weasel hooks its `NameComparison`; the port's `columnFor` is open for this.
     */
    private class GatedTable(name: DbObjectName) : Table(name) {
        private val seen = ThreadLocal.withInitial { false }
        @Volatile var onColumnLookup: (() -> Unit)? = null

        override fun columnFor(name: String): TableColumn? {
            val hook = onColumnLookup
            if (hook != null && !seen.get()) {
                seen.set(true)
                hook()
            }
            return super.columnFor(name)
        }
    }

    @Test
    fun two_migrations_post_processing_the_same_table_at_once_widen_the_key_once() {
        val events = buildEvents()
        val tags = GatedTable(DbObjectName("public", "mt_event_tag_probe"))
        val fk = addTagColumnsAndKey(tags, events)

        // Hold the first migration inside the correction until the second is inside it too, and let the second go on
        // only once the first has written its corrected key. Both have seen the key one column short by then.
        val secondInside = CountDownLatch(1)
        val arrivals = AtomicInteger()
        tags.onColumnLookup = {
            if (arrivals.incrementAndGet() == 1) {
                secondInside.await(10, TimeUnit.SECONDS)
            } else {
                secondInside.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (fk.columnNames.size <= 1 && System.nanoTime() < deadline) Thread.onSpinWait()
            }
        }

        val allObjects: List<SchemaObject> = listOf(events, tags)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { tags.postProcess(allObjects) }
            val second = pool.submit { tags.postProcess(allObjects) }
            first.get(20, TimeUnit.SECONDS)
            second.get(20, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertEquals(2, arrivals.get(), "both migrations were inside the correction at once")
        assertEquals(listOf("seq_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("seq_id", "tenant_id"), fk.linkedNames)
        assertTrue(fk.toDDL(tags).contains("FOREIGN KEY(seq_id, tenant_id)"))
    }
}
