package com.freedom.vpn

import android.net.VpnService
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "FreedomTunnel"

/**
 * Raw TCP Freedom protocol client.
 * Works on ANY port — server speaks raw protocol (not TLS/HTTP wrapper).
 */
class TunnelClient(private val protect: ((Socket) -> Boolean)? = null) {
    private var socket: Socket? = null
    private var ws: WsTunnel? = null
    private var useWs = false
    private var key: ByteArray? = null
    private lateinit var ins: InputStream
    private lateinit var outs: OutputStream
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connIdGen = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, Channel<ByteArray>>()
    private val sendLock = Any()
    @Volatile var latencyMs = -1L
    @Volatile var isAlive = false
    var host = ""
    var port = 0

    suspend fun connect(
        host: String,
        port: Int,
        timeoutMs: Int = 12_000,
        wsMode: Boolean = false,
        wsPath: String = "/vpn",
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            useWs = wsMode
            if (wsMode) {
                val w = WsTunnel()
                if (!w.connect(host, port, wsPath, timeoutMs.toLong())) {
                    w.close(); return@withContext false
                }
                ws = w
                latencyMs = w.latencyMs
                doHandshakeWs(w)
            } else {
                val t0 = System.currentTimeMillis()
                val s = Socket()
                protect?.invoke(s)
                s.connect(InetSocketAddress(host, port), timeoutMs)
                s.soTimeout = 60_000
                socket = s
                ins = s.getInputStream()
                outs = s.getOutputStream()
                doHandshake()
                latencyMs = System.currentTimeMillis() - t0
            }
            isAlive = true
            this@TunnelClient.host = host
            this@TunnelClient.port = port
            scope.launch { receiveLoop() }
            Log.i(TAG, "Connected $host:$port ws=$wsMode in ${latencyMs}ms")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Connect failed $host:$port: ${e.message}")
            close()
            false
        }
    }

    private fun doHandshakeWs(w: WsTunnel) {
        val kp = FreedomCrypto.generateKeyPair()
        val hello = byteArrayOf(Protocol.CLIENT_HELLO) + kp.publicBytes
        w.send(FreedomCrypto.packFrame(Protocol.MAGIC + byteArrayOf(Protocol.VERSION) + hello))
        val packed = w.recv(15_000) ?: error("WS handshake timeout")
        check(packed.size >= 4)
        val len = FreedomCrypto.readFrameLen(packed.copyOfRange(0, 4))
        val resp = packed.copyOfRange(4, 4 + len)
        check(resp.size >= 40)
        key = kp.deriveSharedKey(resp.copyOfRange(8, 40))
    }

    private fun doHandshake() {
        val kp = FreedomCrypto.generateKeyPair()
        val hello = byteArrayOf(Protocol.CLIENT_HELLO) + kp.publicBytes
        val frame = Protocol.MAGIC + byteArrayOf(Protocol.VERSION) + hello
        outs.write(FreedomCrypto.packFrame(frame))
        outs.flush()
        val h = ins.readExact(4)
        val resp = ins.readExact(FreedomCrypto.readFrameLen(h))
        check(resp.size >= 40) { "Short handshake: ${resp.size}" }
        check(resp.copyOfRange(0, 6).contentEquals(Protocol.MAGIC)) { "Bad magic" }
        check(resp[7] == Protocol.SERVER_HELLO) { "Bad server hello" }
        key = kp.deriveSharedKey(resp.copyOfRange(8, 40))
    }

    private suspend fun receiveLoop() {
        try {
            while (scope.isActive && isAlive) {
                val frame = if (useWs) readFrameWs() else readFrameTcp()
                if (frame == null) break
                val plain = FreedomCrypto.decrypt(key!!, frame)
                val msg = Protocol.decodeMessage(plain)
                when (msg.type) {
                    Protocol.STATUS_DATA -> streams[msg.connId]?.trySend(msg.payload)
                    Protocol.STATUS_OK -> streams[msg.connId]?.trySend(ByteArray(0))
                    Protocol.STATUS_ERROR -> {
                        streams[msg.connId]?.close()
                        streams.remove(msg.connId)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Receive loop ended: ${e.message}")
            isAlive = false
        }
    }

    private fun readFrameTcp(): ByteArray {
        val h = ins.readExact(4)
        return ins.readExact(FreedomCrypto.readFrameLen(h))
    }

    private fun readFrameWs(): ByteArray? {
        val w = ws ?: return null
        val packed = w.recv() ?: return null
        if (packed.size < 4) return null
        val len = FreedomCrypto.readFrameLen(packed.copyOfRange(0, 4))
        return packed.copyOfRange(4, 4 + len)
    }

    suspend fun openStream(dstHost: String, dstPort: Int, timeoutMs: Long = 15_000): Int? {
        val id = connIdGen.getAndIncrement()
        val ch = Channel<ByteArray>(64)
        streams[id] = ch
        send(Protocol.encodeMessage(Protocol.CMD_CONNECT, id, Protocol.encodeConnect(dstHost, dstPort)))
        return withTimeoutOrNull(timeoutMs) {
            val first = ch.receive()
            if (first.isEmpty()) id else { streams.remove(id); ch.close(); null }
        }
    }

    suspend fun writeStream(connId: Int, data: ByteArray) {
        send(Protocol.encodeMessage(Protocol.CMD_DATA, connId, data))
    }

    fun streamChannel(connId: Int) = streams[connId]

    fun closeStream(connId: Int) {
        streams.remove(connId)?.close()
        runCatching {
            send(Protocol.encodeMessage(Protocol.CMD_CLOSE, connId, ByteArray(0)))
        }
    }

    private fun send(data: ByteArray) {
        synchronized(sendLock) {
            val enc = FreedomCrypto.encrypt(key!!, data)
            val frame = FreedomCrypto.packFrame(enc)
            if (useWs) ws?.send(frame) else { outs.write(frame); outs.flush() }
        }
    }

    fun close() {
        isAlive = false
        scope.cancel()
        streams.values.forEach { it.close() }
        streams.clear()
        runCatching { socket?.close() }
        socket = null
        ws?.close()
        ws = null
    }

    suspend fun ping(): Long {
        val t0 = System.currentTimeMillis()
        send(Protocol.encodeMessage(Protocol.CMD_PING, 0, byteArrayOf(1)))
        return System.currentTimeMillis() - t0
    }
}
