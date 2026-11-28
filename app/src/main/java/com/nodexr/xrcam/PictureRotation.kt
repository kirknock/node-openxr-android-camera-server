package com.nodexr.xrcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface

/**
 * How far clockwise the client must turn the camera's pictures to show them upright: the sensor's mounting
 * (SENSOR_ORIENTATION) combined with how the phone is held, as for JPEG_ORIENTATION. The encoder gets the sensor's
 * pictures as they are, so a phone held upright sends them sideways (a real phone's back sensor sits at 90°); the
 * client turns them instead of the phone re-encoding. The phone's attitude comes from the accelerometer, which
 * works with the screen off; lying flat it has none, and the last rotation stays. Until its first reading the
 * last measured attitude stands in (from an earlier stream), else the screen's rotation: assuming upright, a
 * phone held sideways first sent its pictures turned 90° too far, for a moment; and with the screen off the
 * screen's rotation is the launcher's (portrait), which is why the last measurement comes first. [onChange] runs on the main thread, only when the rotation changes.
 */
class PictureRotation(context: Context, cameraId: String, private val onChange: (Int) -> Unit) {
    private val sensorOrientation: Int
    private val front: Boolean
    // The screen turned by r (counterclockwise) is the phone turned clockwise by 360 - r, in this listener's terms.
    private var device = lastDevice ?: Math.floorMod(-90 * (context.getSystemService(DisplayManager::class.java)
        .getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0), 360)

    /** Degrees clockwise: 0, 90, 180 or 270. */
    var rotation: Int
        private set

    private val listener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            // Only past 60° from the current position, so it does not flip back and forth around 45°.
            val diff = Math.floorMod(degrees - device, 360)
            if (minOf(diff, 360 - diff) >= HYSTERESIS_DEG) device = Math.floorMod((degrees + 45) / 90 * 90, 360)
            // Saved on every reading, also one that only confirms the guess (saving changes only kept a right
            // first guess from ever being remembered).
            lastDevice = device
            val r = compute()
            if (r != rotation) {
                rotation = r
                onChange(r)
            }
        }
    }

    init {
        val chars = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        rotation = compute()
    }

    private fun compute(): Int = Math.floorMod(sensorOrientation + if (front) -device else device, 360)

    fun start() {
        if (listener.canDetectOrientation()) listener.enable()
    }

    fun stop() = listener.disable()

    private companion object {
        const val HYSTERESIS_DEG = 60

        /** The phone's attitude when last measured, for the next stream's first CONFIG (main thread only). */
        var lastDevice: Int? = null
    }
}
