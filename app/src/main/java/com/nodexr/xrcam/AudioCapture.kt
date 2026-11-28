package com.nodexr.xrcam

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The microphone, from AUDIO_START to AUDIO_STOP (PROTOCOL.md section 8), on its own thread: AudioRecord reads
 * 20 ms frames, VoiceGate decides what is sent, and the frames it passes go out as AUDIO_DATA records of up to
 * [FRAMES_PER_RECORD] frames (~100 ms): PCM as it is, or through MediaCodec's Opus encoder, one 20 ms packet per
 * frame, each packet length-prefixed. A record never spans two segments: a segment's end sends what is pending,
 * flagged as its last.
 *
 * Every ~250 ms it reports the level ([Listener.onLevel], when the request asks for levels) and whether Android
 * silences the microphone (another app with priority, or the privacy toggle: the capture then gets zeros).
 *
 * The Opus encoder is fed exactly one 20 ms frame per input buffer and gives one packet back for each, so
 * packets leave as their frames do; its algorithmic delay (pre-skip) is in the OpusHead.
 *
 * The input: the phone's own microphone is Android's choice (no preferred device). A USB or wired headset is the
 * preferred device, recorded with the request's source. A Bluetooth headset is recorded as a call: it becomes the
 * communication device (Android then opens SCO, or the LE Audio link), which can take a second or two, so that
 * part runs on the capture thread and a failure arrives through [Listener.onError]; the source is then
 * VOICE_COMMUNICATION. The communication device is cleared when the capture stops, which gives the headset back
 * to music. A capture that Android routes to another microphone than the one asked for fails rather than
 * quietly recording the wrong one.
 */
class AudioCapture(
    private val context: Context,
    request: AudioCaps.Request,
    private val input: AudioInputs.Input,
    /** Null for the phone's own microphone. */
    private val device: AudioDeviceInfo?,
    private val listener: Listener,
) {
    interface Listener {
        /** An AUDIO_DATA record; on the capture thread. */
        fun onData(flags: Int, segment: Int, seq: Int, ptsUs: Long, payload: ByteArray)
        fun onLevel(rmsDbfs: Double, peakDbfs: Double, gateOpen: Boolean)
        fun onGate(open: Boolean, segment: Int)
        fun onSilenced(silenced: Boolean)
        /** The capture failed and has stopped. */
        fun onError(message: String)
    }

    private val codec = request.codec
    private val rate = request.sampleRate
    private val frameSamples = rate * VoiceGate.FRAME_MS / 1000
    @Volatile private var request = request
    @Volatile private var pending: AudioCaps.Request? = null
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var encoder: MediaCodec? = null
    private var thread: Thread? = null

    /** For AUDIO_STATE: the Opus decoder's header, null for PCM. */
    val opusHead: ByteArray? = if (codec == AudioCaps.OPUS) Protocol.opusHead(OPUS_PRE_SKIP) else null

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var communicationSet = false

    /**
     * Opens the microphone (and the encoder) and starts the thread; throws when the microphone cannot be had. A
     * Bluetooth input is opened on the thread instead, and its failure is reported with [Listener.onError].
     */
    fun start() {
        if (device != null && input.bluetooth) {
            running = true
            thread = Thread({
                try {
                    connectBluetooth(device)
                    if (!running) return@Thread
                    open()
                } catch (e: Exception) {
                    Log.e(TAG, "open ${input.name}", e)
                    running = false
                    release()
                    listener.onError(e.message ?: e.toString())
                    return@Thread
                }
                run()
            }, "xrcam-audio").also { it.start() }
            return
        }
        open()
        running = true
        thread = Thread(::run, "xrcam-audio").also { it.start() }
    }

    /** Makes [d] the communication device and waits for Android to switch to it (SCO connects). */
    private fun connectBluetooth(d: AudioDeviceInfo) {
        val target = audioManager.availableCommunicationDevices.firstOrNull { AudioInputs.sameBluetooth(it, d) }
            ?: throw IllegalStateException("${input.name} cannot be used as a microphone")
        if (!audioManager.setCommunicationDevice(target)) throw IllegalStateException("Android refused to use ${input.name}")
        communicationSet = true
        val deadline = System.nanoTime() + BLUETOOTH_CONNECT_TIMEOUT_MS * 1_000_000
        while (running) {
            val now = audioManager.communicationDevice
            if (now != null && AudioInputs.sameBluetooth(now, d)) return
            if (System.nanoTime() > deadline) throw IllegalStateException("${input.name} did not connect as a microphone")
            Thread.sleep(BLUETOOTH_POLL_MS)
        }
    }

    @SuppressLint("MissingPermission") // AudioCaps only offers audio once RECORD_AUDIO is granted
    private fun open() {
        val source = when {
            device != null && input.bluetooth -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            request.source == AudioCaps.MIC -> MediaRecorder.AudioSource.MIC
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(min, frameSamples * 2 * BUFFER_FRAMES))
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            release()
            throw IllegalStateException("${input.name} could not be opened")
        }
        record = r
        try {
            if (device != null) r.setPreferredDevice(device)
            if (codec == AudioCaps.OPUS) encoder = openOpus(request.bitrateBps)
            r.startRecording()
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("the microphone is busy")
            checkRouted(r)
        } catch (e: Exception) {
            release()
            throw e
        }
        val sourceName = if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) AudioCaps.VOICE_COMMUNICATION else request.source
        Log.i(TAG, "started: ${request.codec} $rate Hz, $sourceName, ${input.id} (routed to ${r.routedDevice?.productName})")
    }

    /** Fails when Android records from another microphone than the input asked for (unknown routes pass). */
    private fun checkRouted(r: AudioRecord) {
        val want = device ?: return
        val routed = r.routedDevice ?: return
        if (routed.type != want.type) {
            throw IllegalStateException("Android records from ${routed.productName} (type ${routed.type}) instead of ${input.name}")
        }
    }

    /** Changes the gate and levels of a running capture (the codec, rate and source stay). */
    fun reconfigure(r: AudioCaps.Request) {
        pending = r
    }

    /** Ends an open segment, stops the thread and releases the microphone. */
    fun stop() {
        running = false
        thread?.let {
            it.join(STOP_TIMEOUT_MS)
            if (it.isAlive) Log.w(TAG, "capture thread did not stop")
        }
        thread = null
        release()
    }

    private fun release() {
        try {
            record?.stop()
        } catch (_: IllegalStateException) {
        }
        record?.release()
        record = null
        if (communicationSet) {
            audioManager.clearCommunicationDevice()
            communicationSet = false
        }
        encoder?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        encoder = null
    }

    private fun openOpus(bitrateBps: Int): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameSamples * 2)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    // The capture thread.

    private val out = ByteArrayOutputStream()
    private var outFrames = 0
    private var outPts = 0L
    private var outStart = false
    private var outSegment = 0
    private var seq = 0
    private val info = MediaCodec.BufferInfo()

    private val gate = VoiceGate(request.thresholdDbfs, request.prerollMs, request.hangoverMs, object : VoiceGate.Sink {
        override fun frame(segment: Int, first: Boolean, samples: ShortArray, ptsUs: Long) {
            if (first) {
                outStart = true
                outSegment = segment
                listener.onGate(true, segment)
            }
            if (encoder == null) {
                val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asShortBuffer().put(samples)
                add(bytes.array(), ptsUs)
            } else {
                encode(samples, ptsUs)
            }
        }

        override fun end(segment: Int) {
            if (encoder != null) drain(DRAIN_AT_END_US)
            flush(end = true)
            listener.onGate(false, segment)
        }
    })

    private fun run() {
        val r = record ?: return
        var framesRead = 0L
        var baseUs = -1L
        var levelFrames = 0
        var levelSum = 0.0
        var levelPeak = VoiceGate.FLOOR_DBFS
        var silenced = false
        var silencedChecked = 0
        try {
            while (running) {
                pending?.let { p ->
                    pending = null
                    request = p
                    gate.configure(p.thresholdDbfs, p.prerollMs, p.hangoverMs)
                }
                val samples = ShortArray(frameSamples)
                var got = 0
                while (got < frameSamples && running) {
                    val n = r.read(samples, got, frameSamples - got, AudioRecord.READ_BLOCKING)
                    if (n < 0) throw IllegalStateException("microphone read failed ($n)")
                    got += n
                }
                if (got < frameSamples) break
                if (baseUs < 0) baseUs = captureStartUs(r)
                val ptsUs = baseUs + framesRead * 1_000_000 / rate
                framesRead += frameSamples

                val rms = VoiceGate.rmsDbfs(samples)
                gate.push(samples, ptsUs, rms)

                // Levels: the mean power and the peak over ~250 ms.
                levelSum += Math.pow(10.0, rms / 10)
                levelPeak = maxOf(levelPeak, VoiceGate.peakDbfs(samples))
                if (++levelFrames == LEVEL_FRAMES) {
                    if (request.levels) listener.onLevel(10 * Math.log10(levelSum / levelFrames).coerceAtLeast(VoiceGate.FLOOR_DBFS), levelPeak, gate.open)
                    levelFrames = 0
                    levelSum = 0.0
                    levelPeak = VoiceGate.FLOOR_DBFS
                }
                if (++silencedChecked == SILENCED_CHECK_FRAMES) {
                    silencedChecked = 0
                    val now = r.activeRecordingConfiguration?.isClientSilenced ?: false
                    if (now != silenced) {
                        silenced = now
                        listener.onSilenced(now)
                    }
                }
            }
            gate.close()
        } catch (e: Exception) {
            Log.e(TAG, "capture", e)
            running = false
            listener.onError(e.message ?: e.toString())
        }
    }

    /** The capture time of the first sample, on the monotonic clock: AudioRecord's timestamp, else now. */
    private fun captureStartUs(r: AudioRecord): Long {
        val ts = AudioTimestamp()
        val firstFrameUs = System.nanoTime() / 1000 - frameSamples * 1_000_000L / rate
        if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return firstFrameUs
        return ts.nanoTime / 1000 - ts.framePosition * 1_000_000 / rate
    }

    private fun encode(samples: ShortArray, ptsUs: Long) {
        val enc = encoder ?: return
        val i = enc.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (i < 0) {
            Log.w(TAG, "Opus encoder busy: frame dropped")
        } else {
            val buf = enc.getInputBuffer(i)!!
            buf.clear()
            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
            enc.queueInputBuffer(i, 0, samples.size * 2, ptsUs, 0)
        }
        drain(0)
    }

    /** Takes every packet the encoder has ready (waiting up to [timeoutUs] for each). */
    private fun drain(timeoutUs: Long) {
        val enc = encoder ?: return
        while (true) {
            val o = enc.dequeueOutputBuffer(info, timeoutUs)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (o < 0) continue // format or buffers changed
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val packet = ByteArray(2 + info.size)
                packet[0] = (info.size shr 8).toByte()
                packet[1] = info.size.toByte()
                enc.getOutputBuffer(o)!!.apply {
                    position(info.offset)
                    get(packet, 2, info.size)
                }
                add(packet, info.presentationTimeUs)
            }
            enc.releaseOutputBuffer(o, false)
        }
    }

    private fun add(bytes: ByteArray, ptsUs: Long) {
        if (outFrames == 0) outPts = ptsUs
        out.write(bytes)
        if (++outFrames == FRAMES_PER_RECORD) flush(end = false)
    }

    private fun flush(end: Boolean) {
        if (outFrames == 0 && !end) return
        val flags = (if (outStart) Protocol.AUDIO_SEGMENT_START else 0) or (if (end) Protocol.AUDIO_SEGMENT_END else 0)
        listener.onData(flags, outSegment, seq++, outPts, out.toByteArray())
        out.reset()
        outFrames = 0
        outStart = false
    }

    private companion object {
        const val TAG = "xrcam.audio"
        /** ~100 ms per record. */
        const val FRAMES_PER_RECORD = 5
        /** ~250 ms. */
        const val LEVEL_FRAMES = 12
        const val SILENCED_CHECK_FRAMES = 50
        const val BUFFER_FRAMES = 10
        const val STOP_TIMEOUT_MS = 1000L
        const val INPUT_TIMEOUT_US = 20_000L
        const val DRAIN_AT_END_US = 5_000L
        /** libopus' lookahead at 48 kHz (6.5 ms), what Android's encoder reports as its delay. */
        const val OPUS_PRE_SKIP = 312
        /** Android connects SCO in about a second. */
        const val BLUETOOTH_CONNECT_TIMEOUT_MS = 4000L
        const val BLUETOOTH_POLL_MS = 50L
    }
}
