package com.nodexr.xrcam

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import org.json.JSONObject

/**
 * The microphones a client may record from (CAPABILITIES' `audio.inputs`, PROTOCOL.md sections 6 and 8): the
 * phone's own, and the Bluetooth (SCO/HFP or LE Audio), USB and wired headsets connected now. Ids are stable
 * across reconnects (the type and the address; AudioDeviceInfo's id changes each time): `builtin`, `wired`,
 * `bt:<address>`, `ble:<address>`, `usb:<address>`. Without BLUETOOTH_CONNECT Android anonymises Bluetooth
 * addresses (only the last bytes are kept), which still tells headsets apart.
 *
 * Some phones (the OPPO A54) list the SCO microphone with no address (00:00:00:00:00:00) and the phone's own
 * model as its name. Android has one call headset at a time, so such a microphone takes the address and name of
 * the connected Bluetooth headset's output (its A2DP or LE Audio side) when there is exactly one; else it is
 * `bt:sco`, "Bluetooth headset".
 */
object AudioInputs {
    const val BUILTIN = "builtin"
    const val TYPE_BUILTIN = "builtin"
    const val TYPE_BLUETOOTH = "bluetooth"
    const val TYPE_USB = "usb"
    const val TYPE_WIRED = "wired"

    data class Input(
        val id: String,
        val type: String,
        val name: String,
        /** The link's rate when Android reports a single one (Bluetooth SCO: 8 or 16 kHz); null otherwise. */
        val sampleRate: Int? = null,
    ) {
        /** Bluetooth: recorded as a call (SCO or LE Audio), which needs the communication device set. */
        val bluetooth get() = type == TYPE_BLUETOOTH

        fun json(): JSONObject = JSONObject().put("id", id).put("type", type).put("name", name)
            .apply { sampleRate?.let { put("sampleRate", it) } }
    }

    val PHONE = Input(BUILTIN, TYPE_BUILTIN, "Phone microphone")

    /** The input's id and type for an AudioDeviceInfo type and address; null for a device that is not offered. */
    fun idFor(deviceType: Int, address: String): Pair<String, String>? = when (deviceType) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> BUILTIN to TYPE_BUILTIN
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt:$address" to TYPE_BLUETOOTH
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble:$address" to TYPE_BLUETOOTH
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb:$address" to TYPE_USB
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired" to TYPE_WIRED
        else -> null
    }

    /** The inputs connected now, the phone's first (several built-in microphones are one input). */
    fun list(context: Context): List<Input> {
        val found = devices(context).map { it.second }.distinctBy { it.id }
        return listOf(PHONE) + found.filter { it.id != BUILTIN }
    }

    /** The device behind [id]; null for the phone's own (Android picks it) or one not connected. */
    fun find(context: Context, id: String): AudioDeviceInfo? =
        if (id == BUILTIN) null else devices(context).firstOrNull { it.second.id == id }?.first

    private fun devices(context: Context): List<Pair<AudioDeviceInfo, Input>> {
        val manager = context.getSystemService(AudioManager::class.java)
        val headset by lazy {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type in BLUETOOTH_OUTPUTS && realAddress(it.address) }
                .distinctBy { it.address }.singleOrNull()
        }
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS).mapNotNull { d ->
            var address = d.address
            var name = d.productName?.toString()?.takeIf { it.isNotBlank() && it != Build.MODEL }
            if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && !realAddress(address)) {
                address = headset?.address ?: "sco"
                name = headset?.productName?.toString()?.takeIf { it.isNotBlank() }
            }
            val (id, type) = idFor(d.type, address) ?: return@mapNotNull null
            d to Input(id, type, if (type == TYPE_BUILTIN) PHONE.name else name ?: defaultName(type), d.sampleRates.singleOrNull())
        }
    }

    /** Whether [address] names a device (not empty, not the zeros some phones give SCO). */
    fun realAddress(address: String?) = !address.isNullOrBlank() && address.any { it != '0' && it != ':' }

    /** The same Bluetooth device as seen from two sides (input and output, or what Android reports back). */
    fun sameBluetooth(a: AudioDeviceInfo, b: AudioDeviceInfo) =
        a.type == b.type && (a.address == b.address || !realAddress(a.address) || !realAddress(b.address))

    private val BLUETOOTH_OUTPUTS = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
    )

    private fun defaultName(type: String) = when (type) {
        TYPE_BLUETOOTH -> "Bluetooth headset"
        TYPE_USB -> "USB microphone"
        else -> "Headset"
    }

    /** Calls [changed] on [handler] whenever an input is connected or disconnected; returns the unregistering call. */
    fun watch(context: Context, handler: Handler, changed: () -> Unit): () -> Unit {
        val manager = context.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = changed()
        }
        manager.registerAudioDeviceCallback(callback, handler)
        return { manager.unregisterAudioDeviceCallback(callback) }
    }
}
