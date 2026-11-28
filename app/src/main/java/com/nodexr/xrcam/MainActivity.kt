package com.nodexr.xrcam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView

/**
 * Start/Stop and the status: the address to give the OpenXR app, the client, the stream it asked for, rates,
 * drops, the video and audio (each may be off in Settings; the server runs either way). The status is polled from StreamService twice a second. Below it, the camera chosen in Settings and its
 * native modes (the sizes the camera itself makes), grouped by aspect ratio, widest first, with their capture
 * rates; the GPU-scaled modes are left out here (Settings > Show capabilities has everything).
 */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    /** Permissions asked for by Start since this screen opened: Start does not ask twice in a row. */
    private val askedHere = mutableSetOf<String>()
    private lateinit var statusView: TextView
    private lateinit var startStop: Button
    private lateinit var modesView: TextView
    /** The camera [modesView] shows, so it is only rebuilt when Settings changed it. */
    private var modesCamera: String? = null

    private val poll = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        padContentForSystemBars()
        statusView = findViewById(R.id.status)
        startStop = findViewById(R.id.start_stop)
        modesView = findViewById(R.id.camera_modes)
        startStop.setOnClickListener {
            if (StreamService.status.running) {
                StreamService.stop(this)
            } else {
                askedHere.clear()
                startStreaming()
            }
        }
        findViewById<Button>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        showCameraModes() // the camera may have changed in Settings
        handler.post(poll)
    }

    private fun showCameraModes() {
        val id = StreamSettings.load(this).cameraId
        if (id == modesCamera) return
        modesCamera = id
        modesView.text = try {
            describeNativeModes(Capabilities.of(this, id, ""))
        } catch (e: Exception) {
            "Camera $id: ${e.message}"
        }
    }

    private fun describeNativeModes(c: Capabilities): String = buildString {
        appendLine("Camera: ${c.facing} (camera ${c.cameraId}), sensor turned ${c.sensorOrientation}°")
        val native = c.modes.filter { it.native }
        appendLine("Native modes: ${native.size} (and ${c.modes.size - native.size} GPU-scaled)")
        native.groupBy { aspectName(it.width, it.height) }
            .entries.sortedByDescending { (_, modes) -> modes[0].width.toDouble() / modes[0].height }
            .forEach { (aspect, modes) ->
                appendLine()
                appendLine(aspect)
                for (m in modes.sortedByDescending { it.width * it.height }) {
                    appendLine("  %-10s fps %s".format("${m.width}x${m.height}", m.captureFps.joinToString(",")))
                }
            }
    }.trimEnd()

    /**
     * The reduced ratio and its value: "16:9 (1.78)". Shapes without a small name get three decimals, so they do
     * not look like a common one: 2136x1200 is "89:50 (1.780)", next to 16:9's 1.778.
     */
    private fun aspectName(width: Int, height: Int): String {
        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val g = gcd(width, height)
        val w = width / g
        val h = height / g
        val decimals = if (w <= 32 && h <= 32) 2 else 3
        return "$w:$h (%.${decimals}f)".format(java.util.Locale.ROOT, width.toDouble() / height)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }

    private fun startStreaming() {
        val needed = buildList {
            val s = StreamSettings.load(this@MainActivity)
            if (s.videoEnabled) add(Manifest.permission.CAMERA)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (s.audioEnabled) {
                add(Manifest.permission.RECORD_AUDIO)
                // Optional: Bluetooth microphones work without it, but with anonymised addresses.
                if (s.externalMicsEnabled) add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED && !askedHere.contains(it) }
        if (needed.isNotEmpty()) {
            askedHere += needed
            BackgroundChecks.noteAsked(this, needed)
            requestPermissions(needed.toTypedArray(), REQUEST_PERMISSIONS)
            return
        }
        if (!StreamSettings.load(this).keyValid) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        StreamService.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        // Starts whatever was granted: a declined permission only makes its part unavailable (the status says so).
        startStreaming()
    }

    private fun render() {
        val st = StreamService.status
        val s = StreamSettings.load(this)
        startStop.setText(if (st.running) R.string.stop else R.string.start)
        // Listening on one interface: its address; on all: the active network's.
        val ip = st.host
            ?: (if (st.running || s.host == StreamSettings.ALL_INTERFACES) null else Net.resolve(s.host)?.hostAddress)
            ?: Net.localAddress(this) ?: "no network"
        val on = if (st.running && st.host == null) " (all interfaces)" else ""
        val chosen = if (s.host == StreamSettings.ALL_INTERFACES) "all interfaces" else s.host.replace('/', ' ')
        statusView.text = buildString {
            appendLine("Name: ${s.name}")
            appendLine(if (st.running) "Server: ws://${Net.urlHost(ip)}:${st.port}/xrcam$on" else "Stopped (port ${s.port}, $chosen, address $ip)")
            if (!s.keyValid) appendLine("No shared key yet: open Settings")
            if (st.running) appendLine("Client: ${st.client ?: "none"}")
            val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            when {
                !s.videoEnabled -> appendLine("Video: off in Settings")
                !cameraGranted -> appendLine("Video: no camera permission")
                st.client != null && st.streaming == null -> appendLine("Not streaming: the client has not asked for a stream")
            }
            st.streaming?.let { appendLine("Stream: $it") }
            if (st.streaming != null) {
                appendLine("Sent: %.1f fps, %.1f Mbps, dropped %d".format(st.sentFps, st.sentMbps, st.serverDropped))
            }
            st.clientStats?.let { appendLine("Client: $it") }
            appendLine(
                when {
                    !s.audioEnabled -> "Audio: off in Settings"
                    st.audio != null -> "Audio: ${st.audio}"
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> "Audio: no microphone permission"
                    st.client != null -> "Audio: not asked for by the client"
                    else -> "Audio: ready"
                },
            )
            st.error?.let { appendLine("Error: $it") }
            val problems = BackgroundChecks.problems(this@MainActivity).size
            if (problems > 0) appendLine(resources.getQuantityString(R.plurals.background_problems, problems, problems))
        }.trimEnd()
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1
    }
}
