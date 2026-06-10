package com.freedom.vpn

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "FreedomWS"

/**
 * WebSocket transport — works through Cloudflare Proxied (orange cloud).
 * Connects wss://host/vpn and carries raw Freedom protocol frames.
 */
class WsTunnel {
    private var ws: WebSocket? = null
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val inbox = LinkedBlockingQueue<ByteArray>(256)
    private val open = AtomicBoolean(false)
    @Volatile var latencyMs = -1L
    @Volatile var isAlive = false

    suspend fun connect(host: String, port: Int, path: String, timeoutMs: Long = 15_000): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val t0 = System.currentTimeMillis()
                val scheme = if (port == 443 || port == 8443) "wss" else "ws"
                val url = "$scheme://$host:$port${path.ifEmpty { "/vpn" }}"
                val latch = java.util.concurrent.CountDownLatch(1)
                var ok = false

                val req = Request.Builder().url(url)
                    .header("User-Agent", "FreedomVPN/2.0")
                    .header("Origin", "https://$host")
                    .build()

                ws = client.newWebSocket(req, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        ok = true
                        open.set(true)
                        isAlive = true
                        latencyMs = System.currentTimeMillis() - t0
                        latch.countDown()
                        Log.i(TAG, "WS open $url ${latencyMs}ms")
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        inbox.offer(bytes.toByteArray())
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        isAlive = false
                        open.set(false)
                        latch.countDown()
                        Log.w(TAG, "WS fail: ${t.message}")
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        isAlive = false
                        open.set(false)
                    }
                })

                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || !ok) {
                    close()
                    return@withContext false
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Connect error: ${e.message}")
                close()
                false
            }
        }

    fun send(data: ByteArray) {
        ws?.send(ByteString.of(*data)) ?: throw IOException("WS closed")
    }

    fun recv(timeoutMs: Long = 30_000): ByteArray? =
        inbox.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun close() {
        isAlive = false
        open.set(false)
        runCatching { ws?.close(1000, "bye") }
        ws = null
        inbox.clear()
    }
}
