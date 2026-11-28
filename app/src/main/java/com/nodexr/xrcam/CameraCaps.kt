package com.nodexr.xrcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log

/** The cameras that can stream (at least one mode in their Capabilities), and the AVC encoder used. */
object CameraCaps {
    data class CameraInfo(val id: String, val facing: String) {
        override fun toString() = "$facing (camera $id)"
    }

    fun cameras(context: Context): List<CameraInfo> {
        val manager = context.getSystemService(CameraManager::class.java)
        return manager.cameraIdList.mapNotNull { id ->
            val modes = try {
                Capabilities.of(context, id, "").modes
            } catch (e: Exception) {
                Log.w("xrcam.caps", "camera $id: $e")
                emptyList()
            }
            if (modes.isEmpty()) return@mapNotNull null
            val facing = when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "Back"
                CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                else -> "External"
            }
            CameraInfo(id, facing)
        }
    }

    fun defaultCameraId(context: Context): String? =
        cameras(context).let { list -> (list.firstOrNull { it.facing == "Back" } ?: list.firstOrNull())?.id }

    /** The first hardware AVC encoder, else any. */
    fun avcEncoder(): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        return all.firstOrNull { it.isHardwareAccelerated } ?: all.firstOrNull()
    }
}
