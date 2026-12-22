package net.jasperfx.weasel.testing

import net.jasperfx.weasel.*

import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import eu.rekawek.toxiproxy.model.ToxicDirection

/**
 * The shared Toxiproxy. It is one proxy for every test JVM on the machine (Bobcat lanes included), so a toxic added here
 * reaches every lane's proxied connections: tests that add toxics are tagged `disruptive`. [clear] only touches the
 * proxy once this JVM has used it, so the defensive clears in lane-safe classes never wipe another lane's toxics.
 */
object Toxi {
    private val client by lazy { ToxiproxyClient("localhost", 18474) }
    @Volatile var touched = false
        private set
    val proxy: Proxy get() { touched = true; return client.getProxy(Db.proxyName) }

    fun clear() {
        if (!touched) return
        val p = proxy
        p.enable()
        p.toxics().all.forEach { it.remove() }
    }

    fun latency(ms: Long) { touched = true; clear(); if (ms > 0) proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, ms) }

    inline fun <T> withLatency(ms: Long, block: () -> T): T { latency(ms); try { return block() } finally { clear() } }

    fun resetPeerUpstream(afterBytes: Long? = null) {
        if (afterBytes != null) proxy.toxics().limitData("limit", ToxicDirection.UPSTREAM, afterBytes)
        else proxy.toxics().resetPeer("reset", ToxicDirection.UPSTREAM, 0)
    }

    fun timeout(direction: ToxicDirection = ToxicDirection.DOWNSTREAM) { proxy.toxics().timeout("timeout", direction, 0) }
}
