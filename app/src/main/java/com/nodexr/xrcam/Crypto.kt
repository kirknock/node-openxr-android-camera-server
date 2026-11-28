package com.nodexr.xrcam

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The xrcam protocol's crypto, server side (PROTOCOL.md in this project): the handshake MACs, the HKDF
 * session keys and the AES-256-GCM records. The Node client's src/camera-stream/protocol.ts does the same; the
 * test vectors in CryptoTest.kt and tests/camera-protocol-smoke.ts keep the two in step.
 */
object Crypto {
    const val NONCE_BYTES = 32
    private const val COUNTER_BYTES = 8
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private val random = SecureRandom()

    fun newNonce(): ByteArray = ByteArray(NONCE_BYTES).also(random::nextBytes)

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    fun clientMac(key: ByteArray, serverNonce: ByteArray, clientNonce: ByteArray): ByteArray =
        hmac(key, "xrcam-c".toByteArray(Charsets.US_ASCII), serverNonce, clientNonce)

    fun serverMac(key: ByteArray, serverNonce: ByteArray, clientNonce: ByteArray): ByteArray =
        hmac(key, "xrcam-s".toByteArray(Charsets.US_ASCII), serverNonce, clientNonce)

    /** Constant time. */
    fun macEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    class SessionKeys(val s2c: ByteArray, val c2s: ByteArray)

    /** HKDF-SHA256 (RFC 5869) with one 32-byte output block per direction. */
    fun deriveSessionKeys(key: ByteArray, serverNonce: ByteArray, clientNonce: ByteArray): SessionKeys {
        val prk = hmac(serverNonce + clientNonce, key)
        fun expand(info: String) = hmac(prk, info.toByteArray(Charsets.US_ASCII), byteArrayOf(1))
        return SessionKeys(expand("xrcam-v1 s2c"), expand("xrcam-v1 c2s"))
    }

    class ProtocolException(message: String) : Exception(message)

    private fun gcmNonce(counter: Long): ByteArray = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()

    /** Seals the records of one direction; not thread-safe (callers keep seal and send in one lock, in order). */
    class RecordSealer(key: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var counter = 0L

        fun seal(plaintext: ByteArray, offset: Int = 0, length: Int = plaintext.size): ByteBuffer {
            val c = counter++
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, gcmNonce(c)))
            val out = ByteBuffer.allocate(COUNTER_BYTES + length + TAG_BYTES)
            out.putLong(c)
            cipher.doFinal(ByteBuffer.wrap(plaintext, offset, length), out)
            out.flip()
            return out
        }

        /** Seals [head] followed by [body] without concatenating them first (frames are large). */
        fun seal(head: ByteArray, body: ByteArray): ByteBuffer {
            val c = counter++
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, gcmNonce(c)))
            val out = ByteBuffer.allocate(COUNTER_BYTES + head.size + body.size + TAG_BYTES)
            out.putLong(c)
            cipher.update(ByteBuffer.wrap(head), out)
            cipher.doFinal(ByteBuffer.wrap(body), out)
            out.flip()
            return out
        }
    }

    /** Opens the records of one direction: anything but the next counter, or a bad tag, throws. */
    class RecordOpener(key: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var expected = 0L

        fun open(record: ByteBuffer): ByteArray {
            if (record.remaining() < COUNTER_BYTES + TAG_BYTES) throw ProtocolException("record too short")
            val c = record.getLong(record.position())
            if (c != expected) throw ProtocolException("record counter $c, expected $expected")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, gcmNonce(c)))
            val body = record.duplicate().apply { position(position() + COUNTER_BYTES) }
            val out = ByteBuffer.allocate(body.remaining() - TAG_BYTES)
            try {
                cipher.doFinal(body, out)
            } catch (_: AEADBadTagException) {
                throw ProtocolException("record authentication failed")
            }
            expected++
            return out.array()
        }
    }
}
