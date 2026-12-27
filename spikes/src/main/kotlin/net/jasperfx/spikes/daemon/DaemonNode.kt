package net.jasperfx.spikes.daemon

import net.jasperfx.AgentStatus
import net.jasperfx.events.daemon.DaemonMode
import net.jasperfx.events.daemon.DaemonSettings
import net.jasperfx.events.daemon.ProjectionLockIds
import net.jasperfx.marten.DocumentStore
import net.jasperfx.projections.ShardName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.locks.AdvisoryLock
import net.jasperfx.weasel.locks.AdvisoryLockOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One process' daemon: the high-water agent, its shards, and in [DaemonMode.HOT_COLD] a lock for each shard. JasperFx's
 * `ProjectionCoordinatorBase` with its single-tenant distributor, on one virtual thread that owns all the others.
 *
 * It differs from .NET's in what marten#6056 is about. A shard whose lock cannot be asked for (the attempt throws) is
 * stopped like one whose lock somebody else has, and a shard this node leads is started whenever it is not running,
 * whatever stopped it.
 */
class DaemonNode(
    private val store: DocumentStore,
    private val settings: DaemonSettings,
    private val shardNames: List<ShardName>,
    private val newShard: (ShardName, HighWaterMark, Leadership) -> ProjectionShard<*>,
) : AutoCloseable {
    private class Led(val shard: ProjectionShard<*>, val lockId: Int)

    private val schema = store.options.events.databaseSchemaName
    private val mark = HighWaterMark()
    private val agent = HighWaterAgent(
        MartenHighWaterDetector(store.options.dataSource, Identifier.of(schema), settings, shardNames), settings, mark,
    )
    private val lock: AdvisoryLock? = if (settings.asyncMode() != DaemonMode.HOT_COLD) null else {
        AdvisoryLock(store.options.dataSource, schema, AdvisoryLockOptions().apply {
            lockMonitoringEnabled = true
            releaseTimeout = settings.stopAndDrainTimeout()
        })
    }
    private val shards = shardNames.map { name ->
        val id = lockIdOf(schema, name, settings)
        Led(newShard(name, mark, if (lock == null) Leadership.SOLO else Leadership { lock.hasLock(id) }), id)
    }
    private val stop = CountDownLatch(1)
    private var coordinator: Thread? = null

    val shard: ProjectionShard<*> get() = shards.single().shard
    val highWater: Long get() = mark.current

    /** True while this node holds the lock of its first shard, or needs none. */
    val leads: Boolean get() = lock?.hasLock(shards[0].lockId) ?: true

    @Synchronized fun start(): DaemonNode {
        check(coordinator == null) { "The node was started before" }
        store.storage.ensureEventStorageExists()
        coordinator = Thread.ofVirtual().name("daemon-coordinator").start(::coordinate)
        return this
    }

    /** Drains the shards, then gives the locks up: another node starts from a progression nobody is moving. */
    @Synchronized override fun close() {
        stop.countDown()
        coordinator?.join()
        agent.close()
        for (led in shards) led.shard.stopAndDrain()
        lock?.close()
    }

    /** As a process that dies: nothing is drained and the locks go with their connections. */
    fun kill() {
        stop.countDown()
        coordinator?.interrupt()
        coordinator?.join()
        agent.close()
        for (led in shards) led.shard.stopNow()
        lock?.close()
    }

    private fun coordinate() {
        try {
            do {
                var leading = false
                for (led in shards) if (lead(led)) leading = true
                if (leading) { agent.start(); agent.restartIfStalled() } else agent.close()
            } while (!stop.await(settings.leadershipPollingTime().toLong(), TimeUnit.MILLISECONDS))
        } catch (_: InterruptedException) {
            // killed
        }
    }

    private fun lead(led: Led): Boolean {
        val leads = lock == null || lock.hasLock(led.lockId) || attain(led.lockId)
        if (leads) led.shard.start() else if (led.shard.status != AgentStatus.STOPPED) led.shard.stopNow()
        return leads
    }

    private fun attain(lockId: Int): Boolean = try {
        lock!!.tryAttainLock(lockId)
    } catch (e: Exception) {
        // no answer is no lock: whoever has it now, it is not known to be this node
        log.log(System.Logger.Level.DEBUG, "the lock could not be asked for", e)
        false
    }

    companion object {
        private val log: System.Logger = System.getLogger("net.jasperfx.spikes.daemon")

        /** The lock id a .NET node of the same store uses for [shard]. */
        fun lockIdOf(schema: String, shard: ShardName, settings: DaemonSettings): Int =
            ProjectionLockIds.compute(schema, shard, settings.daemonLockId())
    }
}
