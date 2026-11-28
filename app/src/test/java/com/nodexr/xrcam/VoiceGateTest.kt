package com.nodexr.xrcam

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The voice gate (PROTOCOL.md section 8) and the audio wire format's test vector. */
class VoiceGateTest {
    /** What the gate passed: "s<segment>" for a segment's first frame, then the frames' pts, and "e<segment>" at its end. */
    private class Log : VoiceGate.Sink {
        val events = mutableListOf<String>()
        override fun frame(segment: Int, first: Boolean, samples: ShortArray, ptsUs: Long) {
            if (first) events += "s$segment"
            events += ptsUs.toString()
        }
        override fun end(segment: Int) {
            events += "e$segment"
        }
    }

    private val quiet = -70.0
    private val loud = -20.0

    /** Pushes frames numbered from [from] (their pts), at [level]. */
    private fun VoiceGate.feed(from: Int, count: Int, level: Double) {
        for (i in from until from + count) push(ShortArray(4), i.toLong(), level)
    }

    @Test
    fun silenceSendsNothing() {
        val log = Log()
        VoiceGate(-45.0, 300, 600, log).feed(0, 100, quiet)
        assertTrue(log.events.isEmpty())
    }

    @Test
    fun burstSendsPrerollBurstAndHangover() {
        val log = Log()
        val gate = VoiceGate(-45.0, 60, 100, log) // 3 frames of pre-roll, 5 of hangover
        gate.feed(0, 10, quiet)
        gate.feed(10, 4, loud)
        gate.feed(14, 20, quiet)
        // Pre-roll 7..9, the burst 10..13, the hangover 14..18; frame 19 (the 6th quiet one) ends it.
        assertEquals(listOf("s1") + (7..18).map { it.toString() } + "e1", log.events)
        assertTrue(!gate.open)
    }

    @Test
    fun loudFrameInHangoverKeepsItOpen() {
        val log = Log()
        val gate = VoiceGate(-45.0, 0, 60, log) // 3 frames of hangover
        gate.feed(0, 1, loud)
        gate.feed(1, 3, quiet)
        gate.feed(4, 1, loud)
        gate.feed(5, 4, quiet)
        assertEquals(listOf("s1", "0", "1", "2", "3", "4", "5", "6", "7", "e1"), log.events)
    }

    @Test
    fun segmentsAreNumberedAndPrerollRefills() {
        val log = Log()
        val gate = VoiceGate(-45.0, 40, 0, log) // 2 frames of pre-roll, no hangover
        gate.feed(0, 5, quiet)
        gate.feed(5, 1, loud)
        gate.feed(6, 1, quiet) // ends segment 1, and is held for the next pre-roll
        gate.feed(7, 1, quiet)
        gate.feed(8, 1, loud)
        gate.feed(9, 1, quiet)
        assertEquals(listOf("s1", "3", "4", "5", "e1", "s2", "6", "7", "8", "e2"), log.events)
        assertEquals(2, gate.segment)
    }

    @Test
    fun nullThresholdPassesEverythingAsOneSegment() {
        val log = Log()
        val gate = VoiceGate(null, 300, 600, log)
        gate.feed(0, 3, VoiceGate.FLOOR_DBFS)
        gate.feed(3, 2, loud)
        gate.close()
        assertEquals(listOf("s1", "0", "1", "2", "3", "4", "e1"), log.events)
    }

    @Test
    fun reconfigureRaisesTheThresholdLive() {
        val log = Log()
        val gate = VoiceGate(-45.0, 0, 0, log)
        gate.feed(0, 1, -30.0)
        gate.configure(-25.0, 0, 0)
        gate.feed(1, 1, -30.0) // now below: ends the segment
        gate.feed(2, 1, -30.0)
        assertEquals(listOf("s1", "0", "e1"), log.events)
    }

    @Test
    fun levels() {
        assertEquals(VoiceGate.FLOOR_DBFS, VoiceGate.rmsDbfs(ShortArray(160)))
        assertEquals(0.0, VoiceGate.peakDbfs(shortArrayOf(-32768)), 1e-9)
        // A square wave at half scale: RMS and peak are both -6.02 dBFS.
        val half = ShortArray(160) { if (it % 2 == 0) 16384 else -16384 }
        assertEquals(-6.02, VoiceGate.rmsDbfs(half), 0.01)
        assertEquals(-6.02, VoiceGate.peakDbfs(half), 0.01)
    }

    @Test
    fun audioDataVector() {
        // PROTOCOL.md section 9: flags 01, segment 7, seq 258, ptsUs 1000000, then the samples 1, 32767.
        val expected = "06" + "01" + "00000007" + "00000102" + "00000000000f4240"
        val header = Protocol.audioDataHeader(Protocol.AUDIO_SEGMENT_START, 7, 258, 1_000_000)
        assertEquals(expected, header.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun opusHead() {
        val head = Protocol.opusHead(312)
        assertContentEquals("OpusHead".toByteArray(), head.copyOfRange(0, 8))
        assertContentEquals(byteArrayOf(1, 1, 0x38, 0x01, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0), head.copyOfRange(8, 19))
    }

    @Test
    fun audioStateJson() {
        val r = AudioCaps.Request(AudioCaps.PCM, 16000, 256000, AudioCaps.VOICE_RECOGNITION, AudioInputs.BUILTIN, -45.0, 300, 600, true)
        assertEquals(
            """{"on":true,"codec":"pcm_s16le","sampleRate":16000,"bitrateBps":256000,"source":"voice_recognition",""" +
                """"input":"builtin","thresholdDbfs":-45.0,"prerollMs":300,"hangoverMs":600,"levels":true,"silenced":false,"error":null}""",
            String(Protocol.audioStatePayload(r, null, null, false, null)).substring(1),
        )
        assertEquals("""{"on":false,"error":"no \"mic\""}""", String(Protocol.audioStatePayload(null, null, null, false, "no \"mic\"")).substring(1))
    }
}
