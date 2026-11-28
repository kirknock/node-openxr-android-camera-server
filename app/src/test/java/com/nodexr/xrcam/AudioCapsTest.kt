package com.nodexr.xrcam

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Choosing the microphone (PROTOCOL.md section 8): input ids, the check of AUDIO_START's input, restarts. */
class AudioCapsTest {
    private val headset = AudioInputs.Input("bt:00:11:22:33:44:55", AudioInputs.TYPE_BLUETOOTH, "Headset", 16000)
    private val usb = AudioInputs.Input("usb:card=1;device=0", AudioInputs.TYPE_USB, "USB mic")
    private val caps = AudioCaps(true, null, listOf(AudioCaps.PCM, AudioCaps.OPUS), AudioCaps.RATES, listOf(AudioInputs.PHONE, headset, usb))
    private val request = AudioCaps.Request(AudioCaps.PCM, 16000, 256000, AudioCaps.VOICE_RECOGNITION, AudioInputs.BUILTIN, -45.0, 300, 600, false)

    @Test
    fun ids() {
        assertEquals(AudioInputs.BUILTIN to AudioInputs.TYPE_BUILTIN, AudioInputs.idFor(AudioDeviceInfo.TYPE_BUILTIN_MIC, ""))
        assertEquals("bt:AA:BB" to AudioInputs.TYPE_BLUETOOTH, AudioInputs.idFor(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AA:BB"))
        assertEquals("ble:AA:BB" to AudioInputs.TYPE_BLUETOOTH, AudioInputs.idFor(AudioDeviceInfo.TYPE_BLE_HEADSET, "AA:BB"))
        assertEquals("usb:x" to AudioInputs.TYPE_USB, AudioInputs.idFor(AudioDeviceInfo.TYPE_USB_HEADSET, "x"))
        assertEquals("wired" to AudioInputs.TYPE_WIRED, AudioInputs.idFor(AudioDeviceInfo.TYPE_WIRED_HEADSET, ""))
        // Not microphones a client picks: telephony, FM, the echo reference.
        assertNull(AudioInputs.idFor(AudioDeviceInfo.TYPE_TELEPHONY, ""))
        assertNull(AudioInputs.idFor(AudioDeviceInfo.TYPE_FM_TUNER, ""))
    }

    @Test
    fun checksTheInput() {
        assertTrue(caps.check(request).isSuccess)
        assertTrue(caps.check(request.copy(input = headset.id)).isSuccess)
        val gone = caps.check(request.copy(input = "bt:99:99"))
        assertEquals("input bt:99:99 is not connected", gone.exceptionOrNull()?.message)
    }

    @Test
    fun anInputChangeRestarts() {
        assertTrue(request.copy(thresholdDbfs = -30.0).sameCapture(request))
        assertFalse(request.copy(input = headset.id).sameCapture(request))
    }

    @Test
    fun bluetoothRecordsAsACall() {
        assertEquals(AudioCaps.VOICE_RECOGNITION, request.effectiveSource(caps.inputs))
        assertEquals(AudioCaps.VOICE_COMMUNICATION, request.copy(input = headset.id).effectiveSource(caps.inputs))
        assertEquals(AudioCaps.MIC, request.copy(input = usb.id, source = AudioCaps.MIC).effectiveSource(caps.inputs))
    }

    @Test
    fun audioStateNamesTheInput() {
        val r = request.copy(input = headset.id)
        val json = String(Protocol.audioStatePayload(r, r.effectiveSource(caps.inputs), null, false, null)).substring(1)
        assertTrue(""""source":"voice_communication","input":"bt:00:11:22:33:44:55"""" in json, json)
    }
}
