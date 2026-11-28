package com.nodexr.xrcam

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * What lets the server keep running for hours in the background, with the screen off: the foreground service
 * and its notification, the camera, microphone and Nearby devices (Bluetooth) permissions for what is on, plus the phone settings that can still stop or freeze it. Each check says
 * whether it is fine and how to fix it: ask for the permission, or open the system screen where the user
 * changes it (the app cannot change these itself).
 *
 * Not checked, because Android offers no way to: the phone maker's own background limits (ColorOS "auto
 * launch" and "background activity", MIUI "autostart", Samsung "sleeping apps"). The last row opens the
 * app's info screen, where they usually are.
 */
object BackgroundChecks {
    enum class State { OK, PROBLEM, UNKNOWN }

    class Check(
        val title: String,
        /** What it does for streaming, and what to do when it is not OK. */
        val help: String,
        val state: (Context) -> State,
        val fixLabel: String,
        /** Whether it is a check with these settings (the camera only matters with video on, the microphone with audio). */
        val applies: (StreamSettings) -> Boolean = { true },
        val fix: (Activity) -> Unit,
    )

    const val REQUEST_PERMISSION = 2
    private const val PREFS = "xrcam.asked"

    val all: List<Check> = listOf(
        Check(
            "Camera",
            "Needed for video, which is on.",
            { if (granted(it, Manifest.permission.CAMERA)) State.OK else State.PROBLEM },
            "Allow",
            applies = { it.videoEnabled },
        ) { askOrOpenDetails(it, Manifest.permission.CAMERA) },
        Check(
            "Microphone",
            "Needed for audio, which is on.",
            { if (granted(it, Manifest.permission.RECORD_AUDIO)) State.OK else State.PROBLEM },
            "Allow",
            applies = { it.audioEnabled },
        ) { askOrOpenDetails(it, Manifest.permission.RECORD_AUDIO) },
        Check(
            "Nearby devices",
            "For Bluetooth microphones, which are on: their real address and name. Without it they still work, " +
                "with anonymised addresses. USB and wired microphones need no permission.",
            { if (granted(it, Manifest.permission.BLUETOOTH_CONNECT)) State.OK else State.PROBLEM },
            "Allow",
            applies = { it.audioEnabled && it.externalMicsEnabled },
        ) { askOrOpenDetails(it, Manifest.permission.BLUETOOTH_CONNECT) },
        Check(
            "Bluetooth on",
            "Bluetooth microphones need Bluetooth on, and the headset paired in Android's Bluetooth settings.",
            { bluetoothState(it) },
            "Open",
            applies = { it.audioEnabled && it.externalMicsEnabled },
        ) { open(it, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
        Check(
            "Notifications",
            "Shows that the server is running, with a Stop button. Without them Android still keeps the server " +
                "running, but hides it.",
            { if (notificationsShown(it)) State.OK else State.PROBLEM },
            "Allow",
        ) {
            // A runtime permission from Android 13; before, notifications are on unless turned off in settings.
            val ask = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !granted(it, Manifest.permission.POST_NOTIFICATIONS) && canAsk(it, Manifest.permission.POST_NOTIFICATIONS)
            if (ask) {
                ask(it, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                open(it, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, it.packageName))
            }
        },
        Check(
            "Battery optimization off",
            "Keeps Wi-Fi and the server awake while the screen is off (Doze).",
            { if (it.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(it.packageName)) State.OK else State.PROBLEM },
            "Turn off",
        ) {
            @Suppress("BatteryLife") // a camera server for the user's own headset: exactly what this exemption is for
            val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(it))
            if (!tryOpen(it, ask)) open(it, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        },
        Check(
            "Background use allowed",
            "Battery usage must not be \"Restricted\", or Android stops the app in the background.",
            { if (it.getSystemService(ActivityManager::class.java).isBackgroundRestricted) State.PROBLEM else State.OK },
            "Open",
        ) { openDetails(it) },
        Check(
            "Not paused when unused",
            "Android pauses apps it thinks are unused, taking their permissions away: turn off \"Pause app activity " +
                "if unused\" (\"Manage app if unused\" on some phones).",
            { if (it.packageManager.isAutoRevokeWhitelisted) State.OK else State.PROBLEM },
            "Open",
        ) {
            if (!tryOpen(it, Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS, packageUri(it)))) openDetails(it)
        },
        Check(
            "${Build.MANUFACTURER.replaceFirstChar { c -> c.uppercase() }} background settings",
            "Some phone makers add their own limits that Android cannot report: on OPPO, OnePlus and realme " +
                "(ColorOS) allow auto launch and background activity under App info > Battery; on Xiaomi, " +
                "autostart; on Samsung, keep the app off the sleeping apps list.",
            { State.UNKNOWN },
            "App info",
        ) { openDetails(it) },
    )

    /** The checks that apply with [settings]. */
    fun applying(settings: StreamSettings): List<Check> = all.filter { it.applies(settings) }

    /** The checks that are known to be failing, for the saved settings. */
    fun problems(context: Context): List<Check> =
        applying(StreamSettings.load(context)).filter { it.state(context) == State.PROBLEM }

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothState(context: Context): State {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return State.UNKNOWN
        return if (adapter.isEnabled) State.OK else State.PROBLEM
    }

    private fun notificationsShown(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return false
        val channel = nm.getNotificationChannel(StreamService.CHANNEL) ?: return true // made when the server starts
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Whether asking again shows the dialog: once the user has said no twice (or "don't ask again"), Android
     * answers no at once, and only the settings screen can grant it.
     */
    private fun canAsk(activity: Activity, permission: String): Boolean =
        !asked(activity, permission) || activity.shouldShowRequestPermissionRationale(permission)

    fun askOrOpenDetails(activity: Activity, permission: String) {
        if (granted(activity, permission)) return
        if (canAsk(activity, permission)) ask(activity, permission) else openDetails(activity)
    }

    private fun ask(activity: Activity, permission: String) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(permission, true).apply()
        activity.requestPermissions(arrayOf(permission), REQUEST_PERMISSION)
    }

    private fun asked(context: Context, permission: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(permission, false)

    /** Records that [permissions] were asked for elsewhere (the main screen's Start). */
    fun noteAsked(context: Context, permissions: Collection<String>) {
        val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        permissions.forEach { e.putBoolean(it, true) }
        e.apply()
    }

    private fun packageUri(context: Context) = Uri.fromParts("package", context.packageName, null)

    private fun openDetails(activity: Activity) =
        open(activity, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(activity)))

    private fun open(activity: Activity, intent: Intent) {
        if (!tryOpen(activity, intent)) tryOpen(activity, Intent(Settings.ACTION_SETTINGS))
    }

    private fun tryOpen(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
