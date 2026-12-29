package com.sal7one.tvtestproject.receiver.transport

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Session-local deadlines in System.nanoTime() / 1000 coordinates, never Unix/NTP epoch PTS.
 * Epoch/filter reference: https://github.com/FDH2/UxPlay/blob/master/lib/raop_ntp.c
 */
class SessionClock(
    val playoutDelayUs: Long = 120_000L,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val wallMillis: () -> Long = System::currentTimeMillis,
) {
    private data class TimingSample(val remote: Long, val localUs: Long, val delayUs: Long) {
        fun localTimeUs(timestamp: Long): Long = localUs + ntpDifferenceUs(timestamp, remote)

        fun agreesWith(other: TimingSample): Boolean {
            // Each midpoint estimate can be off by half its round trip on asymmetric paths.
            val toleranceUs = (delayUs + other.delayUs) / 2 + TIMING_JITTER_US
            return kotlin.math.abs(localTimeUs(other.remote) - other.localUs) <= toleranceUs
        }
    }
    private class PresentationTimeline {
        var adjustmentUs = 0L
        var lastUs = Long.MIN_VALUE

        fun reset() {
            adjustmentUs = 0
            lastUs = Long.MIN_VALUE
        }
    }
    private val samples = ArrayDeque<TimingSample>()
    private var wallOriginUs = wallMillis() * 1000L
    private var monoOriginUs = nowUs()
    private var timingAnchor: TimingSample? = null
    private var pendingStep: TimingSample? = null
    private var lastTimingSendUs = Long.MIN_VALUE
    private var arrivalAnchor: TimingSample? = null
    private var presentationOffsetUs: Long? = null
    private var audioRtp = -1L
    private var audioSamples = 0L
    private var audioNtp = 0L
    private var audioArrivalUs = 0L
    private val audioTimeline = PresentationTimeline()
    private val videoTimeline = PresentationTimeline()

    init {
        require(playoutDelayUs in 70_000L..150_000L)
    }

    fun nowUs(): Long = monotonicNanos() / 1000L

    /** Stable local NTP wall clock: only the initial wall/monotonic correlation uses wall time. */
    @Synchronized
    fun localNtpTimestamp(atUs: Long = nowUs()): Long =
        ntpFromUnixUs(wallOriginUs + (atUs - monoOriginUs))

    /** Four-timestamp NTP exchange; the matching T1 token is validated by TimingReceiver. */
    @Synchronized
    fun observeTiming(
        remoteReceiveNtp: Long,
        remoteTransmitNtp: Long,
        localSendUs: Long,
        localReceiveUs: Long,
    ): Boolean {
        val elapsedUs = localReceiveUs - localSendUs
        val remoteProcessingUs = ntpDifferenceUs(remoteTransmitNtp, remoteReceiveNtp)
        val delayUs = elapsedUs - remoteProcessingUs
        if (localSendUs <= lastTimingSendUs || elapsedUs !in 0L..1_000_000L || remoteProcessingUs < 0L ||
            delayUs !in -1_000L..500_000L || remoteTransmitNtp == 0L || remoteReceiveNtp == 0L
        ) return false
        val sample = TimingSample(remoteTransmitNtp, localReceiveUs - delayUs.coerceAtLeast(0L) / 2L,
            delayUs.coerceAtLeast(0L))
        lastTimingSendUs = localSendUs
        val previous = timingAnchor
        if (previous != null && !previous.agreesWith(sample)) {
            // A single bad low-RTT reply would win the entire eight-sample window.
            // Require two independent exchanges before following a sender clock step.
            if (pendingStep?.agreesWith(sample) != true) {
                pendingStep = sample
                return false
            }
            samples.clear()
            timingAnchor = null
        } else if (previous == null) {
            // A late first NTP reply changes the mapping from sender time to local
            // time. Keep the deadlines we already established from packet arrival.
            val arrival = arrivalAnchor
            if (arrival != null) presentationOffsetUs = presentationOffsetUs?.let {
                it + arrival.localTimeUs(sample.remote) - sample.localUs
            }
        }
        pendingStep = null
        samples.addLast(sample)
        if (samples.size > 8) samples.removeFirst()
        // Favor the newest reply at equal delay so clock drift is observed promptly.
        val best = samples.reduce { a, b -> if (b.delayUs <= a.delayUs) b else a }
        val adjusted = timingAnchor?.let {
            val predicted = it.localTimeUs(best.remote)
            // UxPlay's 0.05 clock filter; avoid replacing a good sample with network jitter.
            predicted + (best.localUs - predicted) / 20L
        } ?: best.localUs
        timingAnchor = best.copy(localUs = adjusted)
        return true
    }

    /** Raw audio/timing NTP uses the same epoch. Mirroring omits the 1900-to-1970 offset. */
    @Synchronized
    fun remoteNtpToLocalUs(timestamp: Long, addEpochOffset: Boolean = false): Long? {
        val anchor = timingAnchor ?: arrivalAnchor ?: return null
        val raw = if (addEpochOffset) timestamp + NTP_EPOCH_OFFSET else timestamp
        return anchor.localTimeUs(raw)
    }

    /** Type 0x54 control packet's sync RTP (offset 4), not its next RTP (offset 16). */
    @Synchronized
    fun updateAudioSync(rtpTimestamp: Long, remoteNtp: Long, receivedAtUs: Long = nowUs()): Boolean {
        if (remoteNtp == 0L) return false
        // Ignore reordered or duplicate UDP syncs, but allow a sender clock restart
        // after several missed syncs. Subtraction is modular across the NTP era wrap.
        if (audioNtp != 0L && remoteNtp - audioNtp <= 0L &&
            receivedAtUs - audioArrivalUs < SYNC_EXPIRY_US
        ) return false
        audioRtp = rtpTimestamp and 0xffff_ffffL
        audioSamples = 0L
        audioNtp = remoteNtp
        audioArrivalUs = receivedAtUs
        // An authoritative RTP/NTP pair rejoins the common mapping after an RTP-only jump.
        audioTimeline.adjustmentUs = 0
        if (timingAnchor == null && arrivalAnchor == null) {
            arrivalAnchor = TimingSample(remoteNtp, receivedAtUs, 0L)
        }
        return true
    }

    @Synchronized
    fun audioPresentationTimeUs(
        rtpTimestamp: Long,
        sampleRate: Int,
        receivedAtUs: Long = nowUs(),
    ): Long {
        require(sampleRate in 1..384_000)
        val rtp = rtpTimestamp and 0xffff_ffffL
        if (audioRtp < 0L) {
            audioArrivalUs = receivedAtUs
        } else {
            // Extend consecutive 32-bit stamps. A delta from a fixed sync point
            // changes sign after 2^31 samples (12.4 h at 48 kHz) without fresh sync.
            audioSamples += rtpDifference(rtp, audioRtp)
        }
        audioRtp = rtp
        val originUs = if (audioNtp == 0L) {
            audioArrivalUs
        } else {
            (timingAnchor ?: arrivalAnchor)?.localTimeUs(audioNtp) ?: audioArrivalUs
        }
        // Convert total samples, never rounded packet durations. Split whole seconds
        // before multiplying so even years of continuous playback cannot overflow.
        val elapsedUs = audioSamples / sampleRate * 1_000_000L +
            audioSamples % sampleRate * 1_000_000L / sampleRate
        return boundedPresentation(originUs + elapsedUs, receivedAtUs, audioTimeline)
    }

    /** Mirroring headers must be read little-endian before calling this method. */
    @Synchronized
    fun videoPresentationTimeUs(timestamp: Long, receivedAtUs: Long = nowUs()): Long {
        val raw = timestamp + NTP_EPOCH_OFFSET
        if (timingAnchor == null && arrivalAnchor == null) {
            arrivalAnchor = TimingSample(raw, receivedAtUs, 0L)
        }
        val sourceUs = (timingAnchor ?: arrivalAnchor)?.localTimeUs(raw) ?: receivedAtUs
        return boundedPresentation(sourceUs, receivedAtUs, videoTimeline)
    }

    private fun boundedPresentation(sourceUs: Long, receivedAtUs: Long, timeline: PresentationTimeline): Long {
        // Until a sync pair arrives, RTP is relative to local arrival. Applying a
        // sender-clock correction here would inject a gap in otherwise steady audio.
        val offset = if (timeline === audioTimeline && audioNtp == 0L) {
            playoutDelayUs
        } else {
            presentationOffsetUs ?: (receivedAtUs + playoutDelayUs - sourceUs).also {
                presentationOffsetUs = it
            }
        }
        val minimumUs = receivedAtUs - MAX_LATE_PRESENTATION_US
        // A burst adds sample time to the playout delay. This matches AudioPipeline's
        // 160 ms PCM/ingress budget, not its much looser one-second admission guard.
        val maximumUs = receivedAtUs + playoutDelayUs + MAX_PRESENTATION_BURST_US
        val monotonicFloorUs = timeline.lastUs + 1L
        val commonUs = sourceUs + offset
        var candidate = commonUs + timeline.adjustmentUs
        if (candidate !in minimumUs..maximumUs && commonUs in minimumUs..maximumUs) {
            // The sender returned to its original epoch after a bad packet.
            timeline.adjustmentUs = 0L
            candidate = commonUs
        }
        if (candidate !in minimumUs..maximumUs) {
            // Isolate a sender timestamp discontinuity to its stream. Moving the shared
            // origin here makes interleaved good A/V timestamps repeatedly rebase each other.
            val rebasedUs = maxOf(receivedAtUs + playoutDelayUs, monotonicFloorUs).coerceAtMost(maximumUs)
            timeline.adjustmentUs += rebasedUs - candidate
            candidate = rebasedUs
        }
        // At the hard future boundary a duplicate is safer than an unbounded deadline;
        // the sink already rejects non-increasing PTS. Normal bounded bursts never hit it.
        return maxOf(candidate, monotonicFloorUs).coerceIn(minimumUs, maximumUs).also {
            timeline.lastUs = it
        }
    }

    /** RTSP FLUSH resets the audio timeline without discarding timing/video synchronization. */
    @Synchronized
    fun resetAudio() {
        audioRtp = -1L
        audioSamples = 0L
        audioNtp = 0L
        audioTimeline.reset()
        resetOriginIfIdle()
    }

    /** A video-only TEARDOWN can be followed by another SETUP on this connection. */
    @Synchronized
    fun resetVideo() {
        videoTimeline.reset()
        resetOriginIfIdle()
    }

    private fun resetOriginIfIdle() {
        if (audioTimeline.lastUs == Long.MIN_VALUE && videoTimeline.lastUs == Long.MIN_VALUE) {
            presentationOffsetUs = null
            if (audioNtp == 0L) arrivalAnchor = null
        }
    }

    @Synchronized
    fun reset() {
        samples.clear()
        timingAnchor = null
        pendingStep = null
        lastTimingSendUs = Long.MIN_VALUE
        arrivalAnchor = null
        presentationOffsetUs = null
        videoTimeline.reset()
        resetAudio()
        wallOriginUs = wallMillis() * 1000L
        monoOriginUs = nowUs()
    }

    companion object {
        private const val TIMING_JITTER_US = 20_000L
        private const val SYNC_EXPIRY_US = 3_000_000L
        private const val MAX_PRESENTATION_BURST_US = 160_000L
        private const val MAX_LATE_PRESENTATION_US = 30_000L
        const val NTP_SECONDS_1900_TO_1970 = 2_208_988_800L
        val NTP_EPOCH_OFFSET: Long = NTP_SECONDS_1900_TO_1970 shl 32

        fun ntpFromUnixUs(unixUs: Long): Long {
            val seconds = Math.floorDiv(unixUs, 1_000_000L) + NTP_SECONDS_1900_TO_1970
            val fraction = (Math.floorMod(unixUs, 1_000_000L) shl 32) / 1_000_000L
            return (seconds shl 32) or fraction
        }

        /** Modular Q32.32 difference handles the 2036 wrap and arbitrary sender boot epochs. */
        fun ntpDifferenceUs(end: Long, start: Long): Long {
            val delta = end - start
            return (delta shr 32) * 1_000_000L +
                ((delta and 0xffff_ffffL) * 1_000_000L ushr 32)
        }

        fun rtpDifference(end: Long, start: Long): Long = (end - start).toInt().toLong()

        fun readNtp(bytes: ByteArray, offset: Int, littleEndian: Boolean = false): Long {
            require(offset >= 0 && offset <= bytes.size - 8)
            return ByteBuffer.wrap(bytes, offset, 8)
                .order(if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long
        }

        fun writeNtp(bytes: ByteArray, offset: Int, timestamp: Long) {
            require(offset >= 0 && offset <= bytes.size - 8)
            ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.BIG_ENDIAN).putLong(timestamp)
        }
    }
}
