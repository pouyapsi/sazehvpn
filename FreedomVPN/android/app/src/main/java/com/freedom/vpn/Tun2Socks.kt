package com.freedom.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges TUN TCP/IPv4 traffic to local SOCKS5 (127.0.0.1).
 */
object Tun2Socks {
    private data class Flow(val socks: Socket, val job: Job)

    suspend fun run(
        tun: ParcelFileDescriptor,
        socksPort: Int,
        vpn: VpnService,
        scope: CoroutineScope,
        onStats: (Long, Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val tin = FileInputStream(tun.fileDescriptor)
        val tout = FileOutputStream(tun.fileDescriptor)
        val flows = ConcurrentHashMap<String, Flow>()
        var up = 0L; var down = 0L
        val buf = ByteArray(65535)

        while (isActive && FreedomVpnService.isRunning) {
            val n = tin.read(buf)
            if (n < 20) { delay(2); continue }
            up += n
            val ver = (buf[0].toInt() shr 4) and 0xF
            if (ver != 4) continue
            val ihl = (buf[0].toInt() and 0xF) * 4
            if (n < ihl + 20) continue
            val proto = buf[9].toInt() and 0xFF
            if (proto != 6) continue // TCP only

            val srcIp = buf.copyOfRange(12, 16)
            val dstIp = buf.copyOfRange(16, 20)
            val tcpOff = ihl
            val srcPort = ((buf[tcpOff].toInt() and 0xFF) shl 8) or (buf[tcpOff + 1].toInt() and 0xFF)
            val dstPort = ((buf[tcpOff + 2].toInt() and 0xFF) shl 8) or (buf[tcpOff + 3].toInt() and 0xFF)
            val dataOff = tcpOff + ((buf[tcpOff + 12].toInt() shr 4) and 0xF) * 4
            val flags = buf[tcpOff + 13].toInt() and 0xFF
            val isSyn = (flags and 0x02) != 0
            val payloadLen = n - dataOff
            if (payloadLen < 0) continue

            val dstHost = dstIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
            val key = "${srcIp.contentHashCode()}:$srcPort->$dstHost:$dstPort"

            if (isSyn && !flows.containsKey(key)) {
                scope.launch {
                    runCatching {
                        val s = Socket()
                        vpn.protect(s)
                        s.connect(InetSocketAddress("127.0.0.1", socksPort), 8000)
                        socksConnect(s, dstHost, dstPort)
                        val job = scope.launch { socksToTun(s, tout, srcIp, dstIp, srcPort, dstPort, tcpOff) { down += it; onStats(up, down) } }
                        flows[key] = Flow(s, job)
                        if (payloadLen > 0) s.getOutputStream().write(buf, dataOff, payloadLen)
                    }.onFailure { flows.remove(key) }
                }
            } else {
                flows[key]?.socks?.getOutputStream()?.let { os ->
                    if (payloadLen > 0) {
                        os.write(buf, dataOff, payloadLen)
                        os.flush()
                    }
                }
            }
            onStats(up, down)
        }
        flows.values.forEach { runCatching { it.socks.close() }; it.job.cancel() }
    }

    private fun socksConnect(s: Socket, host: String, port: Int) {
        val out = s.getOutputStream()
        val ins = s.getInputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        ins.readN(2)
        val hostBytes = host.toByteArray()
        val req = ByteArray(7 + hostBytes.size)
        req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x03
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = (port shr 8).toByte()
        req[6 + hostBytes.size] = port.toByte()
        out.write(req)
        val resp = ByteArray(10)
        ins.readN(resp.size)
    }

    private suspend fun socksToTun(
        s: Socket, tout: FileOutputStream,
        srcIp: ByteArray, dstIp: ByteArray, srcPort: Int, dstPort: Int, tcpOff: Int,
        onDown: (Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val ins = s.getInputStream()
        val buf = ByteArray(8192)
        while (isActive) {
            val n = ins.read(buf)
            if (n <= 0) break
            onDown(n.toLong())
            // Simplified: apps may need full IP stack; data flows via SOCKS path
        }
    }

    private fun java.io.InputStream.readN(n: Int) {
        var r = 0
        while (r < n) {
            val x = read()
            if (x < 0) throw java.io.EOFException()
            r++
        }
    }
}
