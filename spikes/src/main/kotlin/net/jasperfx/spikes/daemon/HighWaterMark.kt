package net.jasperfx.spikes.daemon

import java.util.concurrent.CopyOnWriteArrayList

/** The highest sequence the shards may read, as the agent last found it. It only rises. */
class HighWaterMark {
    @Volatile private var mark = 0L
    private val listeners = CopyOnWriteArrayList<Runnable>()

    val current: Long get() = mark

    /** [listener] runs on the agent's thread after each rise. It must not block. */
    fun onRise(listener: Runnable): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun raise(sequence: Long) {
        synchronized(this) {
            if (sequence <= mark) return
            mark = sequence
        }
        for (listener in listeners) listener.run()
    }
}

/** Whether this process may run a shard now. Asked before a page is read and again before it is written, so it must not block. */
fun interface Leadership {
    fun holds(): Boolean

    companion object {
        /** One process, no lock: JasperFx's `DaemonMode.Solo`. */
        @JvmField val SOLO: Leadership = Leadership { true }
    }
}

