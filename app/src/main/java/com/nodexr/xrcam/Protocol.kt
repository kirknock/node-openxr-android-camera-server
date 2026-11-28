package com.nodexr.xrcam

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale

/** Message types, close codes and payload encoding of the xrcam protocol (PROTOCOL.md in this project). */
object Protocol {
    const val VERSION = 2
    const val PATH = "/xrcam"
    const val DEFAULT_PORT = 8787

    const val MSG_CONFIG: Byte = 0x01
    const val MSG_FRAME: Byte = 0x02
    const val MSG_CAPABILITIES: Byte = 0x03
    const val MSG_STATE: Byte = 0x04
    const val MSG_AUDIO_STATE: Byte = 0x05
    const val MSG_AUDIO_DATA: Byte = 0x06
    const val MSG_AUDIO_LEVEL: Byte = 0x07
    const val MSG_REQUEST_KEYFRAME: Byte = 0x10
    const val MSG_STATS: Byte = 0x11
    const val MSG_GET_CAPABILITIES: Byte = 0x12
    const val MSG_START: Byte = 0x13
    const val MSG_STOP: Byte = 0x14
    const val MSG_AUDIO_START: Byte = 0x15
    const val MSG_AUDIO_STOP: Byte = 0x16

    /** AUDIO_DATA flags. */
    const val AUDIO_SEGMENT_START = 1
    const val AUDIO_SEGMENT_END = 2
    const val AUDIO_HEADER_BYTES = 18

    const val CLOSE_PROTOCOL = 4400
    const val CLOSE_AUTH = 4401
    const val CLOSE_TIMEOUT = 4408
    const val CLOSE_REPLACED = 4409

    /**
     * [fps]: the rate sent. [rotation]: degrees clockwise (0/90/180/270) that turn the pictures upright; see
     * PictureRotation. [native]: the camera makes this size itself (not GlScaler).
     */
    data class StreamConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateBps: Int,
        val profile: String,
        val rotation: Int = 0,
        val native: Boolean = true,
    )

    fun configPayload(c: StreamConfig): ByteArray {
        // Hand-written: org.json is a stub in JVM unit tests, and the fields are plain numbers and one word.
        val json = """{"codec":"h264","width":${c.width},"height":${c.height},"fps":${c.fps},""" +
            """"bitrateBps":${c.bitrateBps},"profile":"${c.profile}","rotation":${c.rotation},"native":${c.native}}"""
        return byteArrayOf(MSG_CONFIG) + json.toByteArray(Charsets.UTF_8)
    }

    /** [json]: the Capabilities document, sent as it is. */
    fun capabilitiesPayload(json: String): ByteArray = byteArrayOf(MSG_CAPABILITIES) + json.toByteArray(Charsets.UTF_8)

    fun statePayload(streaming: Boolean, error: String?): ByteArray {
        val e = if (error == null) "null" else quote(error)
        return byteArrayOf(MSG_STATE) + """{"streaming":$streaming,"error":$e}""".toByteArray(Charsets.UTF_8)
    }

    /** A JSON string literal. */
    fun quote(s: String): String = buildString {
        append('"')
        for (ch in s) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }

    /** The 10 bytes before a frame's access unit: type, flags, pts. */
    fun frameHeader(keyframe: Boolean, ptsUs: Long): ByteArray =
        ByteBuffer.allocate(10).put(MSG_FRAME).put(if (keyframe) 1 else 0).putLong(ptsUs).array()

    /**
     * AUDIO_STATE: the audio running as [r] (with Opus, its [opusHead] for the decoder), or off when [r] is null;
     * [error] says why a request was refused or the audio stopped.
     */
    /** [source] is what Android records with (AudioCaps.Request.effectiveSource). */
    fun audioStatePayload(r: AudioCaps.Request?, source: String?, opusHead: ByteArray?, silenced: Boolean, error: String?): ByteArray {
        val e = if (error == null) "null" else quote(error)
        val json = if (r == null) {
            """{"on":false,"error":$e}"""
        } else {
            val t = r.thresholdDbfs?.let { "%.1f".format(Locale.ROOT, it) } ?: "null"
            val head = opusHead?.let { ""","opusHead":"${Base64.getEncoder().encodeToString(it)}"""" } ?: ""
            """{"on":true,"codec":"${r.codec}","sampleRate":${r.sampleRate},"bitrateBps":${r.bitrateBps},""" +
                """"source":"${source ?: r.source}","input":${quote(r.input)},"thresholdDbfs":$t,"prerollMs":${r.prerollMs},"hangoverMs":${r.hangoverMs},""" +
                """"levels":${r.levels}$head,"silenced":$silenced,"error":$e}"""
        }
        return byteArrayOf(MSG_AUDIO_STATE) + json.toByteArray(Charsets.UTF_8)
    }

    /** The 18 bytes before an AUDIO_DATA record's audio: type, flags, segment, seq, pts. */
    fun audioDataHeader(flags: Int, segment: Int, seq: Int, ptsUs: Long): ByteArray =
        ByteBuffer.allocate(AUDIO_HEADER_BYTES).put(MSG_AUDIO_DATA).put(flags.toByte()).putInt(segment).putInt(seq).putLong(ptsUs).array()

    fun audioLevelPayload(rmsDbfs: Double, peakDbfs: Double, gateOpen: Boolean): ByteArray =
        byteArrayOf(MSG_AUDIO_LEVEL) +
            """{"rmsDbfs":${"%.1f".format(Locale.ROOT, rmsDbfs)},"peakDbfs":${"%.1f".format(Locale.ROOT, peakDbfs)},"gateOpen":$gateOpen}"""
                .toByteArray(Charsets.UTF_8)

    /** The Ogg Opus identification header (RFC 7845 section 5.1) of a mono 48 kHz stream, for the client's decoder. */
    fun opusHead(preSkip: Int): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray(Charsets.US_ASCII))
            .put(1) // version
            .put(1) // channels
            .putShort(preSkip.toShort())
            .putInt(AudioCaps.OPUS_RATE) // the input rate, informational
            .putShort(0) // output gain
            .put(0) // mapping family 0: mono or stereo
            .array()
}
