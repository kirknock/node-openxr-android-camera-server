package com.nodexr.xrcam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor

/**
 * Camera2 feeding one surface: the encoder's input surface, or GlScaler's when the GPU scales or drops frames.
 * The frame rate is pinned with CONTROL_AE_TARGET_FPS_RANGE [fps, fps] (or the narrowest range reaching fps), so
 * auto-exposure does not lower it in dim light.
 */
class CameraSource(
    private val context: Context,
    private val cameraId: String,
    private val fps: Int,
    private val output: Surface,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("xrcam-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var closed = false
    private var opening = false

    @SuppressLint("MissingPermission") // the activity asks for CAMERA before starting the service
    fun open() = handler.post {
        val manager = context.getSystemService(CameraManager::class.java)
        try {
            opening = true
            manager.openCamera(cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    if (closed) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    camera.close()
                    device = null
                    onError("camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    camera.close()
                    device = null
                    onError("camera error $error")
                }

                // The thread stays until the device has closed: Camera2 delivers this to the executor, and a
                // quit thread made it log "sending message to a Handler on a dead thread" at every stop.
                override fun onClosed(camera: CameraDevice) {
                    if (closed) thread.quitSafely()
                }
            })
        } catch (e: Exception) { // no such camera, no permission, camera in use by policy
            opening = false
            onError("camera: ${e.message}")
        }
    }

    fun close() {
        handler.post {
            closed = true
            session?.close()
            session = null
            val dev = device
            device = null
            // With a device (or one still opening, which onOpened closes) onClosed quits the thread.
            if (dev != null) dev.close() else if (!opening) thread.quitSafely()
        }
    }

    private fun createSession() {
        val camera = device ?: return
        session?.close()
        session = null
        val surfaces = listOf(output)
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            surfaces.map { OutputConfiguration(it) },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed || device !== camera) {
                        s.close()
                        return
                    }
                    session = s
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        surfaces.forEach(::addTarget)
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange())
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }.build()
                    try {
                        s.setRepeatingRequest(request, null, handler)
                    } catch (e: Exception) {
                        onError("camera request failed: $e")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onError("camera session failed")
                }
            },
        )
        try {
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            onError("camera session failed: $e")
        }
    }

    private fun fpsRange(): Range<Int> {
        val chars = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId)
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return Range(fps, fps)
        val exact = ranges.firstOrNull { it.lower == fps && it.upper == fps }
        val range = exact ?: ranges.filter { it.upper >= fps }.maxByOrNull { it.lower } ?: Range(fps, fps)
        Log.i(TAG, "AE target fps range $range")
        return range
    }

    private companion object {
        const val TAG = "xrcam.camera"
    }
}
