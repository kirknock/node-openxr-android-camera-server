package com.nodexr.xrcam

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * What one camera can stream, as sent to the client in CAPABILITIES (PROTOCOL.md section 6), and the check of a
 * client's START against it.
 *
 * Native modes are the sizes the camera lists for MediaCodec and the AVC encoder accepts: the camera's image
 * processor scales the whole field of view to them, and the camera feeds the encoder's surface directly.
 * Non-native modes are smaller sizes of exactly the same aspect that the encoder accepts but the camera does not
 * list; GlScaler makes them from their source, the smallest native mode of that aspect that is larger (and that
 * the camera can also deliver to a SurfaceTexture). Nothing is scaled up. To keep the list short, scaled modes are
 * only made in common aspects ([SCALED_ASPECTS]: a camera also lists phone-screen shapes such as 2412x1080), and
 * not within [NEAR_PX] of a mode already offered (cameras list 16-pixel-aligned twins such as 1920x1088, whose
 * scaled copies would be twins too). Every native mode is kept.
 *
 * Capture rates of a size are the AE target rates the camera can reach at it (its minimum frame duration for
 * MediaCodec) and the encoder can encode; any whole rate from 1 up to the highest can be sent, by dropping frames
 * before the encoder.
 *
 * With video off ([videoOff] says why: off in Settings, or no camera permission) the document says so
 * ("video": {"enabled": false, "reason": …}) and every START is refused; the modes and everything else are still
 * listed, so a client sees what the phone could stream.
 *
 * [json] is built once, indented, and is both what goes over the wire and what "Show capabilities" displays.
 */
class Capabilities private constructor(
    /** The phone's name from Settings (StreamSettings.name). */
    val name: String,
    val cameraId: String,
    /** "back", "front" or "external". */
    val facing: String,
    val sensorOrientation: Int,
    val encoderName: String,
    val profiles: List<String>,
    val minBitrateBps: Int,
    val maxBitrateBps: Int,
    val modes: List<Mode>,
    /** Why video is not offered; null when it is. */
    val videoOff: String?,
    val json: String,
) {
    data class Mode(
        val width: Int,
        val height: Int,
        val native: Boolean,
        /** What the camera captures for a non-native mode (the GPU scales it down); null for a native one. */
        val source: Size?,
        /** Ascending. */
        val captureFps: List<Int>,
    ) {
        val maxFps get() = captureFps.last()
        val captureSize get() = source ?: Size(width, height)
        override fun toString() = "${width}x$height"
    }

    /** A client's START; [rotation] null means "auto". */
    data class StartRequest(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateBps: Int,
        val profile: String,
        val rotation: Int?,
    )

    fun mode(width: Int, height: Int): Mode? = modes.firstOrNull { it.width == width && it.height == height }

    /** The mode [r] asks for, or why it cannot be streamed. */
    fun check(r: StartRequest): Result<Mode> {
        if (videoOff != null) return fail(if (videoOff == VIDEO_OFF_IN_SETTINGS) "video is off in the phone's settings" else "video is not available: $videoOff")
        val m = mode(r.width, r.height)
            ?: return fail("${r.width}x${r.height} is not one of the capabilities' modes")
        if (r.fps !in 1..m.maxFps) return fail("fps ${r.fps} is outside 1..${m.maxFps} for $m")
        if (r.bitrateBps !in minBitrateBps..maxBitrateBps) {
            return fail("bitrate ${r.bitrateBps} bps is outside $minBitrateBps..$maxBitrateBps")
        }
        if (r.profile !in profiles) return fail("profile ${r.profile} is not one of $profiles")
        if (r.rotation != null && r.rotation !in ROTATIONS) return fail("rotation ${r.rotation} is not auto, 0, 90, 180 or 270")
        return Result.success(m)
    }

    private fun fail(message: String) = Result.failure<Mode>(IllegalArgumentException(message))

    companion object {
        const val MIN_BITRATE_BPS = 500_000
        const val MAX_BITRATE_BPS = 50_000_000
        val ROTATIONS = listOf(0, 90, 180, 270)
        const val VIDEO_OFF_IN_SETTINGS = "off in settings"
        const val NO_CAMERA_PERMISSION = "no camera permission"
        private const val MIN_WIDTH = 320
        private val FACTORS = listOf(3 to 4, 2 to 3, 1 to 2, 1 to 3, 1 to 4)
        private const val NEAR_PX = 8
        /** 16:9, 16:10, 4:3, 3:2, 1:1, as width to height. */
        private val SCALED_ASPECTS = listOf(16 to 9, 16 to 10, 4 to 3, 3 to 2, 1 to 1)
        private val COMMON = listOf(Size(1280, 720), Size(960, 540), Size(640, 360), Size(480, 270), Size(320, 180))

        /** The START body (PROTOCOL.md); throws on a malformed one. */
        fun parseStart(json: String): StartRequest {
            val o = JSONObject(json)
            val rotation = o.opt("rotation")
            return StartRequest(
                width = o.getInt("width"),
                height = o.getInt("height"),
                fps = o.getInt("fps"),
                bitrateBps = o.getInt("bitrateBps"),
                profile = o.getString("profile"),
                rotation = when (rotation) {
                    null, JSONObject.NULL, "auto" -> null
                    is Number -> rotation.toInt()
                    else -> throw IllegalArgumentException("rotation must be \"auto\" or a number")
                },
            )
        }

        /**
         * [audio]: the microphone's part ("audio"), left out when null (the camera list and main screen need none).
         * [videoOff]: why video is not offered (VIDEO_OFF_IN_SETTINGS, NO_CAMERA_PERMISSION), null when it is.
         */
        fun of(context: Context, cameraId: String, name: String, audio: AudioCaps? = null, videoOff: String? = null): Capabilities {
            val chars = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId)
            val info = CameraCaps.avcEncoder() ?: throw IllegalStateException("no H.264 encoder")
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val video = caps.videoCapabilities ?: throw IllegalStateException("${info.name} has no video capabilities")
            val profiles = buildList {
                if (caps.profileLevels.any { it.profile == CodecProfileLevel.AVCProfileHigh }) add("high")
                add("baseline") // every AVC encoder does Baseline (H264Encoder falls back to it)
            }
            val minBitrate = maxOf(MIN_BITRATE_BPS, video.bitrateRange.lower)
            val maxBitrate = minOf(MAX_BITRATE_BPS, video.bitrateRange.upper).coerceAtLeast(minBitrate)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val aeRates = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
                .map { it.upper }.distinct().sorted()
            val textureSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toSet() ?: emptySet()
            fun encodable(w: Int, h: Int, rates: List<Int>) = rates.filter { video.areSizeAndRateSupported(w, h, it.toDouble()) }

            val native = (map?.getOutputSizes(MediaCodec::class.java) ?: emptyArray<Size>())
                .filter { it.width >= MIN_WIDTH && video.isSizeSupported(it.width, it.height) }
                .mapNotNull { size ->
                    val minFrameNs = map!!.getOutputMinFrameDuration(MediaCodec::class.java, size)
                    val cameraMax = if (minFrameNs > 0) 1e9 / minFrameNs else Double.MAX_VALUE
                    // A little slack: 33.33 ms is 30 fps even if the camera reports 33.4.
                    val rates = encodable(size.width, size.height, aeRates.filter { it <= cameraMax + 0.5 })
                    if (rates.isEmpty()) null else Mode(size.width, size.height, true, null, rates)
                }

            val scaled = mutableListOf<Mode>()
            val taken = native.map { Size(it.width, it.height) }.toMutableSet()
            fun commonAspect(w: Int, h: Int) = SCALED_ASPECTS.any { (aw, ah) -> w.toLong() * ah == h.toLong() * aw }
            val candidates = native.filter { commonAspect(it.width, it.height) }.flatMap { n ->
                FACTORS.map { (num, den) -> Size(n.width * num / den / 2 * 2, n.height * num / den / 2 * 2) } + COMMON
            }.distinct().filter { commonAspect(it.width, it.height) }.sortedByDescending { it.width * it.height }
            for (c in candidates) {
                if (c.width < MIN_WIDTH || !video.isSizeSupported(c.width, c.height)) continue
                if (taken.any { abs(it.width - c.width) <= NEAR_PX && abs(it.height - c.height) <= NEAR_PX }) continue
                val source = native
                    .filter { it.width.toLong() * c.height == it.height.toLong() * c.width && it.width > c.width }
                    .filter { Size(it.width, it.height) in textureSizes }
                    .minByOrNull { it.width } ?: continue
                val rates = encodable(c.width, c.height, source.captureFps)
                if (rates.isEmpty()) continue
                taken += c
                scaled += Mode(c.width, c.height, false, Size(source.width, source.height), rates)
            }
            val modes = (native + scaled).sortedWith(compareByDescending<Mode> { it.width * it.height }.thenBy { !it.native })

            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "external"
            }
            val json = JSONObject()
                .put("name", name)
                .put("camera", JSONObject()
                    .put("id", cameraId)
                    .put("facing", facing)
                    .put("sensorOrientation", sensorOrientation))
                .put("codec", "h264")
                .put("encoder", info.name)
                .put("profiles", JSONArray(profiles))
                .put("bitrateBps", JSONObject().put("min", minBitrate).put("max", maxBitrate))
                .put("rotation", JSONArray(listOf<Any>("auto") + ROTATIONS))
                .put("video", JSONObject().put("enabled", videoOff == null).apply { videoOff?.let { put("reason", it) } })
                .apply { audio?.let { put("audio", it.json()) } }
                .put("modes", JSONArray(modes.map { m ->
                    JSONObject()
                        .put("width", m.width)
                        .put("height", m.height)
                        .put("native", m.native)
                        .apply { m.source?.let { put("source", JSONObject().put("width", it.width).put("height", it.height)) } }
                        .put("captureFps", JSONArray(m.captureFps))
                        .put("fps", JSONObject().put("min", 1).put("max", m.maxFps))
                }))
            return Capabilities(name, cameraId, facing, sensorOrientation, info.name, profiles, minBitrate, maxBitrate, modes, videoOff, json.toString(2))
        }
    }
}
