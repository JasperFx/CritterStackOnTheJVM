package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore

/**
 * Wait for the tombstones a failed save writes in the background, as the console waits for Marten's
 * (`WaitForPendingTombstonesAsync`): a test that counts round trips would count theirs with whatever call comes next.
 * The store's own wait is internal to marten, so it is called by reflection, as Marten's is there.
 */
internal fun DocumentStore.awaitPendingTombstones() {
    val writer = DocumentStore::class.java.getMethod("getTombstones\$net_jasperfx_marten").invoke(this)
    check(writer.javaClass.getMethod("awaitPending").invoke(writer) == true) { "a tombstone write is still in flight" }
}
