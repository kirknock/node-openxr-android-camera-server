package com.nodexr.xrcam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface

/**
 * Hardware H.264 encoding with MediaCodec, tuned for latency: CBR (VBR where the encoder refuses CBR), no B-frames,
 * KEY_LOW_LATENCY and realtime priority, a keyframe every 2 s plus any asked for with [requestKeyframe]. The
 * camera draws into [inputSurface]; each access unit comes out on the encoder's own thread through [onFrame], in
 * Annex-B, and every keyframe starts with SPS and PPS (prepended here if the encoder did not), so the client can
 * start decoding at any keyframe. KEY_PREPEND_HEADER_TO_SYNC_FRAMES is not used for that: some encoders (the
 * emulator's c2.android.avc.encoder among them) reject it, failing configure().
 *
 * [fps] is the rate sent. When the camera feeds the surface faster ([captureFps], directly, without GlScaler),
 * KEY_MAX_FPS_TO_ENCODER has the input surface drop the surplus frames before they are encoded.
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    captureFps: Int,
    private val bitrateBps: Int,
    profile: String,
    private val onFrame: (accessUnit: ByteArray, keyframe: Boolean, ptsUs: Long) -> Unit,
) {
    private val thread = HandlerThread("xrcam-encoder").apply { start() }
    private val codec: MediaCodec
    val inputSurface: Surface
    /** What was actually configured ("high" may fall back to "baseline"). */
    val profile: String
    /** "CBR", or "VBR" when the encoder refused CBR. */
    val rateControl: String
    /** SPS and PPS, from the encoder's codec-config buffer. */
    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var released = false

    init {
        val info = CameraCaps.avcEncoder() ?: throw IllegalStateException("no H.264 encoder")
        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val wanted = if (profile == "baseline") CodecProfileLevel.AVCProfileBaseline else CodecProfileLevel.AVCProfileHigh
        val levels = caps.profileLevels.filter { it.profile == wanted }
        val chosen = if (levels.isNotEmpty()) wanted else CodecProfileLevel.AVCProfileBaseline
        this.profile = if (chosen == CodecProfileLevel.AVCProfileHigh) "high" else "baseline"
        val level = caps.profileLevels.filter { it.profile == chosen }.maxOfOrNull { it.level }

        fun format(mode: Int) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PROFILE, chosen)
            if (level != null) setInteger(MediaFormat.KEY_LEVEL, level)
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (captureFps > fps) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
        }
        codec = MediaCodec.createByCodecName(info.name)
        codec.setCallback(Callback(), Handler(thread.looper))
        // CBR is asked for even when the capabilities do not list it: MediaTek's c2.mtk.avc.encoder declares no
        // bitrate modes at all (so Android reports VBR only), yet takes CBR. Only an encoder that refuses it gets VBR.
        val cbrListed = caps.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
        rateControl = try {
            codec.configure(format(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            if (cbrListed) "CBR" else "CBR (not listed by the encoder)"
        } catch (e: Exception) {
            Log.w(TAG, "${info.name} refused CBR ($e); using VBR")
            codec.reset()
            codec.setCallback(Callback(), Handler(thread.looper))
            codec.configure(format(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            "VBR"
        }
        inputSurface = codec.createInputSurface()
        Log.i(TAG, "${info.name}: ${width}x$height@$fps (camera $captureFps) ${bitrateBps / 1000} kbps $rateControl ${this.profile} level=$level")
    }

    fun start() = codec.start()

    /** Asks for an IDR as soon as possible (a new client, or one that dropped frames). */
    fun requestKeyframe() {
        if (released) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: IllegalStateException) {
            Log.w(TAG, "requestKeyframe: $e")
        }
    }

    fun release() {
        if (released) return
        released = true
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "stop: $e")
        }
        codec.release()
        inputSurface.release()
        thread.quitSafely()
    }

    private inner class Callback : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // the surface feeds the input

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (released) return
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset).limit(info.offset + info.size)
                    val bytes = ByteArray(info.size).also { buffer.get(it) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        codecConfig = bytes
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val config = codecConfig
                        val au = if (key && config != null && !startsWithSps(bytes)) config + bytes else bytes
                        onFrame(au, key, info.presentationTimeUs)
                    }
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                if (!released) Log.w(TAG, "output: $e")
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "encoder error", e)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            Log.i(TAG, "output format $format")
        }
    }

    companion object {
        private const val TAG = "xrcam.encoder"

        /** Whether the first NAL unit of an Annex-B buffer is an SPS (type 7). */
        fun startsWithSps(au: ByteArray): Boolean {
            var i = 0
            while (i < au.size && au[i].toInt() == 0) i++
            if (i < 2 || i + 1 >= au.size || au[i].toInt() != 1) return false
            return au[i + 1].toInt() and 0x1f == 7
        }
    }
}
