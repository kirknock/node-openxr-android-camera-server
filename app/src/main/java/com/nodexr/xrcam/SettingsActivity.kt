package com.nodexr.xrcam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * The phone's name for clients, the shared key, port, host (all interfaces, or one interface's IPv4 or IPv6 address), camera (only cameras with at least one mode to stream are offered),
 * whether clients may have the camera's video and turn on the microphone (asking for each permission when turned
 * on; both may be off, and the server still runs) and the Bluetooth/USB/wired headsets' microphones (with audio
 * on; asks for Nearby devices), the capabilities the client chooses
 * its stream from, the background checks, and the build number. Saving restarts a running service.
 */
class SettingsActivity : Activity() {
    private lateinit var nameEdit: EditText
    private lateinit var keyEdit: EditText
    private lateinit var portEdit: EditText
    private lateinit var cameraSpinner: Spinner
    private lateinit var hostGroup: RadioGroup
    private lateinit var videoSwitch: Switch
    private lateinit var audioSwitch: Switch
    private lateinit var externalMicsSwitch: Switch
    /** The Net.Listen id of each radio button, by view id. */
    private val hostIds = mutableMapOf<Int, String>()
    private var cameras: List<CameraCaps.CameraInfo> = emptyList()
    private lateinit var checksView: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        padContentForSystemBars()
        nameEdit = findViewById(R.id.name)
        keyEdit = findViewById(R.id.key)
        portEdit = findViewById(R.id.port)
        cameraSpinner = findViewById(R.id.camera)
        hostGroup = findViewById(R.id.host)
        checksView = findViewById(R.id.checks)
        videoSwitch = findViewById(R.id.video)
        audioSwitch = findViewById(R.id.audio)
        externalMicsSwitch = findViewById(R.id.external_mics)

        val s = StreamSettings.load(this)
        nameEdit.setText(s.name)
        keyEdit.setText(s.key)
        portEdit.setText(s.port.toString())
        fillHosts(s.host)
        videoSwitch.isChecked = s.videoEnabled
        videoSwitch.setOnCheckedChangeListener { _, on ->
            if (on) BackgroundChecks.askOrOpenDetails(this, Manifest.permission.CAMERA)
            showChecks()
        }
        audioSwitch.isChecked = s.audioEnabled
        audioSwitch.setOnCheckedChangeListener { _, on ->
            if (on) BackgroundChecks.askOrOpenDetails(this, Manifest.permission.RECORD_AUDIO)
            externalMicsSwitch.isEnabled = on
            showChecks()
        }
        externalMicsSwitch.isChecked = s.externalMicsEnabled
        externalMicsSwitch.isEnabled = s.audioEnabled
        externalMicsSwitch.setOnCheckedChangeListener { _, on ->
            if (on) BackgroundChecks.askOrOpenDetails(this, Manifest.permission.BLUETOOTH_CONNECT)
            showChecks()
        }
        cameras = CameraCaps.cameras(this)
        cameraSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, cameras)
        cameraSpinner.setSelection(cameras.indexOfFirst { it.id == s.cameraId }.coerceAtLeast(0))

        findViewById<Button>(R.id.generate).setOnClickListener { keyEdit.setText(StreamSettings.generateKey()) }
        findViewById<Button>(R.id.copy).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("xrcam key", keyEdit.text))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.save).setOnClickListener { save() }
        findViewById<Button>(R.id.show_capabilities).setOnClickListener { showCapabilities() }
        findViewById<TextView>(R.id.build).text =
            getString(R.string.build, BuildConfig.BUILD_NUMBER, BuildConfig.VERSION_NAME, BuildConfig.BUILD_REV)
        if (cameras.isEmpty()) Toast.makeText(this, R.string.no_modes, Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        showChecks() // the user may come back from a system settings screen
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        showChecks()
    }

    /** A row per background check: its state and what it is for, and a button to fix it. */
    private fun showChecks() {
        checksView.removeAllViews()
        val pad = (8 * resources.displayMetrics.density).toInt()
        val switches = StreamSettings.load(this).copy(
            videoEnabled = videoSwitch.isChecked,
            audioEnabled = audioSwitch.isChecked,
            externalMicsEnabled = externalMicsSwitch.isChecked,
        )
        for (check in BackgroundChecks.applying(switches)) {
            val state = check.state(this)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, pad, 0, pad)
            }
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(TextView(this).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = getString(
                    when (state) {
                        BackgroundChecks.State.OK -> R.string.check_ok
                        BackgroundChecks.State.PROBLEM -> R.string.check_problem
                        BackgroundChecks.State.UNKNOWN -> R.string.check_unknown
                    },
                    check.title,
                )
                if (state == BackgroundChecks.State.PROBLEM) setTextColor(getColor(android.R.color.holo_red_light))
            })
            column.addView(TextView(this).apply { text = check.help })
            row.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = check.fixLabel
                isEnabled = state != BackgroundChecks.State.OK
                setOnClickListener { check.fix(this@SettingsActivity) }
            })
            checksView.addView(row)
        }
    }

    /** "All interfaces" and every interface address; a saved one that is gone now stays, marked. */
    private fun fillHosts(selected: String) {
        hostGroup.removeAllViews()
        hostIds.clear()
        val choices = Net.listenChoices().map { it.id to it.toString() }.toMutableList()
        if (selected != StreamSettings.ALL_INTERFACES && choices.none { it.first == selected }) {
            choices += selected to getString(R.string.host_missing, selected.replace('/', ' '))
        }
        for ((id, label) in listOf(StreamSettings.ALL_INTERFACES to getString(R.string.host_all)) + choices) {
            val button = RadioButton(this).apply {
                this.id = View.generateViewId()
                text = label
            }
            hostIds[button.id] = id
            hostGroup.addView(button)
            if (id == selected) hostGroup.check(button.id)
        }
    }

    private fun currentCamera() = cameras.getOrNull(cameraSpinner.selectedItemPosition)

    /** The selected camera's CAPABILITIES document, the very text a client gets. */
    private fun showCapabilities() {
        val id = currentCamera()?.id ?: StreamSettings.load(this).cameraId
        val json = try {
            val videoOff = when {
                !videoSwitch.isChecked -> Capabilities.VIDEO_OFF_IN_SETTINGS
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED -> Capabilities.NO_CAMERA_PERMISSION
                else -> null
            }
            Capabilities.of(this, id, nameOrDefault(), AudioCaps.of(this, audioSwitch.isChecked, externalMicsSwitch.isChecked), videoOff).json
        } catch (e: Exception) {
            "Camera $id: ${e.message}"
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val text = TextView(this).apply {
            this.text = json
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.capabilities_title)
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy) { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("xrcam capabilities", json))
                Toast.makeText(this, R.string.capabilities_copied, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** The name field, trimmed; empty means the phone's default name. */
    private fun nameOrDefault(): String =
        nameEdit.text.toString().trim().ifEmpty { StreamSettings.defaultName(this) }.take(StreamSettings.MAX_NAME_LENGTH)

    private fun save() {
        if (nameEdit.text.toString().trim().length > StreamSettings.MAX_NAME_LENGTH) {
            nameEdit.error = getString(R.string.name_too_long, StreamSettings.MAX_NAME_LENGTH)
            return
        }
        val name = nameOrDefault()
        val key = keyEdit.text.toString().trim()
        if (key.length < StreamSettings.MIN_KEY_LENGTH) {
            keyEdit.error = getString(R.string.key_too_short, StreamSettings.MIN_KEY_LENGTH)
            return
        }
        val port = portEdit.text.toString().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            portEdit.error = getString(R.string.bad_port)
            return
        }
        val old = StreamSettings.load(this)
        val host = hostIds[hostGroup.checkedRadioButtonId] ?: StreamSettings.ALL_INTERFACES
        val s = StreamSettings(name = name, key = key, port = port, cameraId = currentCamera()?.id ?: old.cameraId, host = host,
            videoEnabled = videoSwitch.isChecked,
            audioEnabled = audioSwitch.isChecked,
            externalMicsEnabled = externalMicsSwitch.isChecked,
        )
        StreamSettings.save(this, s)
        if (s != old) StreamService.restart(this)
        finish()
    }
}
