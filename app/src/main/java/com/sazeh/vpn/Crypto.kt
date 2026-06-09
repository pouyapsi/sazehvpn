package com.sazeh.vpn

import java.io.EOFException
import java.io.InputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.HmacKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * SazehVPN Crypto — AES-256-GCM + X25519 ECDH key exchange
 */
object SazehCrypto {

    private const val NONCE = 12
    private const val TAG   = 128
    private const val KEY   = 32

    // ── Key pair ──────────────────────────────────────────────────────────────

    class KeyPair internal constructor(
        val publicBytes: ByteArray,
        private val privateKey: java.security.PrivateKey,
    ) {
        fun deriveSharedKey(peerPub: ByteArray): ByteArray {
            val kf  = KeyFactory.getInstance("XDH")
            val spec = java.security.spec.XECPublicKeySpec(
                java.security.AlgorithmParameters.getInstance("XDH").apply {
                    init(java.security.spec.NamedParameterSpec("X25519"))
                }.getParameterSpec(java.security.spec.NamedParameterSpec::class.java),
                java.math.BigInteger(1, peerPub)
            )
            val ka = KeyAgreement.getInstance("XDH")
            ka.init(privateKey)
            ka.doPhase(kf.generatePublic(spec), true)
            return hkdf(ka.generateSecret(), "SazehVPN-v1".toByteArray())
        }
    }

    fun generateKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("XDH")
        kpg.initialize(java.security.spec.NamedParameterSpec("X25519"))
        val kp = kpg.generateKeyPair()
        // Raw 32-byte X25519 public key is the last 32 bytes of the SubjectPublicKeyInfo
        val rawPub = kp.public.encoded.takeLast(32).toByteArray()
        return KeyPair(rawPub, kp.private)
    }

    // ── Symmetric encrypt / decrypt ───────────────────────────────────────────

    fun encrypt(key: ByteArray, plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG, nonce))
        return nonce + c.doFinal(plain)
    }

    fun decrypt(key: ByteArray, data: ByteArray): ByteArray {
        require(data.size > NONCE) { "Ciphertext too short" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
               GCMParameterSpec(TAG, data, 0, NONCE))
        return c.doFinal(data, NONCE, data.size - NONCE)
    }

    // ── Frame helpers ─────────────────────────────────────────────────────────

    fun packFrame(data: ByteArray): ByteArray {
        val n = data.size
        return byteArrayOf(
            (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()
        ) + data
    }

    fun readFrameLen(h: ByteArray): Int =
        ((h[0].toInt() and 0xFF) shl 24) or ((h[1].toInt() and 0xFF) shl 16) or
        ((h[2].toInt() and 0xFF) shl 8)  or  (h[3].toInt() and 0xFF)

    // ── HKDF-SHA256 ───────────────────────────────────────────────────────────

    private fun hkdf(ikm: ByteArray, info: ByteArray, len: Int = KEY): ByteArray {
        val prk = hmac(ByteArray(32), ikm)
        val out = ByteArray(len); var pos = 0; var n = 1; var t = ByteArray(0)
        while (pos < len) {
            t = hmac(prk, t + info + byteArrayOf(n.toByte()))
            val cp = minOf(t.size, len - pos)
            System.arraycopy(t, 0, out, pos, cp); pos += cp; n++
        }
        return out
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").also {
            it.init(SecretKeySpec(key.ifEmpty { ByteArray(32) }, "HmacSHA256"))
        }.doFinal(data)
}

// ─── InputStream helper ───────────────────────────────────────────────────────

fun InputStream.readExact(n: Int): ByteArray {
    val buf = ByteArray(n); var off = 0
    while (off < n) {
        val r = read(buf, off, n - off)
        if (r == -1) throw EOFException("Stream ended after $off/$n bytes")
        off += r
    }
    return buf
}
