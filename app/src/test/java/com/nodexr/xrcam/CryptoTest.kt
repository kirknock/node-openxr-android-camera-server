package com.nodexr.xrcam

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The test vectors of PROTOCOL.md (the Node client's tests/camera-protocol-smoke.ts checks the same ones). */
class CryptoTest {
    private val key = "xrcam-test-key-0123456789".toByteArray(Charsets.UTF_8)
    private val sN = ByteArray(32) { it.toByte() }
    private val cN = ByteArray(32) { (it + 32).toByte() }
    private val plain = byteArrayOf(1) + "hello".toByteArray()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun hex(b: ByteBuffer) = hex(ByteArray(b.remaining()).also { b.duplicate().get(it) })

    @Test
    fun macs() {
        assertEquals("ba5a851eb600ec9b8bfc4942d977e6451cef278176bf15af61575279d9235c2e", hex(Crypto.clientMac(key, sN, cN)))
        assertEquals("68d8db7d7f813172abfd9a46bb960ed2077d58a29dcdd1f37cb2ba53970e9405", hex(Crypto.serverMac(key, sN, cN)))
        assertTrue(Crypto.macEquals(Crypto.clientMac(key, sN, cN), Crypto.clientMac(key, sN, cN)))
        assertFalse(Crypto.macEquals(Crypto.clientMac(key, sN, cN), Crypto.serverMac(key, sN, cN)))
    }

    @Test
    fun sessionKeys() {
        val k = Crypto.deriveSessionKeys(key, sN, cN)
        assertEquals("39a423fa59c5392aea65b2b81bd3a065b3e6748b1417f2c3a9d3a83b59f757e3", hex(k.s2c))
        assertEquals("265ceb79a2aa534d0d1c9a641fa89d55d006b8319aca59589a20df1477dc3a26", hex(k.c2s))
    }

    @Test
    fun records() {
        val k = Crypto.deriveSessionKeys(key, sN, cN)
        val sealer = Crypto.RecordSealer(k.s2c)
        val r0 = sealer.seal(plain)
        // The two-part seal used for frames gives the same bytes as one part.
        val r1 = sealer.seal(plain.copyOfRange(0, 1), plain.copyOfRange(1, plain.size))
        assertEquals("00000000000000005134384b22f82a3653da3fe724d90c01b6eca1f8e9ad", hex(r0))
        assertEquals("0000000000000001892d20d52ff930c28d7bbd5976b2a199b22811e1b40d", hex(r1))

        assertFailsWith<Crypto.ProtocolException> { Crypto.RecordOpener(k.s2c).open(r1.duplicate()) }
        val opener = Crypto.RecordOpener(k.s2c)
        assertContentEquals(plain, opener.open(r0.duplicate()))
        assertContentEquals(plain, opener.open(r1.duplicate()))
        assertFailsWith<Crypto.ProtocolException> { opener.open(r1.duplicate()) }
        val tampered = ByteArray(r0.remaining()).also { r0.duplicate().get(it) }
        tampered[10] = (tampered[10].toInt() xor 1).toByte()
        assertFailsWith<Crypto.ProtocolException> { Crypto.RecordOpener(k.s2c).open(ByteBuffer.wrap(tampered)) }
        assertFailsWith<Crypto.ProtocolException> { Crypto.RecordOpener(k.c2s).open(r0.duplicate()) }
    }

    @Test
    fun spsDetection() {
        assertTrue(H264Encoder.startsWithSps(byteArrayOf(0, 0, 0, 1, 0x67, 0x42)))
        assertTrue(H264Encoder.startsWithSps(byteArrayOf(0, 0, 1, 0x27)))
        assertFalse(H264Encoder.startsWithSps(byteArrayOf(0, 0, 0, 1, 0x65, 0)))
        assertFalse(H264Encoder.startsWithSps(byteArrayOf(1, 2, 3)))
    }
}
