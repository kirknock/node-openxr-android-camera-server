package com.nodexr.xrcam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.net.InetSocketAddress

/**
 * The foreground service (type camera) that owns the server, the camera and the encoder. The server runs from
 * Start to Stop. The client chooses the stream: it gets the camera's Capabilities when it authenticates, and the
 * camera and encoder run from its START to its STOP (and a few seconds after it leaves, so a reconnect asking for
 * the same stream is quick), which saves the battery. Saving the settings restarts the service.
 *
 * The pipeline is camera -> encoder for a native mode at the camera's rate, else camera -> GlScaler -> encoder
 * (a size the camera does not make, or a lower rate when [DIRECT_DROP] is off: the encoder's surface drops
 * frames itself otherwise, KEY_MAX_FPS_TO_ENCODER).
 *
 * Video, when on in Settings (the default), needs the camera permission; off, the camera is never opened and
 * every START is refused (the capabilities say so). The service runs with video and audio both off too: its
 * foreground type is always connectedDevice (it serves a headset over the network), plus camera and microphone
 * for what is on and permitted.
 *
 * Audio (AudioCapture), when the user allowed it in Settings, runs from the client's AUDIO_START to its
 * AUDIO_STOP, independently of the video, and stops at once when the client leaves. The service then also has
 * the microphone foreground type, which Android only grants when the service starts in the foreground. The
 * microphones (AudioInputs) are watched while audio and the headsets' microphones are allowed in Settings: when one is connected or disconnected the
 * capabilities are rebuilt and sent again to the client, and a capture whose input went away stops, with
 * AUDIO_STATE saying so.
 *
 * The activity reads [status], in the companion, as the service is a single instance in this process.
 */
class StreamService : Service(), XrCamServer.Listener {
    data class Status(
        val running: Boolean = false,
        val port: Int = 0,
        /** The address listened on, or null for all interfaces. */
        val host: String? = null,
        val client: String? = null,
        val streaming: String? = null,
        val sentFps: Double = 0.0,
        val sentMbps: Double = 0.0,
        val serverDropped: Long = 0,
        val clientStats: String? = null,
        /** The audio running, for the screen; null when off. */
        val audio: String? = null,
        val error: String? = null,
    )

    private val main = Handler(Looper.getMainLooper())
    private var settings: StreamSettings? = null
    private var capabilities: Capabilities? = null
    private var server: XrCamServer? = null
    /** What the client asked for; kept while the camera is lost and during the linger after the client left. */
    private var request: Capabilities.StartRequest? = null
    private var encoder: H264Encoder? = null
    private var scaler: GlScaler? = null
    private var camera: CameraSource? = null
    private var rotation: PictureRotation? = null
    private var config: Protocol.StreamConfig? = null
    private var audioCaps: AudioCaps? = null
    private var audio: AudioCapture? = null
    private var audioRequest: AudioCaps.Request? = null
    @Volatile private var audioSilenced = false
    /** The gate's state, for the screen: open, and the segment last opened. */
    private var audioOpen = false
    private var audioSegment = 0
    private var audioMicrophone = false
    private var externalMics = false
    /** The video's part of the capabilities, kept to rebuild them when the microphones change. */
    private var videoOff: String? = null
    private var unwatchInputs: (() -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val stopPipeline = Runnable {
        stopPipeline()
        request = null
    }

    // Rates over the last second, counted on the encoder thread.
    private val counterLock = Any()
    private var windowStart = SystemClock.elapsedRealtime()
    private var windowFrames = 0
    private var windowBytes = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    // START_NOT_STICKY: a camera foreground service may only start while the app is in front, so Android
    // restarting it in the background after killing it would fail; the notification keeps it from being killed.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> start()
        }
        return START_NOT_STICKY
    }

    private fun start() {
        val s = StreamSettings.load(this)
        // The camera and microphone types only with their permissions: Android 14 refuses them without.
        val camera = s.videoEnabled && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val microphone = s.audioEnabled && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
            (if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try {
            startForeground(NOTIFICATION_ID, notification("Starting…"), types)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground", e)
            update { it.copy(error = "Android refused to run the server: ${e.message}") }
            stopSelf()
            return
        }
        if (server != null) return
        if (!s.keyValid) {
            update { it.copy(error = "Set a shared key of at least ${StreamSettings.MIN_KEY_LENGTH} characters") }
            stopSelf()
            return
        }
        externalMics = s.audioEnabled && s.externalMicsEnabled
        audioCaps = AudioCaps.of(this, microphone, externalMics)
        audioMicrophone = microphone
        videoOff = when {
            !s.videoEnabled -> Capabilities.VIDEO_OFF_IN_SETTINGS
            !camera -> Capabilities.NO_CAMERA_PERMISSION
            else -> null
        }
        capabilities = try {
            Capabilities.of(this, s.cameraId, s.name, audioCaps, videoOff)
        } catch (e: Exception) {
            Log.e(TAG, "capabilities", e)
            update { it.copy(error = "Camera ${s.cameraId}: ${e.message}") }
            stopSelf()
            return
        }
        val bind = if (s.host == StreamSettings.ALL_INTERFACES) {
            null
        } else {
            Net.resolve(s.host) ?: run {
                update { it.copy(error = "${s.host.replace('/', ' ')} has no address now: pick another host in Settings") }
                stopSelf()
                return
            }
        }
        settings = s
        val address = if (bind == null) InetSocketAddress(s.port) else InetSocketAddress(bind, s.port)
        server = XrCamServer(address, s.key.toByteArray(Charsets.UTF_8), this).also { it.start() }
        acquireLocks()
        if (microphone && externalMics) unwatchInputs = AudioInputs.watch(this, main, ::inputsChanged)
        update { Status(running = true, port = s.port, host = bind?.hostAddress) }
        notify("Waiting for a client on ${waitingOn()}")
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        unwatchInputs?.invoke()
        unwatchInputs = null
        stopAudio()
        stopPipeline()
        server?.shutdown()
        server = null
        releaseLocks()
        instance = null
        update { Status(error = it.error) }
        super.onDestroy()
    }

    // XrCamServer.Listener: called on the server's threads.

    override fun onClientAuthenticated(address: String) {
        main.post {
            stopAudio() // the previous client's
            update { it.copy(client = address, clientStats = null, error = null) }
            notify("Connected to $address")
            capabilities?.let { server?.sendCapabilities(it.json) }
        }
    }

    override fun onClientGone() {
        main.post {
            stopAudio()
            update { it.copy(client = null, clientStats = null) }
            notify("Waiting for a client on ${waitingOn()}")
            main.postDelayed(stopPipeline, PIPELINE_LINGER_MS)
        }
    }

    private fun waitingOn() = status.host?.let { "${Net.urlHost(it)}:${status.port}" } ?: "port ${status.port}"

    override fun onCapabilitiesRequested() {
        main.post { capabilities?.let { server?.sendCapabilities(it.json) } }
    }

    override fun onStartRequested(json: String) {
        main.post { startRequested(json) }
    }

    override fun onStopRequested() {
        main.post {
            main.removeCallbacks(stopPipeline)
            request = null
            stopPipeline()
            server?.sendState(false, null)
            notify("Connected to ${status.client}, not streaming")
        }
    }

    override fun onKeyframeRequested() {
        encoder?.requestKeyframe()
    }

    override fun onClientStats(json: String) = update { it.copy(clientStats = describeStats(json)) }

    /** The client's STATS ({decodedFps, droppedFrames, decoder}) as a line for the screen. */
    private fun describeStats(json: String): String = try {
        val o = org.json.JSONObject(json)
        "decoded %.1f fps (%s), dropped %d".format(o.getDouble("decodedFps"), o.optString("decoder", "?"), o.getLong("droppedFrames"))
    } catch (e: org.json.JSONException) {
        json
    }

    override fun onAudioStartRequested(json: String) {
        main.post { audioStartRequested(json) }
    }

    override fun onAudioStopRequested() {
        main.post {
            stopAudio()
            sendAudioState(null)
        }
    }

    /** A microphone was connected or disconnected: new capabilities, and the end of a capture that lost its input. */
    private fun inputsChanged() {
        val s = settings ?: return
        val old = audioCaps ?: return
        val caps = AudioCaps.of(this, audioMicrophone, externalMics)
        if (caps.inputs == old.inputs) return // the callback also fires for outputs, and once on registering
        Log.i(TAG, "inputs: ${caps.inputs.joinToString { it.id }}")
        audioCaps = caps
        capabilities = try {
            Capabilities.of(this, s.cameraId, s.name, caps, videoOff)
        } catch (e: Exception) {
            Log.e(TAG, "capabilities", e)
            return
        }
        val r = audioRequest
        if (r != null && caps.inputs.none { it.id == r.input }) {
            val name = old.inputs.firstOrNull { it.id == r.input }?.name ?: r.input
            stopAudio()
            sendAudioState("input $name disconnected")
        }
        if (status.client != null) capabilities?.let { server?.sendCapabilities(it.json) }
    }

    private fun audioStartRequested(json: String) {
        val caps = audioCaps ?: return
        val r = try {
            AudioCaps.parseStart(json)
        } catch (e: Exception) {
            sendAudioState("bad AUDIO_START: ${e.message}")
            return
        }
        caps.check(r).onFailure {
            Log.w(TAG, "AUDIO_START refused: ${it.message}")
            sendAudioState(it.message ?: "refused")
            return
        }
        val running = audio
        val old = audioRequest
        if (running != null && old != null && old.sameCapture(r)) {
            running.reconfigure(r)
            audioRequest = r
            sendAudioState(null)
            showAudio()
            return
        }
        stopAudio()
        val input = caps.inputs.first { it.id == r.input } // check() made sure
        val device = AudioInputs.find(this, r.input)
        if (device == null && r.input != AudioInputs.BUILTIN) {
            sendAudioState("input ${r.input} is not connected")
            return
        }
        val capture = AudioCapture(this, r, input, device, audioListener)
        try {
            capture.start()
        } catch (e: Exception) {
            Log.e(TAG, "audio", e)
            sendAudioState("microphone: ${e.message}")
            return
        }
        audio = capture
        audioRequest = r
        sendAudioState(null)
        showAudio()
    }

    /** AUDIO_STATE for the audio as it now is, with [error] when a request was refused or the audio failed. */
    private fun sendAudioState(error: String?) {
        val r = audioRequest
        val source = r?.effectiveSource(audioCaps?.inputs ?: emptyList())
        server?.sendAudioState(Protocol.audioStatePayload(r, source, audio?.opusHead, audioSilenced, error), on = r != null)
    }

    private fun stopAudio() {
        val capture = audio ?: return
        audio = null
        audioRequest = null
        audioSilenced = false
        audioOpen = false
        capture.stop()
        update { it.copy(audio = null) }
    }

    private fun showAudio() {
        val r = audioRequest ?: return
        val format = if (r.codec == AudioCaps.OPUS) "Opus %d kbps".format(r.bitrateBps / 1000) else "PCM %d kHz".format(r.sampleRate / 1000)
        val gate = r.thresholdDbfs?.let { "gate %.0f dBFS".format(it) } ?: "no gate"
        val now = if (audioOpen) "sending (segment $audioSegment)" else "waiting for voice"
        val silenced = if (audioSilenced) " · silenced by Android" else ""
        val input = audioCaps?.inputs?.firstOrNull { it.id == r.input }?.name ?: r.input
        update { it.copy(audio = "$input · $format · $gate · $now$silenced") }
    }

    /** Called on the capture thread. */
    private val audioListener = object : AudioCapture.Listener {
        override fun onData(flags: Int, segment: Int, seq: Int, ptsUs: Long, payload: ByteArray) {
            server?.sendAudioData(flags, segment, seq, ptsUs, payload)
        }

        override fun onLevel(rmsDbfs: Double, peakDbfs: Double, gateOpen: Boolean) {
            server?.sendAudioLevel(rmsDbfs, peakDbfs, gateOpen)
        }

        override fun onGate(open: Boolean, segment: Int) {
            main.post {
                audioOpen = open
                audioSegment = segment
                showAudio()
            }
        }

        override fun onSilenced(silenced: Boolean) {
            main.post {
                if (audio == null) return@post
                audioSilenced = silenced
                sendAudioState(null)
                showAudio()
            }
        }

        override fun onError(message: String) {
            main.post {
                if (audio == null) return@post
                stopAudio()
                sendAudioState("microphone: $message")
            }
        }
    }

    override fun onServerError(message: String) {
        main.post {
            update { it.copy(error = "Server: $message") }
            stopSelf()
        }
    }

    private fun startRequested(json: String) {
        val caps = capabilities ?: return
        val srv = server ?: return
        val r = try {
            Capabilities.parseStart(json)
        } catch (e: Exception) {
            refuse("bad START: ${e.message}")
            return
        }
        caps.check(r).onFailure {
            refuse(it.message ?: "refused")
            return
        }
        main.removeCallbacks(stopPipeline)
        val c = config
        if (r == request && encoder != null && c != null) {
            // The same stream, still running (a reconnect within the linger, or a repeated START).
            srv.sendConfig(c)
            encoder?.requestKeyframe()
            srv.sendState(true, null)
            return
        }
        stopPipeline()
        request = r
        startPipeline()
    }

    private fun refuse(message: String) {
        Log.w(TAG, "START refused: $message")
        update { it.copy(error = "Client: $message") }
        server?.sendState(false, message)
    }

    private fun startPipeline() {
        val s = settings ?: return
        val srv = server ?: return
        val r = request ?: return
        val mode = capabilities?.mode(r.width, r.height) ?: return
        // The camera keeps its highest rate (exposure and motion as at full rate), preferring one that is a
        // multiple of the rate sent, so the frames kept are evenly spaced (5, 10, 15 of 30).
        val captureFps = mode.captureFps.filter { it >= r.fps }.let { rates ->
            rates.lastOrNull { it % r.fps == 0 } ?: rates.lastOrNull() ?: mode.maxFps
        }
        val useScaler = !mode.native || (r.fps < captureFps && !DIRECT_DROP)
        val enc = try {
            H264Encoder(r.width, r.height, r.fps, if (useScaler) r.fps else captureFps, r.bitrateBps, r.profile, ::onFrame).also { e ->
                encoder = e
                e.start()
                val output = if (useScaler) {
                    val src = mode.captureSize
                    GlScaler(src.width, src.height, e.inputSurface, r.width, r.height, r.fps, captureFps)
                        .also { scaler = it }.inputSurface
                } else {
                    e.inputSurface
                }
                camera = CameraSource(this, s.cameraId, captureFps, output) { msg ->
                    main.post { onCameraLost(msg) }
                }.also { it.open() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "pipeline", e)
            stopPipeline()
            request = null
            refuse("encoder: ${e.message}")
            return
        }
        val fixed = r.rotation
        val turn = if (fixed != null) {
            fixed
        } else {
            (rotation ?: PictureRotation(this, s.cameraId) { turned ->
                val c = config?.copy(rotation = turned) ?: return@PictureRotation
                config = c
                server?.sendConfig(c, newStream = false)
                showStreaming(c, mode, captureFps)
            }.also { rotation = it; it.start() }).rotation
        }
        val c = Protocol.StreamConfig(r.width, r.height, r.fps, r.bitrateBps, enc.profile, turn, mode.native)
        config = c
        srv.sendConfig(c)
        enc.requestKeyframe()
        srv.sendState(true, null)
        update { it.copy(error = null) }
        notify("Streaming to ${status.client}")
        showStreaming(c, mode, captureFps)
    }

    private fun showStreaming(c: Protocol.StreamConfig, mode: Capabilities.Mode, captureFps: Int) = update {
        val source = mode.source?.let { s -> " · scaled from ${s.width}x${s.height}" } ?: ""
        val rate = if (captureFps != c.fps) " (camera $captureFps)" else ""
        val rc = encoder?.rateControl?.substringBefore(" ") ?: ""
        it.copy(streaming = "${c.width}x${c.height} @${c.fps}$rate · %.1f Mbps $rc · ${c.profile}$source · turned ${c.rotation}°"
            .format(c.bitrateBps / 1e6))
    }

    /**
     * The camera went away under a running stream: another app took it (the system camera, a video call), or
     * it failed. The pipeline stops and starts again when the camera is free, if the client still wants it, so
     * a server left running for hours survives the phone being used meanwhile.
     */
    private fun onCameraLost(message: String) {
        if (camera == null) return // already stopped
        Log.w(TAG, "camera lost: $message")
        stopPipeline()
        val text = "Camera: $message; resuming when it is free"
        update { it.copy(error = text) }
        server?.sendState(false, text)
        val cameraId = settings?.cameraId ?: return
        val manager = getSystemService(CameraManager::class.java)
        manager.registerAvailabilityCallback(object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) {
                if (id != cameraId) return
                manager.unregisterAvailabilityCallback(this)
                if (server == null || status.client == null || request == null || camera != null) return
                Log.i(TAG, "camera $id free again")
                update { it.copy(error = null) }
                startPipeline()
            }
        }, main)
    }

    /** Stops the camera and encoder; [request] stays (the camera may come back, a client may reconnect). */
    private fun stopPipeline() {
        rotation?.stop()
        rotation = null
        config = null
        camera?.close()
        camera = null
        scaler?.let { Log.i(TAG, "scaler drew ${it.drawn}, dropped ${it.skipped} for the rate") }
        scaler?.release()
        scaler = null
        encoder?.release()
        encoder = null
        update { it.copy(streaming = null, sentFps = 0.0, sentMbps = 0.0) }
    }

    private fun onFrame(au: ByteArray, keyframe: Boolean, ptsUs: Long) {
        val srv = server ?: return
        srv.sendFrame(au, keyframe, ptsUs)
        synchronized(counterLock) {
            windowFrames++
            windowBytes += au.size
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - windowStart
            if (elapsed >= 1000) {
                val fps = windowFrames * 1000.0 / elapsed
                val mbps = windowBytes * 8.0 / elapsed / 1000.0
                windowStart = now
                windowFrames = 0
                windowBytes = 0
                update { it.copy(sentFps = fps, sentMbps = mbps, serverDropped = srv.droppedFrames) }
            }
        }
    }

    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xrcam:stream").apply { acquire() }
        @Suppress("DEPRECATION") // the low-latency mode is not deprecated; only the constructor style is
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "xrcam:stream").apply { acquire() }
    }

    private fun releaseLocks() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock = null
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(settings?.name ?: getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notify(text: String) =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))

    companion object {
        private const val TAG = "xrcam.service"
        const val CHANNEL = "stream"
        private const val NOTIFICATION_ID = 1
        private const val PIPELINE_LINGER_MS = 3000L
        /** Native modes below the camera's rate: the encoder's surface drops frames (else they go through GlScaler). */
        private const val DIRECT_DROP = true
        const val ACTION_START = "com.nodexr.xrcam.START"
        const val ACTION_STOP = "com.nodexr.xrcam.STOP"

        @Volatile var status = Status()
            private set
        private val statusLock = Any()
        private var instance: StreamService? = null

        private fun update(change: (Status) -> Status) {
            synchronized(statusLock) { status = change(status) }
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, StreamService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StreamService::class.java))
        }

        fun restart(context: Context) {
            if (instance == null) return
            stop(context)
            // stopService is asynchronous: start again once onDestroy has run.
            Handler(Looper.getMainLooper()).postDelayed({ start(context) }, 500)
        }
    }
}
