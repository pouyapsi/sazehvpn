package com.sazeh.vpn

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

private const val TAG = "SazehEngine"
private val MAGIC = "SZVPN1".toByteArray(Charsets.US_ASCII)

// ─── Tunnel interface ─────────────────────────────────────────────────────────

interface Tunnel {
    val protocol: Protocol
    var latencyMs: Long
    var isAlive: Boolean
    suspend fun connect(ep: ServerEndpoint, timeoutMs: Int = 8_000)
    suspend fun send(data: ByteArray)
    suspend fun recv(): ByteArray
    fun close()
}

// ─── SazehV1: AES-256-GCM over raw TCP ───────────────────────────────────────

class V1Tunnel : Tunnel {
    override val protocol = Protocol.SAZEH_V1
    override var latencyMs = 0L
    override var isAlive   = false
    private var sock: Socket? = null
    private var key: ByteArray? = null
    private lateinit var ins: InputStream
    private lateinit var outs: OutputStream

    override suspend fun connect(ep: ServerEndpoint, timeoutMs: Int) = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val s = Socket().also { it.connect(InetSocketAddress(ep.host, ep.port), timeoutMs) }
        s.soTimeout = 30_000; sock = s
        ins = s.getInputStream(); outs = s.getOutputStream()
        doHandshake()
        latencyMs = System.currentTimeMillis() - t0; isAlive = true
        Log.i(TAG, "V1 connected in ${latencyMs}ms → ${ep.maskedHost}:${ep.port}")
    }

    override suspend fun send(data: ByteArray) = withContext(Dispatchers.IO) {
        outs.write(SazehCrypto.packFrame(SazehCrypto.encrypt(key!!, data))); outs.flush()
    }
    override suspend fun recv(): ByteArray = withContext(Dispatchers.IO) {
        val h = ins.readExact(4)
        SazehCrypto.decrypt(key!!, ins.readExact(SazehCrypto.readFrameLen(h)))
    }
    override fun close() { isAlive = false; runCatching { sock?.close() } }

    private fun doHandshake() {
        val kp = SazehCrypto.generateKeyPair()
        val hello = byteArrayOf(0xC1.toByte()) + kp.publicBytes
        outs.write(SazehCrypto.packFrame(MAGIC + byteArrayOf(1) + hello)); outs.flush()
        val h = ins.readExact(4)
        val resp = ins.readExact(SazehCrypto.readFrameLen(h))
        check(resp.take(6).toByteArray().contentEquals(MAGIC)) { "Bad magic" }
        check(resp[7] == 0x51.toByte()) { "Expected SERVER_HELLO" }
        key = kp.deriveSharedKey(resp.copyOfRange(8, 40))
    }
}

// ─── SazehTLS: same protocol wrapped in TLS ───────────────────────────────────

class TlsTunnel : Tunnel {
    override val protocol = Protocol.SAZEH_TLS
    override var latencyMs = 0L
    override var isAlive   = false
    private var sock: javax.net.ssl.SSLSocket? = null
    private var key: ByteArray? = null
    private lateinit var ins: InputStream
    private lateinit var outs: OutputStream

    override suspend fun connect(ep: ServerEndpoint, timeoutMs: Int) = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val s = (factory.createSocket() as javax.net.ssl.SSLSocket).also {
            it.connect(InetSocketAddress(ep.host, ep.port), timeoutMs)
            it.soTimeout = 30_000
            it.enabledProtocols = it.supportedProtocols.filter { p -> p.startsWith("TLS") }.toTypedArray()
            it.startHandshake()
        }
        sock = s; ins = s.getInputStream(); outs = s.getOutputStream()
        doHandshake()
        latencyMs = System.currentTimeMillis() - t0; isAlive = true
        Log.i(TAG, "TLS connected in ${latencyMs}ms → ${ep.maskedHost}:${ep.port}")
    }

    override suspend fun send(data: ByteArray) = withContext(Dispatchers.IO) {
        outs.write(SazehCrypto.packFrame(SazehCrypto.encrypt(key!!, data))); outs.flush()
    }
    override suspend fun recv(): ByteArray = withContext(Dispatchers.IO) {
        val h = ins.readExact(4)
        SazehCrypto.decrypt(key!!, ins.readExact(SazehCrypto.readFrameLen(h)))
    }
    override fun close() { isAlive = false; runCatching { sock?.close() } }

    private fun doHandshake() {
        val kp = SazehCrypto.generateKeyPair()
        outs.write(SazehCrypto.packFrame(MAGIC + byteArrayOf(1, 0xC1.toByte()) + kp.publicBytes))
        outs.flush()
        val h = ins.readExact(4)
        val resp = ins.readExact(SazehCrypto.readFrameLen(h))
        check(resp.take(6).toByteArray().contentEquals(MAGIC)) { "Bad magic (TLS)" }
        key = kp.deriveSharedKey(resp.copyOfRange(8, 40))
    }
}

// ─── SazehHTTP: traffic disguised as HTTP/1.1 WebSocket upgrade ───────────────

class HttpTunnel : Tunnel {
    override val protocol = Protocol.SAZEH_HTTP
    override var latencyMs = 0L
    override var isAlive   = false
    private var sock: Socket? = null
    private var key: ByteArray? = null
    private lateinit var ins: InputStream
    private lateinit var outs: OutputStream

    override suspend fun connect(ep: ServerEndpoint, timeoutMs: Int) = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val s = Socket().also { it.connect(InetSocketAddress(ep.host, ep.port), timeoutMs) }
        s.soTimeout = 30_000; sock = s
        ins = s.getInputStream(); outs = s.getOutputStream()
        doHttpUpgrade(ep.host)
        latencyMs = System.currentTimeMillis() - t0; isAlive = true
        Log.i(TAG, "HTTP connected in ${latencyMs}ms → ${ep.maskedHost}:${ep.port}")
    }

    override suspend fun send(data: ByteArray) = withContext(Dispatchers.IO) {
        outs.write(SazehCrypto.packFrame(SazehCrypto.encrypt(key!!, data))); outs.flush()
    }
    override suspend fun recv(): ByteArray = withContext(Dispatchers.IO) {
        val h = ins.readExact(4)
        SazehCrypto.decrypt(key!!, ins.readExact(SazehCrypto.readFrameLen(h)))
    }
    override fun close() { isAlive = false; runCatching { sock?.close() } }

    private fun doHttpUpgrade(host: String) {
        val kp  = SazehCrypto.generateKeyPair()
        val pub = Base64.encodeToString(kp.publicBytes, Base64.NO_WRAP)
        val req = "GET / HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\n" +
                  "Connection: Upgrade\r\nSec-WebSocket-Key: $pub\r\n" +
                  "Sec-WebSocket-Version: 13\r\n\r\n"
        outs.write(req.toByteArray(Charsets.US_ASCII)); outs.flush()

        // Read HTTP response headers
        val sb = StringBuilder()
        while (true) {
            val b = ins.read(); if (b == -1) error("Connection closed during upgrade")
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        val resp = sb.toString()
        check(resp.startsWith("HTTP/1.1 101")) { "HTTP upgrade rejected" }
        val accept = resp.lines().firstOrNull { it.startsWith("Sec-WebSocket-Accept:") }
            ?: error("Missing Sec-WebSocket-Accept")
        val serverPub = Base64.decode(accept.removePrefix("Sec-WebSocket-Accept:").trim(), Base64.DEFAULT)
        key = kp.deriveSharedKey(serverPub.copyOf(32))
    }
}

// ─── Smart Multi-Protocol Engine ─────────────────────────────────────────────

/**
 * Races all endpoints in parallel. Uses the fastest winner.
 * Automatically fails over to the next best if the active tunnel dies.
 */
class MultiProtocolEngine(
    private val profile: VpnProfile,
    private val onStatus: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var active: Tunnel? = null
    private var healthJob: Job? = null

    val isConnected  get() = active?.isAlive == true
    val activeProto  get() = active?.protocol
    val latencyMs    get() = active?.latencyMs ?: -1L

    suspend fun connect(): Boolean {
        val endpoints = profile.endpoints.sortedByDescending { it.weight }
        if (endpoints.isEmpty()) { onStatus("No endpoints"); return false }
        onStatus("Racing ${endpoints.size} endpoint(s)…")

        // Launch all connection attempts in parallel
        val jobs = endpoints.map { ep ->
            scope.async {
                val tunnel = makeTunnel(ep.protocol)
                try { tunnel.connect(ep); tunnel } catch (e: Exception) {
                    Log.w(TAG, "${ep.protocol} @ ${ep.maskedHost}: ${e.message}")
                    tunnel.close(); null
                }
            }
        }

        // Wait up to 10s for the first success
        var winner: Tunnel? = null
        withTimeoutOrNull(10_000L) {
            for (job in jobs) {
                val result = job.await()
                if (result != null) { winner = result; break }
            }
        }
        // Cancel remaining and close losing tunnels
        jobs.forEach { if (!it.isCompleted) it.cancel() }
        jobs.filter { it.isCompleted }.mapNotNull { it.getCompleted() }
            .filter { it !== winner }.forEach { it.close() }

        if (winner == null) { onStatus("All protocols failed"); return false }

        active = winner
        onStatus("Connected via ${winner!!.protocol.displayName} (${winner!!.latencyMs}ms)")
        startHealthCheck()
        return true
    }

    suspend fun send(data: ByteArray) {
        active?.send(data) ?: error("Not connected")
    }

    suspend fun recv(): ByteArray = active?.recv() ?: ByteArray(0)

    fun disconnect() {
        healthJob?.cancel()
        active?.close(); active = null
        scope.cancel()
    }

    private fun startHealthCheck() {
        healthJob = scope.launch {
            while (isActive) {
                delay(30_000)
                if (active?.isAlive == false) {
                    onStatus("Tunnel dead — failing over…")
                    failover()
                }
            }
        }
    }

    private suspend fun failover() {
        val dead = active?.protocol
        active?.close(); active = null
        val fallbacks = profile.endpoints.filter { it.protocol != dead }
            .ifEmpty { profile.endpoints }
        for (ep in fallbacks.sortedByDescending { it.weight }) {
            val t = makeTunnel(ep.protocol)
            try {
                t.connect(ep, 6_000)
                active = t
                onStatus("Failover → ${t.protocol.displayName} (${t.latencyMs}ms)")
                return
            } catch (e: Exception) {
                t.close()
            }
        }
        onStatus("Failover failed — all endpoints unreachable")
    }

    private fun makeTunnel(p: Protocol): Tunnel = when (p) {
        Protocol.SAZEH_V1   -> V1Tunnel()
        Protocol.SAZEH_TLS  -> TlsTunnel()
        Protocol.SAZEH_HTTP -> HttpTunnel()
    }
}
