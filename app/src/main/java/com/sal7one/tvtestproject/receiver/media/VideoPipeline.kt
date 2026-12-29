package com.sal7one.tvtestproject.receiver.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.sal7one.tvtestproject.receiver.VideoConfig
import com.sal7one.tvtestproject.receiver.VideoSink
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Session-owned AVC decoder. enqueue accepts one complete length-prefixed access unit.
 * ptsUs is an absolute System.nanoTime()/1000 deadline, not a stream-relative timestamp.
 * configure validates and accepts configuration; decoder failures are reported by onError/lastError.
 * The caller retains ownership of Surface objects and must call flush on transport discontinuities.
 */
class VideoPipeline(
    private val onError: ((String) -> Unit)? = null,
    private val onRenderAttempt: (() -> Unit)? = null,
) : VideoSink {
    private class InputTimeout(val failedRevision: Long) : Exception("Video input backpressure timed out")
    private data class DesiredState(val config: VideoConfig, val surface: Surface?, val revision: Long)
    private data class Candidate(val name: String, val hardware: Boolean, val lowLatency: Boolean)
    private data class PreparedAvc(val config: VideoConfig, val dimensions: H264Config.SpsDimensions,
        val sps: ByteArray, val pps: ByteArray)
    private var preparedAvc: PreparedAvc? = null // Decoder worker only; reusable across surface recreation.

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val monitor = Object()
    private val queue = VideoInputQueue()
    private var activePpsId = -1
    private var configuration: VideoConfig? = null
    private var outputSurface: Surface? = null
    private var revision = 0L
    private var failedRevision = -1L
    private var waitingForIdr = true
    private var closed = false
    private var error: String? = null
    private var lastBackpressureLogNs = Long.MIN_VALUE
    private val timing = VideoTimingMetrics() // Decoder worker only.
    private var renderedRevision = -1L // Decoder worker only.
    private val worker = Thread(::decodeLoop, "FossMirrorTV-Video").apply {
        isDaemon = true
        start()
    }

    val lastError: String? get() = synchronized(monitor) { error }
    val videoSize: Pair<Int, Int>? get() = synchronized(monitor) { configuration?.let { it.width to it.height } }

    override fun configure(config: VideoConfig): Boolean {
        val validated = try {
            H264Config.fromParameterSets(config.sps, config.pps, config.nalLengthSize)
        } catch (e: IllegalArgumentException) {
            reportError("Invalid AVC configuration: ${e.message}", e)
            return false
        }
        return synchronized(monitor) {
            if (closed) return@synchronized false
            if (!sameConfiguration(configuration, validated) || failedRevision == revision) {
                setConfigurationLocked(validated)
            }
            monitor.notifyAll()
            true
        }
    }

    override fun enqueue(accessUnit: ByteArray, ptsUs: Long, isKeyframe: Boolean): Boolean {
        val state = synchronized(monitor) {
            if (closed || configuration == null || failedRevision == revision) return false
            desiredStateLocked()
        }
        val unit = try {
            prepareAccessUnit(accessUnit, state.config.nalLengthSize)
        } catch (e: IllegalArgumentException) {
            synchronized(monitor) {
                if (!closed && revision == state.revision) invalidateLocked("malformed access unit")
            }
            reportError("Discarded malformed AVC access unit: ${e.message}", e)
            return false
        }
        return acceptPrepared(unit, ptsUs, state.revision)
    }

    override fun prepareAccessUnit(accessUnit: ByteArray, nalLengthSize: Int): H264Config.AccessUnit =
        NativeAvcParser.parse(accessUnit, nalLengthSize)

    override fun enqueuePrepared(unit: H264Config.AccessUnit, ptsUs: Long): Boolean =
        acceptPrepared(unit, ptsUs, null)

    private fun setConfigurationLocked(config: VideoConfig) {
        activePpsId = H264Config.ppsIds(config.pps.first()).first
        configuration = config
        invalidateLocked("configuration changed")
    }

    private fun acceptPrepared(unit: H264Config.AccessUnit, ptsUs: Long, expectedRevision: Long?): Boolean {
        return try {
            synchronized(monitor) {
                val current = configuration ?: return@synchronized false
                if (closed || failedRevision == revision || (expectedRevision != null && revision != expectedRevision) ||
                    unit.nalLengthSize != current.nalLengthSize) return@synchronized false
                // Ordinary slices already carry the validated PPS id. Avoid reparsing the
                // active PPS and walking every parameter set on every frame.
                if (unit.sps.isNotEmpty() || unit.pps.isNotEmpty() || (unit.ppsId != null && unit.ppsId != activePpsId)) {
                    val updated = try {
                        H264Config.mergeParameterSets(current, unit)
                    } catch (e: IllegalArgumentException) {
                        invalidateLocked("invalid parameter sets")
                        throw e
                    }
                    if (!sameConfiguration(current, updated)) setConfigurationLocked(updated)
                }
                // The wire keyframe hint cannot turn a dependent slice into a recovery point.
                if (!unit.hasVcl) return@synchronized true
                if (outputSurface == null) return@synchronized false
                if (waitingForIdr && !unit.isIdr) return@synchronized false
                val targetRevision = revision
                val startedWaitingNs = System.nanoTime()
                var nowNs = startedWaitingNs
                while (!queue.offer(unit.annexB, ptsUs, unit.isIdr, nowNs)) {
                    val remainingNs = MAX_ENQUEUE_WAIT_NS - (nowNs - startedWaitingNs)
                    if (remainingNs <= 0L) {
                        throw InputTimeout(targetRevision)
                    }
                    if (lastBackpressureLogNs == Long.MIN_VALUE || nowNs - lastBackpressureLogNs >= 1_000_000_000L) {
                        lastBackpressureLogNs = nowNs
                        Log.i(TAG, "video input backpressure revision=$revision queued=${queue.size} bytes=${queue.bytes}; preserving reference frames")
                    }
                    // The TCP reader must slow the sender while MediaCodec starts. Dropping
                    // the initial IDR here leaves an otherwise healthy stream black forever.
                    monitor.wait((remainingNs / 1_000_000L).coerceAtLeast(1L))
                    if (closed || revision != targetRevision || failedRevision == revision) return@synchronized false
                    nowNs = System.nanoTime()
                }
                waitingForIdr = false
                monitor.notifyAll()
                true
            }
        } catch (e: InputTimeout) {
            // Error callbacks can close the pipeline; never invoke them under the producer lock.
            failRevision(e.failedRevision, "AVC decoder did not accept queued video within 5 seconds", e)
            false
        } catch (e: InterruptedException) {
            // MirrorReceiver interrupts its producer during close, before joining it.
            Thread.currentThread().interrupt()
            false
        } catch (e: IllegalArgumentException) {
            reportError("Invalid in-band AVC parameter sets: ${e.message}", e)
            false
        }
    }

    override fun attachSurface(surface: Surface?) {
        synchronized(monitor) {
            if (closed) return
            if (outputSurface === surface) return
            outputSurface = surface
            invalidateLocked(if (surface == null) "surface detached" else "surface attached")
        }
    }

    override fun flush() {
        synchronized(monitor) {
            if (!closed) invalidateLocked("transport flush")
        }
    }

    override fun close() {
        synchronized(monitor) {
            if (!closed) {
                closed = true
                outputSurface = null
                configuration = null
                invalidateLocked("closed")
            }
        }
        if (Thread.currentThread() !== worker) {
            try {
                worker.join(5_000)
                check(!worker.isAlive) { "Video decoder worker did not finish within shutdown timeout" }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while closing video decoder", e)
            }
        }
    }

    private fun desiredStateLocked() = DesiredState(checkNotNull(configuration), outputSurface, revision)

    private fun invalidateLocked(reason: String) {
        Log.i(TAG, "video state reset reason=$reason revision=${revision + 1} droppedAccessUnits=${queue.size}")
        queue.clear()
        waitingForIdr = true
        revision++
        monitor.notifyAll()
    }

    private fun isCurrentLocked(value: Long) = !closed && revision == value && failedRevision != value

    private fun isCurrent(value: Long): Boolean = synchronized(monitor) { isCurrentLocked(value) }

    private fun decodeLoop() {
        try {
            while (true) {
                val state = synchronized(monitor) {
                    while (!closed && (configuration == null || outputSurface == null || failedRevision == revision)) {
                        monitor.wait()
                    }
                    if (closed) return
                    desiredStateLocked()
                }
                val surface = checkNotNull(state.surface)
                if (!surface.isValid) {
                    synchronized(monitor) {
                        if (isCurrentLocked(state.revision)) {
                            outputSurface = null
                            invalidateLocked("surface became invalid")
                        }
                    }
                    Log.w(TAG, "Video surface is invalid; waiting for a new surface")
                    continue
                }
                val codec = try {
                    createDecoder(state.config, surface, state.revision) ?: continue
                } catch (e: Exception) {
                    failRevision(state.revision, "Unable to start AVC decoder: ${e.message}", e)
                    continue
                }
                try {
                    synchronized(monitor) { if (isCurrentLocked(state.revision)) error = null }
                    decodeRevision(codec, state.revision)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    failRevision(state.revision, "AVC decoder failed: ${e.message}", e)
                } finally {
                    releaseDecoder(codec)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            reportError("Video worker interrupted", e)
        } finally {
            preparedAvc = null
        }
    }

    private fun decodeRevision(codec: MediaCodec, value: Long) {
        val info = MediaCodec.BufferInfo()
        val output = VideoOutputBatch { index, ptsUs, render ->
            releasePicture(codec, value, index, ptsUs, render)
        }
        while (true) {
            val hasInput = synchronized(monitor) {
                if (!isCurrentLocked(value)) return
                queue.size > 0
            }
            val submitted = hasInput && submitFrame(codec, value, output)
            if (!isCurrent(value)) return
            val timeoutUs = if (hasInput) 0L else output.outputTimeoutUs(System.nanoTime() / 1000)
            val drained = drainOutput(codec, info, value, output, timeoutUs)
            if (submitted || drained || timeoutUs > 0) continue
            synchronized(monitor) {
                if (!isCurrentLocked(value)) return
                // A producer may have arrived while we drained the last asynchronous output.
                if (hasInput) monitor.wait(INPUT_RETRY_MS)
                else if (queue.size == 0) monitor.wait(output.idleWaitMs())
            }
        }
    }

    private fun submitFrame(codec: MediaCodec, value: Long, output: VideoOutputBatch): Boolean {
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val frame = synchronized(monitor) {
            // A replacement IDR may have overtaken an expired chain while acquiring the
            // codec slot. Always take the current head, or release the invalidated codec.
            if (!isCurrentLocked(value)) return false
            queue.removeFirst().also { monitor.notifyAll() }
        }
        val input = checkNotNull(codec.getInputBuffer(index)) { "AVC decoder has no input buffer" }
        input.clear()
        check(input.remaining() >= frame.bytes.size) { "AVC access unit exceeds decoder input capacity" }
        input.put(frame.bytes)
        codec.queueInputBuffer(index, 0, frame.bytes.size, frame.ptsUs,
            if (frame.isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        val nowNs = System.nanoTime()
        output.submitted(nowNs / 1000)
        timing.recordInput((nowNs - frame.enqueuedAtNs) / 1000, frame.queueDepth)
        return true
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo, value: Long,
        output: VideoOutputBatch, timeoutUs: Long): Boolean {
        var progressed = false
        for (attempt in 0 until MAX_OUTPUTS_PER_PASS) {
            if (!isCurrent(value)) break
            val index = codec.dequeueOutputBuffer(info, if (attempt == 0) timeoutUs else 0L)
            when {
                index >= 0 -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 ||
                        (info.size == 0 && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)) {
                        codec.releaseOutputBuffer(index, false)
                    } else {
                        output.receive(index, info.presentationTimeUs, System.nanoTime() / 1000)
                    }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    Log.i(TAG, "video output format revision=$value format=${codec.outputFormat}")
                index == -3 -> Unit // Legacy INFO_OUTPUT_BUFFERS_CHANGED; buffers use indexed APIs.
                else -> break
            }
            progressed = true
        }
        output.finish()
        return progressed
    }

    private fun releasePicture(codec: MediaCodec, value: Long, index: Int, ptsUs: Long, render: Boolean) {
        if (!isCurrent(value)) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        val nowNs = System.nanoTime()
        val nowUs = nowNs / 1000
        timing.recordOutput((nowUs - ptsUs).coerceAtLeast(0), superseded = !render)
        timing.snapshotIfDue(nowUs)?.let { Log.i(TAG, "video_timing revision=$value $it") }
        if (!render) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        val canSchedule = ptsUs > nowUs && ptsUs <= nowUs + MAX_FUTURE_DEADLINE_US &&
            ptsUs in (Long.MIN_VALUE / 1000)..(Long.MAX_VALUE / 1000)
        // Boolean render=true can still use the codec PTS, so explicitly stamp late frames now.
        codec.releaseOutputBuffer(index, if (canSchedule) ptsUs * 1000 else nowNs)
        if (renderedRevision != value) {
            renderedRevision = value
            Log.i(TAG, "first_frame_render_attempted ptsUs=$ptsUs revision=$value")
            onRenderAttempt?.invoke()
        }
    }

    private fun createDecoder(config: VideoConfig, surface: Surface, value: Long): MediaCodec? {
        val prepared = preparedAvc?.takeIf { it.config === config } ?: run {
            val activeSpsId = H264Config.ppsIds(config.pps.first()).second
            PreparedAvc(config, config.sps.map(H264Config::parseSps).first { it.spsId == activeSpsId },
                H264Config.parameterSetsToAnnexB(config.sps), H264Config.parameterSetsToAnnexB(config.pps))
                .also { preparedAvc = it }
        }
        val dimensions = prepared.dimensions
        val probe = decoderFormat(prepared)
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.mapNotNull { info ->
            try {
                if (info.isEncoder) return@mapNotNull null
                val type = info.supportedTypes.firstOrNull { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
                    ?: return@mapNotNull null
                val caps = info.getCapabilitiesForType(type)
                if (!caps.isFormatSupported(probe)) return@mapNotNull null
                Candidate(info.name, isHardware(info), Build.VERSION.SDK_INT >= 30 &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
            } catch (e: RuntimeException) {
                Log.w(TAG, "Skipping decoder with invalid AVC capability metadata", e)
                null
            }
        }.sortedBy { if (it.hardware) 0 else 1 }
        check(candidates.isNotEmpty()) { "No AVC decoder supports ${dimensions.codedWidth}x${dimensions.codedHeight}" }
        var lastFailure: Exception? = null
        for (candidate in candidates) {
            // A device that advertises this optional feature may still reject it for this stream.
            for (lowLatency in if (candidate.lowLatency) listOf(true, false) else listOf(false)) {
                if (!isCurrent(value)) return null
                var codec: MediaCodec? = null
                try {
                    // Fresh CSD buffer positions on retry. Omit optional keys entirely on fallback.
                    val format = decoderFormat(prepared)
                    if (Build.VERSION.SDK_INT >= 30 && lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    codec = MediaCodec.createByCodecName(candidate.name)
                    codec.configure(format, surface, null, 0)
                    codec.start()
                    Log.i(TAG, "decoder configured name=${candidate.name} dimensions=${dimensions.codedWidth}x${dimensions.codedHeight} lowLatency=$lowLatency")
                    return codec
                } catch (e: Exception) {
                    lastFailure = e
                    releaseDecoder(codec)
                    if (lowLatency) Log.w(TAG, "Low-latency mode rejected by ${candidate.name}; retrying normal mode", e)
                }
            }
        }
        throw IllegalStateException("All supported AVC decoders failed to start", lastFailure)
    }

    private fun decoderFormat(prepared: PreparedAvc): MediaFormat {
        val dimensions = prepared.dimensions
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, dimensions.codedWidth, dimensions.codedHeight)
        format.setInteger("crop-left", dimensions.cropLeft)
        format.setInteger("crop-right", dimensions.codedWidth - dimensions.cropRight - 1)
        format.setInteger("crop-top", dimensions.cropTop)
        format.setInteger("crop-bottom", dimensions.codedHeight - dimensions.cropBottom - 1)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, H264Config.MAX_ACCESS_UNIT_BYTES)
        androidProfile(dimensions.profileIdc)?.let { format.setInteger(MediaFormat.KEY_PROFILE, it) }
        format.setByteBuffer("csd-0", ByteBuffer.wrap(prepared.sps))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(prepared.pps))
        return format
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated
        val name = info.name.lowercase(java.util.Locale.ROOT)
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google.") ||
            name.contains(".sw.") || name.contains(".sw.dec"))
    }

    private fun androidProfile(profileIdc: Int): Int? = when (profileIdc) {
        66 -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        77 -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain
        88 -> MediaCodecInfo.CodecProfileLevel.AVCProfileExtended
        100 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        110 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
        122 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422
        244 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444
        else -> null
    }

    private fun failRevision(value: Long, message: String, cause: Throwable) {
        synchronized(monitor) {
            if (closed || revision != value || failedRevision == value) return
            failedRevision = value
            queue.clear()
            waitingForIdr = true
            error = message
            monitor.notifyAll()
        }
        Log.e(TAG, message, cause)
        notifyError(message)
    }

    private fun reportError(message: String, cause: Throwable? = null) {
        synchronized(monitor) { error = message }
        Log.e(TAG, message, cause)
        notifyError(message)
    }

    private fun notifyError(message: String) {
        try { onError?.invoke(message) } catch (e: Exception) { Log.e(TAG, "Video error callback failed", e) }
    }

    private fun releaseDecoder(codec: MediaCodec?) {
        if (codec == null) return
        try { codec.stop() } catch (e: Exception) { Log.w(TAG, "AVC decoder stop failed", e) }
        try { codec.release() } catch (e: Exception) { Log.w(TAG, "AVC decoder release failed", e) }
    }

    private fun sameConfiguration(a: VideoConfig?, b: VideoConfig): Boolean = a != null &&
        a.width == b.width && a.height == b.height && a.nalLengthSize == b.nalLengthSize &&
        a.sps.size == b.sps.size && a.pps.size == b.pps.size &&
        a.sps.indices.all { a.sps[it].contentEquals(b.sps[it]) } &&
        a.pps.indices.all { a.pps[it].contentEquals(b.pps[it]) }

    private companion object {
        const val TAG = "FossMirrorTV-Video"
        const val MAX_ENQUEUE_WAIT_NS = 5_000_000_000L
        const val INPUT_RETRY_MS = 2L
        const val MAX_OUTPUTS_PER_PASS = 32
        const val MAX_FUTURE_DEADLINE_US = 1_000_000L
    }
}

/** Protected by the pipeline monitor. Only an independent, already due IDR can replace a chain. */
internal class VideoInputQueue(
    private val maxFrames: Int = 12,
    private val maxBytes: Int = 16 * 1024 * 1024,
) {
    class Frame(val bytes: ByteArray, val ptsUs: Long, val isIdr: Boolean, val enqueuedAtNs: Long, val queueDepth: Int)

    private val frames = ArrayDeque<Frame>()
    val size: Int get() = frames.size
    var bytes = 0
        private set

    fun offer(data: ByteArray, ptsUs: Long, isIdr: Boolean, nowNs: Long): Boolean {
        if (data.size > maxBytes) return false
        if (isIdr && frames.isNotEmpty() && ptsUs <= nowNs / 1000 && frames.all { it.ptsUs < ptsUs }) clear()
        if (size >= maxFrames || data.size > maxBytes - bytes) return false
        frames.addLast(Frame(data, ptsUs, isIdr, nowNs, size + 1))
        bytes += data.size
        return true
    }

    fun removeFirst(): Frame = frames.removeFirst().also { bytes -= it.bytes.size }

    fun clear() {
        frames.clear()
        bytes = 0
    }
}

/**
 * Worker-owned. Keep at most one overdue decoded picture during a nonblocking drain.
 * Never hold a picture while waiting on MediaCodec, even at the end of a static scene.
 */
internal class VideoOutputBatch(private val release: Release) {
    fun interface Release {
        fun release(index: Int, ptsUs: Long, render: Boolean)
    }

    private var pendingIndex = -1
    private var pendingPtsUs = 0L
    private var outstanding = 0L
    private var lastSubmissionUs = 0L

    fun submitted(nowUs: Long) {
        outstanding++
        lastSubmissionUs = nowUs
    }

    // An active decoder wakes us as soon as a picture is ready. A codec may retain
    // reordered pictures indefinitely, so switch to infrequent polls when input stops.
    fun outputTimeoutUs(nowUs: Long): Long =
        if (outstanding > 0 && nowUs - lastSubmissionUs < 100_000L) 2_000L else 0L

    fun idleWaitMs(): Long = if (outstanding == 0L) 0L else 50L

    fun receive(index: Int, ptsUs: Long, nowUs: Long) {
        if (outstanding > 0) outstanding--
        if (ptsUs > nowUs) {
            finish()
            release.release(index, ptsUs, true)
        } else if (pendingIndex != -1 && pendingPtsUs > ptsUs) {
            release.release(index, ptsUs, false)
        } else {
            if (pendingIndex != -1) release.release(pendingIndex, pendingPtsUs, false)
            pendingIndex = index
            pendingPtsUs = ptsUs
        }
    }

    fun finish() {
        if (pendingIndex != -1) {
            release.release(pendingIndex, pendingPtsUs, true)
            pendingIndex = -1
        }
    }
}
