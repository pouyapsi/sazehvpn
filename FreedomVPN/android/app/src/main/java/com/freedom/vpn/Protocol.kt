package com.freedom.vpn

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {
    val MAGIC = "SZVPN1".toByteArray(Charsets.US_ASCII)
    const val VERSION: Byte = 1
    const val CLIENT_HELLO: Byte = 0xC1.toByte()
    const val SERVER_HELLO: Byte = 0x51.toByte()

    const val CMD_CONNECT = 0x01
    const val CMD_DATA    = 0x02
    const val CMD_PING    = 0x03
    const val CMD_CLOSE   = 0x04

    const val STATUS_OK    = 0x10
    const val STATUS_DATA  = 0x11
    const val STATUS_ERROR = 0x12
    const val STATUS_PONG  = 0x13

    data class Message(val type: Int, val connId: Int, val payload: ByteArray)

    fun encodeMessage(type: Int, connId: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(9 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(type.toByte())
        buf.putInt(connId)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    fun decodeMessage(data: ByteArray): Message {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val type = buf.get().toInt() and 0xFF
        val connId = buf.int
        val len = buf.int
        val payload = ByteArray(len)
        buf.get(payload)
        return Message(type, connId, payload)
    }

    fun encodeConnect(host: String, port: Int): ByteArray {
        val hb = host.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(3 + hb.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(hb.size.toByte())
        buf.putShort(port.toShort())
        buf.put(hb)
        return buf.array()
    }
}
