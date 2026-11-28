package com.nodexr.xrcam

import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.WebSocketImpl
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The WebSocket server (PROTOCOL.md in this project): the HMAC handshake with the shared key, then
 * AES-GCM records. One client at a time; a newly authenticated client replaces the previous one. A client gets
 * frames only from the CONFIG that answers its START ([sendConfig]) until a STATE that says it is not streaming
 * ([sendState]): a pipeline still lingering for the previous client sends the next one nothing before it asks.
 *
 * [sendFrame] is called on the encoder's thread. A client whose socket cannot keep up (more than
 * [MAX_QUEUED_FRAMES] records waiting to go out) loses frames up to the next keyframe, and one is requested at
 * once, so the stream never lags behind by more than a few frames and the decoder never sees a broken reference.
 *
 * Audio ([sendAudioData], on the capture thread) is independent of the video's START/STOP and is never dropped
 * for it: while audio runs, one more record may wait before video drops. Only when the socket is [MAX_QUEUED_AUDIO]
 * records behind is the current audio segment cut short (a record with just its end flag), and audio resumes with
 * the next segment once the queue has drained (PROTOCOL.md section 7).
 */
class XrCamServer(
    address: InetSocketAddress,
    private val key: ByteArray,
    private val listener: Listener,
) : WebSocketServer(address) {
    interface Listener {
        /** A client passed the handshake; send it the capabilities ([sendCapabilities]). */
        fun onClientAuthenticated(address: String)
        fun onClientGone()
        fun onCapabilitiesRequested()
        /** [json]: the START body; answer with [sendConfig] + [sendState], or [sendState] with an error. */
        fun onStartRequested(json: String)
        fun onStopRequested()
        fun onKeyframeRequested()
        fun onClientStats(json: String)
        /** [json]: the AUDIO_START body; answer with [sendAudioState]. */
        fun onAudioStartRequested(json: String)
        fun onAudioStopRequested()
        fun onServerError(message: String)
    }

    private class Client(val conn: WebSocket) {
        val serverNonce = Crypto.newNonce()
        var sealer: Crypto.RecordSealer? = null
        var opener: Crypto.RecordOpener? = null
        var waitForKeyframe = true
        /** Between an accepted START's CONFIG and a not-streaming STATE. */
        var started = false
        var dropped = 0L
        /** Between an AUDIO_STATE that says on and one that says off. */
        var audioOn = false
        /** The audio segment cut short for a full queue, 0 for none. */
        var audioCut = 0
        val authenticated get() = sealer != null
    }

    private val timeouts = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var active: Client? = null
    val droppedFrames: Long get() = active?.dropped ?: 0

    init {
        isReuseAddr = true
        isTcpNoDelay = true
        connectionLostTimeout = 10
    }

    override fun onStart() {
        Log.i(TAG, "listening on $address")
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        if (handshake.resourceDescriptor.substringBefore('?') != Protocol.PATH) {
            conn.close(Protocol.CLOSE_PROTOCOL, "unknown path")
            return
        }
        val client = Client(conn)
        conn.setAttachment(client)
        val hello = JSONObject()
            .put("type", "hello")
            .put("v", Protocol.VERSION)
            .put("serverNonce", Base64.getEncoder().encodeToString(client.serverNonce))
        conn.send(hello.toString())
        timeouts.schedule({
            if (!client.authenticated && conn.isOpen) conn.close(Protocol.CLOSE_TIMEOUT, "handshake timeout")
        }, HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        Log.i(TAG, "connection from ${conn.remoteSocketAddress}")
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val client = conn.getAttachment<Client>() ?: return
        if (client.authenticated) {
            conn.close(Protocol.CLOSE_PROTOCOL, "text after auth")
            return
        }
        try {
            val auth = JSONObject(message)
            if (auth.getString("type") != "auth") throw Crypto.ProtocolException("expected auth")
            val clientNonce = Base64.getDecoder().decode(auth.getString("clientNonce"))
            val mac = Base64.getDecoder().decode(auth.getString("mac"))
            if (clientNonce.size != Crypto.NONCE_BYTES) throw Crypto.ProtocolException("bad nonce")
            if (!Crypto.macEquals(mac, Crypto.clientMac(key, client.serverNonce, clientNonce))) {
                Log.w(TAG, "auth failed from ${conn.remoteSocketAddress}")
                conn.close(Protocol.CLOSE_AUTH, "auth failed")
                return
            }
            val keys = Crypto.deriveSessionKeys(key, client.serverNonce, clientNonce)
            val reply = JSONObject()
                .put("type", "auth-ok")
                .put("mac", Base64.getEncoder().encodeToString(Crypto.serverMac(key, client.serverNonce, clientNonce)))
            synchronized(client) {
                conn.send(reply.toString())
                client.opener = Crypto.RecordOpener(keys.c2s)
                client.sealer = Crypto.RecordSealer(keys.s2c)
            }
            val previous = active
            active = client
            if (previous != null && previous !== client) previous.conn.close(Protocol.CLOSE_REPLACED, "replaced")
            Log.i(TAG, "authenticated ${conn.remoteSocketAddress}")
            listener.onClientAuthenticated(conn.remoteSocketAddress?.address?.hostAddress ?: "?")
        } catch (e: Exception) {
            Log.w(TAG, "bad handshake: $e")
            conn.close(Protocol.CLOSE_PROTOCOL, "bad handshake")
        }
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val client = conn.getAttachment<Client>() ?: return
        val opener = client.opener
        if (opener == null) {
            conn.close(Protocol.CLOSE_PROTOCOL, "binary before auth")
            return
        }
        val plain = try {
            opener.open(message)
        } catch (e: Crypto.ProtocolException) {
            Log.w(TAG, "bad record: ${e.message}")
            conn.close(Protocol.CLOSE_PROTOCOL, "bad record")
            return
        }
        if (plain.isEmpty() || client !== active) return
        when (plain[0]) {
            Protocol.MSG_REQUEST_KEYFRAME -> listener.onKeyframeRequested()
            Protocol.MSG_STATS -> listener.onClientStats(String(plain, 1, plain.size - 1, Charsets.UTF_8))
            Protocol.MSG_GET_CAPABILITIES -> listener.onCapabilitiesRequested()
            Protocol.MSG_START -> listener.onStartRequested(String(plain, 1, plain.size - 1, Charsets.UTF_8))
            Protocol.MSG_STOP -> listener.onStopRequested()
            Protocol.MSG_AUDIO_START -> listener.onAudioStartRequested(String(plain, 1, plain.size - 1, Charsets.UTF_8))
            Protocol.MSG_AUDIO_STOP -> listener.onAudioStopRequested()
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        val client = conn.getAttachment<Client>()
        Log.i(TAG, "closed ${conn.remoteSocketAddress}: $code $reason")
        if (client != null && client === active) {
            active = null
            listener.onClientGone()
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "error ${conn?.remoteSocketAddress}", ex)
        if (conn == null) listener.onServerError(ex.message ?: ex.toString())
    }

    /**
     * [newStream]: an accepted START, or the pictures change (size, profile), so frames wait for the next keyframe;
     * not for a rotation.
     */
    fun sendConfig(config: Protocol.StreamConfig, newStream: Boolean = true) {
        val client = active ?: return
        synchronized(client) {
            val sealer = client.sealer ?: return
            if (newStream) {
                client.waitForKeyframe = true
                client.started = true
            }
            send(client, sealer.seal(Protocol.configPayload(config)))
        }
    }

    fun sendCapabilities(json: String) {
        val client = active ?: return
        synchronized(client) {
            val sealer = client.sealer ?: return
            send(client, sealer.seal(Protocol.capabilitiesPayload(json)))
        }
    }

    /** Not [streaming]: no more frames go to this client until the CONFIG of its next START. */
    fun sendState(streaming: Boolean, error: String?) {
        val client = active ?: return
        synchronized(client) {
            val sealer = client.sealer ?: return
            if (!streaming) client.started = false
            send(client, sealer.seal(Protocol.statePayload(streaming, error)))
        }
    }

    fun sendFrame(accessUnit: ByteArray, keyframe: Boolean, ptsUs: Long) {
        val client = active ?: return
        if (!client.conn.isOpen) return
        var askKeyframe = false
        synchronized(client) {
            val sealer = client.sealer ?: return
            if (!client.started) return
            val queued = queued(client) - if (client.audioOn) 1 else 0
            val behind = if (keyframe) queued > MAX_QUEUED_KEYFRAME else queued > MAX_QUEUED_FRAMES
            if (behind || (client.waitForKeyframe && !keyframe)) {
                client.dropped++
                if (!client.waitForKeyframe || keyframe) askKeyframe = true
                client.waitForKeyframe = true
                return@synchronized
            }
            client.waitForKeyframe = false
            send(client, sealer.seal(Protocol.frameHeader(keyframe, ptsUs), accessUnit))
        }
        if (askKeyframe) listener.onKeyframeRequested()
    }

    /** [payload]: Protocol.audioStatePayload; [on] says whether audio now runs. */
    fun sendAudioState(payload: ByteArray, on: Boolean) {
        val client = active ?: return
        synchronized(client) {
            val sealer = client.sealer ?: return
            client.audioOn = on
            client.audioCut = 0
            send(client, sealer.seal(payload))
        }
    }

    fun sendAudioData(flags: Int, segment: Int, seq: Int, ptsUs: Long, payload: ByteArray) {
        val client = active ?: return
        if (!client.conn.isOpen) return
        synchronized(client) {
            val sealer = client.sealer ?: return
            if (!client.audioOn) return
            val queued = queued(client)
            val first = flags and Protocol.AUDIO_SEGMENT_START != 0
            if (client.audioCut != 0) {
                // Cut: wait for a new segment and a drained queue.
                if (!first || queued > AUDIO_RESUME_QUEUED) return
                client.audioCut = 0
            }
            if (queued > MAX_QUEUED_AUDIO) {
                client.audioCut = segment
                Log.w(TAG, "audio: socket behind, segment $segment cut")
                // A segment not started yet is skipped whole; one under way is ended.
                if (!first) send(client, sealer.seal(Protocol.audioDataHeader(Protocol.AUDIO_SEGMENT_END, segment, seq, ptsUs)))
                return
            }
            send(client, sealer.seal(Protocol.audioDataHeader(flags, segment, seq, ptsUs), payload))
        }
    }

    fun sendAudioLevel(rmsDbfs: Double, peakDbfs: Double, gateOpen: Boolean) {
        val client = active ?: return
        synchronized(client) {
            val sealer = client.sealer ?: return
            if (!client.audioOn) return
            send(client, sealer.seal(Protocol.audioLevelPayload(rmsDbfs, peakDbfs, gateOpen)))
        }
    }

    private fun queued(client: Client) = (client.conn as? WebSocketImpl)?.outQueue?.size ?: 0

    private fun send(client: Client, record: ByteBuffer) {
        try {
            client.conn.send(record)
        } catch (e: Exception) {
            Log.w(TAG, "send: $e")
        }
    }

    fun shutdown() {
        timeouts.shutdownNow()
        try {
            stop(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "xrcam.server"
        const val HANDSHAKE_TIMEOUT_MS = 5000L
        const val MAX_QUEUED_FRAMES = 2
        /** A keyframe still goes out behind a few frames: dropping it too would only wait 2 s for the next. */
        const val MAX_QUEUED_KEYFRAME = 6
        /** About 2 s of records (video at 30 fps plus audio). */
        const val MAX_QUEUED_AUDIO = 60
        const val AUDIO_RESUME_QUEUED = 10
    }
}
