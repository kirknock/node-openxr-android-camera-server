package com.nodexr.xrcam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodecList
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject

/**
 * The microphone's part of CAPABILITIES ("audio", PROTOCOL.md sections 6 and 8) and the check of a client's
 * AUDIO_START against it. What the phone can do (codecs, rates, sources) is always described; [enabled] says
 * whether a client may use it: only when the user turned audio on in Settings and granted the microphone. The
 * sample rates are those AudioRecord takes in mono 16-bit, Opus when the phone has an Opus encoder (Android 10
 * and later ship one). [inputs] are the microphones connected now (AudioInputs); the service rebuilds this when
 * one is connected or disconnected.
 */
class AudioCaps internal constructor(
    val enabled: Boolean,
    /** Why not [enabled]. */
    val reason: String?,
    val codecs: List<String>,
    val sampleRates: List<Int>,
    val inputs: List<AudioInputs.Input> = listOf(AudioInputs.PHONE),
) {
    /** An AUDIO_START; [thresholdDbfs] null sends everything. */
    data class Request(
        val codec: String,
        val sampleRate: Int,
        /** Opus' bitrate; for PCM, what it takes (rate x 16). */
        val bitrateBps: Int,
        val source: String,
        /** An AudioInputs id. */
        val input: String,
        val thresholdDbfs: Double?,
        val prerollMs: Int,
        val hangoverMs: Int,
        val levels: Boolean,
    ) {
        /** Whether going from [other] to this changes only the gate or the levels, which needs no new capture. */
        fun sameCapture(other: Request) =
            codec == other.codec && sampleRate == other.sampleRate && bitrateBps == other.bitrateBps && source == other.source &&
                input == other.input

        /** The source Android records with: a Bluetooth input is recorded as a call, whatever [source] says. */
        fun effectiveSource(inputs: List<AudioInputs.Input>) =
            if (inputs.firstOrNull { it.id == input }?.bluetooth == true) VOICE_COMMUNICATION else source
    }

    fun json(): JSONObject =
        JSONObject()
            .put("enabled", enabled)
            .apply { reason?.let { put("reason", it) } }
            .put("codecs", JSONArray(codecs))
            .put("sampleRates", JSONArray(sampleRates))
            .apply { if (OPUS in codecs) put("opusBitrateBps", JSONObject().put("min", MIN_OPUS_BPS).put("max", MAX_OPUS_BPS)) }
            .put("sources", JSONArray(SOURCES))
            .put("inputs", JSONArray(inputs.map { it.json() }))
            .put("thresholdDbfs", JSONObject().put("min", VoiceGate.FLOOR_DBFS.toInt()).put("max", 0))

    /** [r], or why it cannot be sent. */
    fun check(r: Request): Result<Request> {
        if (!enabled) return fail("audio is not available: $reason")
        if (r.codec !in codecs) return fail("codec ${r.codec} is not one of $codecs")
        if (r.codec == OPUS) {
            if (r.sampleRate != OPUS_RATE) return fail("Opus is sent at $OPUS_RATE Hz, not ${r.sampleRate}")
            if (r.bitrateBps !in MIN_OPUS_BPS..MAX_OPUS_BPS) return fail("Opus bitrate ${r.bitrateBps} bps is outside $MIN_OPUS_BPS..$MAX_OPUS_BPS")
        } else if (r.sampleRate !in sampleRates) {
            return fail("sample rate ${r.sampleRate} is not one of $sampleRates")
        }
        if (r.source !in SOURCES) return fail("source ${r.source} is not one of $SOURCES")
        if (inputs.none { it.id == r.input }) return fail("input ${r.input} is not connected")
        val t = r.thresholdDbfs
        if (t != null && (t.isNaN() || t < VoiceGate.FLOOR_DBFS || t > 0)) return fail("threshold $t dBFS is outside ${VoiceGate.FLOOR_DBFS.toInt()}..0")
        if (r.prerollMs !in 0..MAX_PREROLL_MS) return fail("prerollMs ${r.prerollMs} is outside 0..$MAX_PREROLL_MS")
        if (r.hangoverMs !in 0..MAX_HANGOVER_MS) return fail("hangoverMs ${r.hangoverMs} is outside 0..$MAX_HANGOVER_MS")
        return Result.success(r)
    }

    private fun fail(message: String) = Result.failure<Request>(IllegalArgumentException(message))

    companion object {
        const val PCM = "pcm_s16le"
        const val OPUS = "opus"
        const val VOICE_RECOGNITION = "voice_recognition"
        const val MIC = "mic"
        /** Only reported (AUDIO_STATE): what a Bluetooth input records with. */
        const val VOICE_COMMUNICATION = "voice_communication"
        val SOURCES = listOf(VOICE_RECOGNITION, MIC)
        val RATES = listOf(16000, 24000, 48000)
        const val OPUS_RATE = 48000
        const val MIN_OPUS_BPS = 6000
        const val MAX_OPUS_BPS = 64000
        const val DEFAULT_OPUS_BPS = 24000
        const val DEFAULT_THRESHOLD_DBFS = -45.0
        const val DEFAULT_PREROLL_MS = 300
        const val DEFAULT_HANGOVER_MS = 600
        const val MAX_PREROLL_MS = 1000
        const val MAX_HANGOVER_MS = 5000

        /** [externalMics]: the Bluetooth, USB and wired headsets are offered too (Settings); else only the phone's. */
        fun of(context: Context, enabledInSettings: Boolean, externalMics: Boolean): AudioCaps {
            // Probing needs no permission: AudioRecord's buffer sizes and the codec list.
            val rates = RATES.filter { AudioRecord.getMinBufferSize(it, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0 }
            val codecs = buildList {
                if (rates.isNotEmpty()) add(PCM)
                if (OPUS_RATE in rates && hasOpusEncoder()) add(OPUS)
            }
            val reason = when {
                rates.isEmpty() -> "no microphone"
                !enabledInSettings -> "off in settings"
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> "no microphone permission"
                else -> null
            }
            return AudioCaps(reason == null, reason, codecs, rates, if (externalMics) AudioInputs.list(context) else listOf(AudioInputs.PHONE))
        }

        private fun hasOpusEncoder(): Boolean {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, 1)
            return MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) != null
        }

        /** The AUDIO_START body (PROTOCOL.md); missing fields take their defaults. Throws on a malformed one. */
        fun parseStart(json: String): Request {
            val o = JSONObject(json)
            val codec = o.optString("codec", PCM)
            val threshold = when (val t = o.opt("thresholdDbfs")) {
                null -> DEFAULT_THRESHOLD_DBFS
                JSONObject.NULL -> null
                is Number -> t.toDouble()
                else -> throw IllegalArgumentException("thresholdDbfs must be a number or null")
            }
            val rate = if (o.has("sampleRate")) o.getInt("sampleRate") else if (codec == OPUS) OPUS_RATE else 16000
            return Request(
                codec = codec,
                sampleRate = rate,
                bitrateBps = if (codec == OPUS) o.optInt("bitrateBps", DEFAULT_OPUS_BPS) else rate * 16,
                source = o.optString("source", VOICE_RECOGNITION),
                input = o.optString("input", AudioInputs.BUILTIN),
                thresholdDbfs = threshold,
                prerollMs = o.optInt("prerollMs", DEFAULT_PREROLL_MS),
                hangoverMs = o.optInt("hangoverMs", DEFAULT_HANGOVER_MS),
                levels = o.optBoolean("levels", false),
            )
        }
    }
}
