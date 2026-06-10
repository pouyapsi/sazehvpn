package com.freedom.vpn

import android.util.Log
import kotlinx.coroutines.*
import java.net.Socket

private const val TAG = "SmartEngine"

data class RaceResult(val endpoint: Endpoint, val tunnel: TunnelClient, val latencyMs: Long)

class SmartEngine(
    private val protect: ((Socket) -> Boolean)? = null,
    private val ipLock: Boolean = false,
    private var onStatus: (String) -> Unit = {},
) {
    fun setListener(l: (String) -> Unit) { onStatus = l }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var active: TunnelClient? = null
    private var activeEp: Endpoint? = null
    private var monitorJob: Job? = null
    private var profile: VpnProfile? = null

    val isConnected get() = active?.isAlive == true
    val currentEndpoint get() = activeEp
    val latencyMs get() = active?.latencyMs ?: -1L

    suspend fun connect(profile: VpnProfile): Boolean {
        this.profile = profile
        val eps = profile.freedomEndpoints.ifEmpty {
            profile.endpoints.filter { it.type == ProtoType.FREEDOM_V1 }
        }.sortedByDescending { it.weight }

        if (eps.isEmpty()) {
            onStatus("No Freedom endpoints — import freedom_v1 or subscription")
            return false
        }

        onStatus("Racing ${eps.size} endpoint(s)...")
        val winner = raceEndpoints(eps) ?: run {
            onStatus("All endpoints failed")
            return false
        }

        active = winner.tunnel
        activeEp = winner.endpoint
        onStatus("Connected ${winner.endpoint.maskedHost}:${winner.endpoint.port} (${winner.latencyMs}ms)")
        startMonitor()
        return true
    }

    private suspend fun raceEndpoints(eps: List<Endpoint>): RaceResult? {
        val deferred = eps.map { ep ->
            scope.async {
                val t = TunnelClient(protect)
                val ws = ep.type == ProtoType.FREEDOM_WS
                if (t.connect(resolveHost(ep), ep.port, 18_000, wsMode = ws, wsPath = ep.path.ifEmpty { "/vpn" }))
                    RaceResult(ep, t, t.latencyMs) else {
                    t.close(); null
                }
            }
        }
        var winner: RaceResult? = null
        withTimeoutOrNull(15_000) {
            for (d in deferred) {
                val r = d.await()
                if (r != null) { winner = r; break }
            }
        }
        deferred.forEach { if (!it.isCompleted) it.cancel() }
        deferred.filter { it.isCompleted }.mapNotNull { runCatching { it.getCompleted() }.getOrNull() }
            .filter { it !== winner }.forEach { it.tunnel.close() }
        return winner
    }

    /** Cloudflare domain or IP */
    private fun resolveHost(ep: Endpoint): String =
        ep.sni.ifEmpty { ep.host }

    suspend fun benchmark(): Long {
        val t = active ?: return -1
        return t.ping()
    }

    private fun startMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var fails = 0
            while (isActive) {
                delay(30_000)
                val t = active ?: break
                if (!t.isAlive) {
                    fails++
                    if (fails >= 2 && !ipLock) failover()
                    continue
                }
                val ping = runCatching { t.ping() }.getOrDefault(9999)
                if (ping > 3000 && !ipLock) {
                    onStatus("Slow link (${ping}ms) — searching better route...")
                    failover()
                } else fails = 0
            }
        }
    }

    private suspend fun failover() {
        val p = profile ?: return
        onStatus("Failover...")
        active?.close()
        active = null
        val eps = p.freedomEndpoints.filter { it != activeEp }.ifEmpty { p.freedomEndpoints }
        val w = raceEndpoints(eps)
        if (w != null) {
            active = w.tunnel
            activeEp = w.endpoint
            onStatus("Failover OK → ${w.endpoint.maskedHost}:${w.endpoint.port}")
        } else onStatus("Failover failed")
    }

    fun tunnel(): TunnelClient? = active

    fun disconnect() {
        monitorJob?.cancel()
        active?.close()
        active = null
        activeEp = null
        scope.cancel()
    }
}
