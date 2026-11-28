package com.nodexr.xrcam

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.SecureRandom

/** What the user picked in SettingsActivity, kept in SharedPreferences. The stream itself is the client's choice. */
data class StreamSettings(
    /** This phone's name for clients, sent in CAPABILITIES; see [defaultName]. */
    val name: String,
    val key: String,
    val port: Int,
    val cameraId: String,
    /** Where the server listens: "" for all interfaces, else a Net.Listen id ("wlan0/ipv4"). */
    val host: String = ALL_INTERFACES,
    /** Whether a client may ask for the camera's video (START). */
    val videoEnabled: Boolean = true,
    /** Whether a client may turn on the microphone (AUDIO_START). */
    val audioEnabled: Boolean = false,
    /** Whether a client may also record from Bluetooth, USB and wired headsets (only with [audioEnabled]). */
    val externalMicsEnabled: Boolean = false,
) {
    val keyValid: Boolean get() = key.length >= MIN_KEY_LENGTH

    companion object {
        const val MIN_KEY_LENGTH = 16
        const val MAX_NAME_LENGTH = 64
        const val ALL_INTERFACES = ""
        private const val PREFS = "xrcam"
        private const val KEY_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

        fun load(context: Context): StreamSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val cameraId = p.getString("cameraId", null) ?: CameraCaps.defaultCameraId(context) ?: "0"
            return StreamSettings(
                name = p.getString("name", null)?.takeIf { it.isNotBlank() } ?: defaultName(context),
                key = p.getString("key", "") ?: "",
                port = p.getInt("port", Protocol.DEFAULT_PORT),
                cameraId = cameraId,
                host = p.getString("host", ALL_INTERFACES) ?: ALL_INTERFACES,
                videoEnabled = p.getBoolean("videoEnabled", true),
                audioEnabled = p.getBoolean("audioEnabled", false),
                externalMicsEnabled = p.getBoolean("externalMicsEnabled", false),
            )
        }

        fun save(context: Context, s: StreamSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("name", s.name)
                .putString("key", s.key)
                .putInt("port", s.port)
                .putString("cameraId", s.cameraId)
                .putString("host", s.host)
                .putBoolean("videoEnabled", s.videoEnabled)
                .putBoolean("audioEnabled", s.audioEnabled)
                .putBoolean("externalMicsEnabled", s.externalMicsEnabled)
                .apply()
        }

        /** The phone's own name (Android's "About phone" > device name), else its model, e.g. "CPH2719". */
        fun defaultName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(MAX_NAME_LENGTH) ?: Build.MODEL

        /** 32 characters from an alphabet without look-alikes (0/O, 1/l/I), easy to type into a terminal. */
        fun generateKey(): String {
            val r = SecureRandom()
            return String(CharArray(32) { KEY_CHARS[r.nextInt(KEY_CHARS.length)] })
        }
    }
}
