package com.nodexr.xrcam

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The voice gate (PROTOCOL.md section 8), fed one 20 ms frame at a time with its level. While closed it only
 * keeps the last [prerollMs] of frames; a frame at or above the threshold opens a segment, which starts with
 * those held frames, and the segment ends once the level has stayed below the threshold for longer than
 * [hangoverMs] (that last quiet frame is not sent: it is held for the next pre-roll). A null threshold passes
 * everything as one segment, until [close].
 *
 * Plain Kotlin, no Android: VoiceGateTest runs it on the JVM.
 */
class VoiceGate(thresholdDbfs: Double?, prerollMs: Int, hangoverMs: Int, private val sink: Sink) {
    interface Sink {
        /** A frame to send, in order; [first]: the first frame of [segment]. */
        fun frame(segment: Int, first: Boolean, samples: ShortArray, ptsUs: Long)
        /** [segment] is over; no frame of it follows. */
        fun end(segment: Int)
    }

    private class Held(val samples: ShortArray, val ptsUs: Long)

    var thresholdDbfs: Double? = thresholdDbfs
        private set
    /** The last segment opened (segments are numbered from 1). */
    var segment = 0
        private set
    var open = false
        private set
    private var prerollFrames = 0
    private var hangoverFrames = 0
    private val preroll = ArrayDeque<Held>()
    /** Quiet frames in a row while open. */
    private var quiet = 0

    init {
        configure(thresholdDbfs, prerollMs, hangoverMs)
    }

    /** Changes the gate without a break; an open segment stays open (and ends by the new hangover). */
    fun configure(thresholdDbfs: Double?, prerollMs: Int, hangoverMs: Int) {
        this.thresholdDbfs = thresholdDbfs
        prerollFrames = prerollMs / FRAME_MS
        hangoverFrames = hangoverMs / FRAME_MS
        while (preroll.size > prerollFrames) preroll.removeFirst()
    }

    /** One frame and its level (its [rmsDbfs]). The gate may keep [samples] (for the pre-roll): pass a new array each time. */
    fun push(samples: ShortArray, ptsUs: Long, levelDbfs: Double) {
        val t = thresholdDbfs
        val loud = t == null || levelDbfs >= t
        if (!open) {
            if (!loud) {
                hold(samples, ptsUs)
                return
            }
            open = true
            segment++
            quiet = 0
            var first = true
            for (h in preroll) {
                sink.frame(segment, first, h.samples, h.ptsUs)
                first = false
            }
            preroll.clear()
            sink.frame(segment, first, samples, ptsUs)
            return
        }
        if (loud) quiet = 0 else quiet++
        if (quiet > hangoverFrames) {
            end()
            hold(samples, ptsUs)
            return
        }
        sink.frame(segment, false, samples, ptsUs)
    }

    /** Ends an open segment (the capture stops). */
    fun close() {
        if (open) end()
        preroll.clear()
    }

    private fun end() {
        open = false
        quiet = 0
        sink.end(segment)
    }

    private fun hold(samples: ShortArray, ptsUs: Long) {
        if (prerollFrames == 0) return
        if (preroll.size == prerollFrames) preroll.removeFirst()
        preroll.addLast(Held(samples, ptsUs))
    }

    companion object {
        const val FRAME_MS = 20
        /** Silence, and anything quieter. */
        const val FLOOR_DBFS = -90.0

        /** [amplitude] (1 = full scale) in dBFS, floored at [FLOOR_DBFS]. */
        fun dbfs(amplitude: Double): Double = if (amplitude <= 0) FLOOR_DBFS else max(FLOOR_DBFS, 20 * log10(amplitude))

        fun rmsDbfs(samples: ShortArray): Double {
            if (samples.isEmpty()) return FLOOR_DBFS
            var sum = 0.0
            for (s in samples) sum += s.toDouble() * s
            return dbfs(sqrt(sum / samples.size) / 32768.0)
        }

        fun peakDbfs(samples: ShortArray): Double {
            var peak = 0
            for (s in samples) peak = max(peak, abs(s.toInt()))
            return dbfs(peak / 32768.0)
        }
    }
}
