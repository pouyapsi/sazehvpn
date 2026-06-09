package com.sazeh.vpn

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.ECIESKEMExtractor
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter
import java.io.EOFException
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SazehVPN Crypto — AES-256-GCM + X25519 via BouncyCastle (API 26+ compatible)
 */
object SazehCrypto {

    private const val NONCE_LEN = 12
    private const val TAG_LEN   = 128
    private const val KEY_LEN   = 32

    // ── Key pair ──────────────────────────────────────────────────────────────

    class KeyPair(
        val publicBytes: ByteArray,
        private val privParams: X25519PrivateKeyParameters,
    ) {
        fun deriveSharedKey(peerPub: ByteArray): ByteArray {
            val agreement = X25519Agreement()
            agreement.init(privParams)
            val shared = ByteArray(agreement.agreementSize)
            agreement.calculateAgreement(X25519PublicKeyParameters(peerPub), shared, 0)
            return hkdf(shared, "SazehVPN-v1".toByteArray())
        }
    }

    fun generateKeyPair(): KeyPair {
        val gen = X25519KeyPairGenerator()
        gen.init(X25519KeyGenerationParameters(SecureRandom()))
        val kp      = gen.generateKeyPair()
        val priv    = kp.private  as X25519PrivateKeyParameters
        val pub     = kp.public   as X25519PublicKeyParameters
        return KeyPair(pub.encoded, priv)
    }

    // ── Symmetric encrypt / decrypt (standard JCE - works on all API levels) ──

    fun encrypt(key: ByteArray, plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN, nonce))
        return nonce + c.doFinal(plain)
    }

    fun decrypt(key: ByteArray, data: ByteArray): ByteArray {
        require(data.size > NONCE_LEN) { "Ciphertext too short" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
               GCMParameterSpec(TAG_LEN, data, 0, NONCE_LEN))
        return c.doFinal(data, NONCE_LEN, data.size - NONCE_LEN)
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

    // ── HKDF-SHA256 (BouncyCastle HMac) ──────────────────────────────────────

    private fun hkdf(ikm: ByteArray, info: ByteArray, len: Int = KEY_LEN): ByteArray {
        val prk = hmac(ByteArray(32), ikm)
        val out = ByteArray(len); var pos = 0; var n = 1; var t = ByteArray(0)
        while (pos < len) {
            t = hmac(prk, t + info + byteArrayOf(n.toByte()))
            val cp = minOf(t.size, len - pos)
            System.arraycopy(t, 0, out, pos, cp); pos += cp; n++
        }
        return out
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val effectiveKey = if (key.isEmpty()) ByteArray(32) else key
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(effectiveKey))
        mac.update(data, 0, data.size)
        val out = ByteArray(mac.macSize)
        mac.doFinal(out, 0)
        return out
    }
}

// ── InputStream helper ────────────────────────────────────────────────────────

fun InputStream.readExact(n: Int): ByteArray {
    val buf = ByteArray(n); var off = 0
    while (off < n) {
        val r = read(buf, off, n - off)
        if (r == -1) throw EOFException("Stream ended after $off/$n bytes")
        off += r
    }
    return buf
}
