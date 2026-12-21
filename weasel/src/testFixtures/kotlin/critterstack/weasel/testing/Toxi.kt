package critterstack.weasel.testing

import critterstack.weasel.*

import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import eu.rekawek.toxiproxy.model.ToxicDirection

object Toxi {
    private val client by lazy { ToxiproxyClient("localhost", 18474) }
    val proxy: Proxy get() = client.getProxy(Db.proxyName)

    fun clear() {
        val p = proxy
        p.enable()
        p.toxics().all.forEach { it.remove() }
    }

    fun latency(ms: Long) { clear(); if (ms > 0) proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, ms) }

    inline fun <T> withLatency(ms: Long, block: () -> T): T { latency(ms); try { return block() } finally { clear() } }

    fun resetPeerUpstream(afterBytes: Long? = null) {
        if (afterBytes != null) proxy.toxics().limitData("limit", ToxicDirection.UPSTREAM, afterBytes)
        else proxy.toxics().resetPeer("reset", ToxicDirection.UPSTREAM, 0)
    }

    fun timeout(direction: ToxicDirection = ToxicDirection.DOWNSTREAM) { proxy.toxics().timeout("timeout", direction, 0) }
}
