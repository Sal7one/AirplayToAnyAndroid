package com.sal7one.tvtestproject.receiver.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import com.sal7one.tvtestproject.receiver.AudioSink
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One instance per receiver session. AAC input is one decrypted, headerless
 * access unit per enqueue; PCM is signed interleaved 16-bit little-endian.
 * This matches UxPlay's ct=1 S16LE input; its outgoing RTP L16 path is separate.
 * Actual macOS PCM transport still needs a captured sample before claiming playback.
 * ptsUs is the absolute System.nanoTime()/1000 presentation deadline, not an
 * RTP sample counter or elapsedRealtime timestamp. ALAC uses the native PCM16
 * decoder; AAC uses MediaCodec. No HE-AAC, multichannel,
 * SBR/resilient ELD, or software fallback decoder is implemented here.
 *
 * Only the worker touches MediaCodec/AudioTrack/focus resources. Its output
 * drain runs even without new input, and writes never block that drain.
 */
class AudioPipeline(
    context: Context,
    private val onError: (String) -> Unit = {},
) : AudioSink {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val operationLock = Any()
    private val inbox = AudioWorkerInbox<Command>()
    private val incoming = AudioInputQueue(MAX_QUEUED_FRAMES, MAX_QUEUE_BYTES, QUEUE_DURATION_US)
    private var ingressConfig: AudioConfig? = null
    private val closed: Boolean get() = inbox.closed
    @Volatile private var volume = 1f

    // Everything below belongs to the worker.
    private var config: AudioConfig? = null
    private var decoder: MediaCodec? = null
    private var aacOutputStarted = false
    private var pendingAacCsd = false
    private var alacDecoder: NativeAlacDecoder? = null
    private var decoderName: String? = null
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    private var pcm: AudioPcmQueue? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var appliedVolume = Float.NaN
    private var playing = false
    private var primingPtsUs: Long? = null
    private var writtenFrames = 0L
    private var primeFrames = 0
    private var trackAheadFrames = 0
    private var lastPcmEndUs = Long.MIN_VALUE
    private var lastTrackRecoveryUs = Long.MIN_VALUE
    private var lastHeadProgressUs = 0L
    private var emptyTrackSinceUs: Long? = null
    private val timestamp = AudioTimestamp()
    private var lastTimestampPollUs = Long.MIN_VALUE
    private val playbackClock = AudioPlaybackClock(CLOCK_TOLERANCE_US, MAX_TRACK_BUFFER_US)
    private val silence = ByteBuffer.allocateDirect(4096)
    private var lastDropLogUs = Long.MIN_VALUE
    private var loggedFirstPcm = false
    private var loggedFirstWrite = false
    private var totalPcmWrittenFrames = 0L
    private var totalSilenceWrittenFrames = 0L
    private var totalPlayedFrames = 0L
    private var observedPlayedFrames = 0L
    private var pcmOverflowFrames = 0L
    private var lateTrimmedFrames = 0L
    private var trackResetCount = 0
    private var clockLogsRemaining = 12
    private var lastClockLogUs = Long.MIN_VALUE
    @Volatile internal var diagnostics = AudioPlaybackDiagnostics()
        private set
    private val worker = Thread(::runWorker, "AirPlay-audio").apply {
        isDaemon = true
        start()
    }

    override fun configure(config: AudioConfig): Boolean = synchronized(operationLock) {
        if (closed) return@synchronized false
        val snapshot = try {
            config.copy(audioSpecificConfig = AudioSpecificConfig.resolve(config))
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Rejected audio configuration: ${error.message}")
            return@synchronized false
        }
        disableIngress()
        execute(Command.Configure(snapshot, CompletableFuture()))
    }

    override fun enqueue(frame: ByteArray, ptsUs: Long): Boolean = enqueue(frame, ptsUs, owned = false)

    /** RTP delivers an exclusive decrypted array. The caller must never reuse or mutate it. */
    internal fun enqueueOwned(frame: ByteArray, ptsUs: Long): Boolean = enqueue(frame, ptsUs, owned = true)

    private fun enqueue(frame: ByteArray, ptsUs: Long, owned: Boolean): Boolean {
        val nowUs = nowUs()
        if (frame.size > MAX_ACCESS_UNIT_BYTES ||
            ptsUs < nowUs - MAX_LATE_US || ptsUs > nowUs + MAX_FUTURE_US
        ) return false
        val accepted = synchronized(stateLock) {
            val current = ingressConfig ?: return false
            !closed && incoming.offer(current, frame, ptsUs, owned)
        }
        if (accepted) inbox.wake()
        return accepted
    }

    override fun setVolume(decibels: Float) {
        try {
            volume = AirPlayAudioVolume.linear(decibels)
            inbox.wake()
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Rejected NaN audio volume")
        }
    }

    override fun flush() = synchronized(operationLock) {
        if (!closed) {
            disableIngress()
            execute(Command.Flush(CompletableFuture()))
        }
        Unit
    }

    override fun close() = synchronized(operationLock) {
        inbox.close()?.result?.complete(false)
        disableIngress()
        if (worker !== Thread.currentThread()) {
            try { worker.join(OPERATION_TIMEOUT_MS) } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Audio shutdown interrupted", error)
            }
            check(!worker.isAlive) { "Audio worker did not terminate within close timeout" }
        }
        Unit
    }

    private fun execute(command: Command): Boolean {
        if (!inbox.submit(command)) return false
        return try {
            command.result.get(OPERATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            inbox.cancel(command)
            synchronized(stateLock) {
                command.result.cancel(false)
                incoming.clear()
                ingressConfig = null
            }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            reportError("Audio ${command.javaClass.simpleName} did not complete", error)
            false
        }
    }

    private fun runWorker() {
        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (error: RuntimeException) {
                Log.w(TAG, "Audio priority unavailable, using default scheduling", error)
            }
            while (!closed) {
                val queue = pcm
                val active = hasFocus && queue != null && (playing || writtenFrames > 0 ||
                    queue.first != null || queue.needsDrain(nowUs() - MAX_LATE_US) ||
                    synchronized(stateLock) { incoming.peekFirst() != null })
                val command = inbox.await(active)
                if (command != null) {
                    try {
                        when (command) {
                            is Command.Configure -> {
                                releaseResources()
                                if (!closed && !command.result.isCancelled) {
                                    configureResources(command.config)
                                    if (!publishConfiguration(command.result)) releaseResources()
                                } else command.result.complete(false)
                            }
                            is Command.Flush -> {
                                flushResources()
                                publishConfiguration(command.result)
                            }
                        }
                    } catch (error: Exception) {
                        reportError("Audio ${command.javaClass.simpleName} failed", error)
                        releaseResources()
                        command.result.complete(false)
                    }
                }
                inbox.takeFocus()?.let(::handleFocus)
                if (config == null || !hasFocus || closed) continue
                try {
                    drainDecoder()
                    if (!pendingAacCsd || resubmitAacCsd()) feedInput()
                } catch (error: Exception) {
                    reportError("Audio decoder failed (${decoderName ?: "PCM"})", error)
                    releaseResources()
                    continue
                }
                try {
                    applyVolume()
                    writePcm()
                } catch (error: Exception) {
                    reportError("AudioTrack playback failed", error)
                    releaseResources()
                } finally {
                    publishDiagnostics()
                }
            }
        } catch (error: Exception) {
            reportError("Audio worker failed", error)
        } finally {
            inbox.close()?.result?.complete(false)
            releaseResources()
        }
    }

    private fun publishConfiguration(result: CompletableFuture<Boolean>): Boolean = synchronized(stateLock) {
        if (closed || result.isCancelled || config == null || !hasFocus) {
            result.complete(false)
            false
        } else {
            ingressConfig = config
            if (result.complete(true)) true else {
                ingressConfig = null
                false
            }
        }
    }

    private fun configureResources(current: AudioConfig) {
        require(current.samplesPerFrame * 1_000_000L / current.sampleRate <= QUEUE_DURATION_US) {
            "Negotiated audio packet exceeds queue latency budget"
        }
        config = current
        pcm = AudioPcmQueue(current.sampleRate, current.channels, QUEUE_DURATION_US, MAX_QUEUED_FRAMES)
        totalPcmWrittenFrames = 0
        totalSilenceWrittenFrames = 0
        totalPlayedFrames = 0
        pcmOverflowFrames = 0
        lateTrimmedFrames = 0
        trackResetCount = 0
        when (current.codec) {
            AudioCodec.PCM -> Unit
            AudioCodec.ALAC -> {
                alacDecoder = try {
                    NativeAlacDecoder(current.sampleRate, current.channels, current.samplesPerFrame)
                } catch (error: LinkageError) {
                    throw IllegalStateException("Native ALAC decoder unavailable", error)
                }
                decoderName = "Apple ALAC PCM16"
            }
            AudioCodec.AAC_LC, AudioCodec.AAC_ELD -> decoder = createDecoder(current)
        }
        requestFocus()
        track = createTrack(current)
        applyVolume()
        // Exercise the initialized output state before accepting the format.
        track!!.play()
        track!!.pause()
        track!!.flush()
        resetPlaybackClock()
        publishDiagnostics()
        Log.i(TAG, "Configured ${current.codec} ${current.sampleRate}Hz ${current.channels}ch " +
            "${current.samplesPerFrame} samples/frame decoder=${decoderName ?: "PCM passthrough"}")
    }

    private fun createDecoder(current: AudioConfig): MediaCodec {
        val profile = aacProfile(current.codec)
        val format = aacFormat(current)
        for (entry in aacDecoders.decoders) {
            val info = entry.info
            var candidate: MediaCodec? = null
            try {
                if (!supportsDecoder(entry.capabilities, current, format)) continue
                candidate = MediaCodec.createByCodecName(info.name)
                candidate.configure(format, null, null, 0)
                candidate.start()
                decoderName = info.name
                Log.i(TAG, "Started AAC decoder ${info.name}, profile=$profile format=$format")
                return candidate
            } catch (error: Exception) {
                Log.w(TAG, "Decoder ${info.name} rejected profile=$profile " +
                    "${current.sampleRate}Hz/${current.channels}ch", error)
                try { candidate?.release() } catch (releaseError: Exception) {
                    Log.w(TAG, "Failed to release rejected decoder ${info.name}", releaseError)
                }
            }
        }
        throw IllegalArgumentException("No usable platform decoder for ${current.codec} " +
            "${current.sampleRate}Hz/${current.channels}ch")
    }

    private fun createTrack(current: AudioConfig): AudioTrack {
        val channelMask = if (current.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frameBytes = current.channels * 2
        val minimum = AudioTrack.getMinBufferSize(current.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        require(minimum > 0) { "AudioTrack does not support negotiated PCM output" }
        require(minimum.toLong() * 1_000_000 / frameBytes / current.sampleRate <= MAX_TRACK_BUFFER_US) {
            "AudioTrack minimum buffer exceeds latency budget"
        }
        val targetFrames = (current.sampleRate * TRACK_AHEAD_US / 1_000_000).toInt().coerceAtLeast(1)
        fun buildTrack(mode: Int) = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(current.sampleRate)
                .setChannelMask(channelMask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(mode)
            .setBufferSizeInBytes(max(minimum, targetFrames * frameBytes))
            .build()
        val output = try {
            buildTrack(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        } catch (error: UnsupportedOperationException) {
            Log.w(TAG, "Low-latency AudioTrack unavailable, trying default output", error)
            buildTrack(AudioTrack.PERFORMANCE_MODE_NONE)
        }
        try {
            check(output.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack is uninitialized" }
            // Some TV drivers expose a fixed-size output or start threshold. The
            // worker primes against actual hardware settings in either case.
            try {
                if (output.setBufferSizeInFrames(targetFrames) <= 0) Log.w(TAG, "AudioTrack buffer is fixed")
            } catch (error: RuntimeException) {
                Log.w(TAG, "Cannot tune AudioTrack buffer", error)
            }
            val actualFrames = output.bufferSizeInFrames
            check(actualFrames > 0 && actualFrames * 1_000_000L / current.sampleRate <= MAX_TRACK_BUFFER_US) {
                "AudioTrack output buffer outside latency budget"
            }
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    output.setStartThresholdInFrames(min(actualFrames, current.sampleRate / 100))
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Using default AudioTrack start threshold", error)
                }
            }
            Log.i(TAG, "AudioTrack PCM16 ${current.sampleRate}Hz ${current.channels}ch bufferFrames=$actualFrames")
            return output
        } catch (error: Exception) {
            output.release()
            throw error
        }
    }

    private fun requestFocus() {
        val generation = inbox.resetFocus()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes())
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change -> inbox.offerFocus(generation, change) }, mainHandler)
            .build()
        focusRequest = request
        check(audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Audio focus denied; receiver must be foreground/eligible for media playback"
        }
        hasFocus = true
    }

    private fun handleFocus(change: Int) {
        try {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (config != null && track != null) {
                        // If loss and gain coalesced, the worker has not flushed yet.
                        if (hasFocus) flushResources()
                        hasFocus = true
                        synchronized(stateLock) { if (!closed) ingressConfig = config }
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    hasFocus = false
                    flushResources()
                    Log.i(TAG, "Audio paused after transient focus loss")
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    Log.i(TAG, "Audio stopped after permanent focus loss")
                    releaseResources()
                    reportError("Audio focus permanently lost; disconnecting receiver session")
                }
            }
        } catch (error: Exception) {
            reportError("Audio focus transition failed", error)
            releaseResources()
        }
    }

    private fun feedInput() {
        val current = config ?: return
        val queue = pcm ?: return
        repeat(4) {
            val input = synchronized(stateLock) { incoming.peekFirst() } ?: return
            val nowUs = nowUs()
            if (input.ptsUs + input.durationUs < nowUs - MAX_LATE_US) {
                removeInput()
                noteDrop("late input")
                return@repeat
            }
            if (input.ptsUs > nowUs + QUEUE_DURATION_US) return
            val samples = input.samples
            // A decoder may silently discard damaged packets. Retire stale
            // reservations on resumed input, preserving normal tail residency
            // in diagnostics during a pause.
            if (decoder != null) lateTrimmedFrames += queue.expirePendingBefore(nowUs - MAX_LATE_US)
            // Reserve decoded capacity before submitting input, not after output arrives.
            if (!queue.canReserve(samples)) return
            val codec = decoder
            if (current.codec == AudioCodec.ALAC) {
                val output = queue.writableOutput(samples, direct = false)
                removeInput()
                val bytes = try {
                    checkNotNull(alacDecoder).decodeInto(input.bytes, output.array())
                } catch (_: IllegalArgumentException) {
                    // The native decoder resets its state on a malformed packet.
                    noteDrop("invalid ALAC packet")
                    return@repeat
                }
                output.limit(bytes)
                addPcm(output, input.ptsUs)
            } else if (codec == null) {
                removeInput()
                addPcm(ByteBuffer.wrap(input.bytes), input.ptsUs)
            } else {
                val index = codec.dequeueInputBuffer(0)
                if (index < 0) return
                val buffer = checkNotNull(codec.getInputBuffer(index)) { "Decoder returned null input buffer" }
                check(buffer.capacity() >= input.bytes.size) { "AAC access unit exceeds decoder input capacity" }
                buffer.clear()
                buffer.put(input.bytes)
                queue.reserve(samples, input.ptsUs)
                codec.queueInputBuffer(index, 0, input.bytes.size, input.ptsUs, 0)
                removeInput()
            }
        }
    }

    private fun drainDecoder() {
        val codec = decoder ?: return
        repeat(8) {
            when (val index = codec.dequeueOutputBuffer(bufferInfo, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    validateOutputFormat(codec.outputFormat)
                    aacOutputStarted = true
                }
                else -> if (index >= 0) {
                    try {
                        aacOutputStarted = true
                        if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buffer = checkNotNull(codec.getOutputBuffer(index)) { "Decoder returned null PCM buffer" }
                            check(bufferInfo.offset >= 0 && bufferInfo.size <= MAX_ACCESS_UNIT_BYTES &&
                                bufferInfo.offset.toLong() + bufferInfo.size <= buffer.capacity()
                            ) { "Invalid decoded PCM buffer range" }
                            buffer.limit(bufferInfo.offset + bufferInfo.size)
                            buffer.position(bufferInfo.offset)
                            addPcm(buffer, bufferInfo.presentationTimeUs)
                        }
                        check(bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
                            "Unexpected AAC decoder end of stream"
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun validateOutputFormat(format: MediaFormat) {
        Log.i(TAG, "AAC decoder output format=$format decoder=$decoderName")
        val current = checkNotNull(config)
        check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == current.sampleRate &&
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == current.channels
        ) { "Decoder changed negotiated sample rate/channel count" }
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else AudioFormat.ENCODING_PCM_16BIT
        check(encoding == AudioFormat.ENCODING_PCM_16BIT) { "Decoder did not produce PCM16" }
    }

    private fun addPcm(buffer: ByteBuffer, ptsUs: Long) {
        val current = checkNotNull(config)
        val queue = checkNotNull(pcm)
        check(buffer.remaining() % (current.channels * 2) == 0) { "Decoded PCM is not sample-frame aligned" }
        val samples = buffer.remaining() / (current.channels * 2)
        if (decoder != null) queue.decoded(samples, ptsUs)
        if (buffer.hasRemaining() && !loggedFirstPcm) {
            val sample = buffer.duplicate()
            var nonzero = 0
            while (sample.hasRemaining()) if (sample.get().toInt() != 0) nonzero++
            Log.i(TAG, "first_audio_pcm_decoded codec=${current.codec} bytes=${buffer.remaining()} nonzeroBytes=$nonzero")
            loggedFirstPcm = true
        }
        if (!buffer.hasRemaining()) return
        val nowUs = nowUs()
        if (ptsUs < nowUs - MAX_LATE_US || ptsUs > nowUs + MAX_FUTURE_US) {
            noteDrop("out-of-window PCM")
            return
        }
        // A malformed/unexpected decoder output must not evict earlier audible PCM.
        // MediaCodec owns its output until releaseOutputBuffer. Copy only
        // admitted samples. ALAC and PCM already use worker-owned storage.
        val accepted = if (decoder != null) queue.copyOutput(buffer, ptsUs) else queue.offer(buffer, ptsUs)
        if (!accepted) {
            pcmOverflowFrames += samples
            noteDrop("decoded PCM exceeds reserved capacity")
        }
    }

    private fun writePcm() {
        val output = track ?: return
        val current = config ?: return
        val queue = pcm ?: return
        if (!playing && writtenFrames == 0L && queue.first == null) return
        val frameBytes = current.channels * 2
        val nowUs = nowUs()
        val playedFrames = if (playing) playbackHead(output, nowUs) else 0L
        val queuedFrames = writtenFrames - playedFrames
        if (queuedFrames == 0L) lastHeadProgressUs = nowUs
        if (playing && queuedFrames == 0L && emptyTrackSinceUs == null) emptyTrackSinceUs = nowUs
        if (playing && queuedFrames == 0L && AudioPlaybackTiming.shouldReprime(emptyTrackSinceUs, nowUs, MAX_GAP_FILL_US)) {
            // A frame/time correlation cannot be extrapolated through an underrun.
            Log.i(TAG, "AudioTrack sustained underrun; re-priming after ${nowUs - checkNotNull(emptyTrackSinceUs)} us")
            output.pause()
            output.flush()
            resetPlaybackClock()
            trackResetCount++
            return
        }
        if (playing && queuedFrames > 0 && nowUs - lastHeadProgressUs > MAX_TRACK_BUFFER_US) {
            output.pause()
            output.flush()
            resetPlaybackClock()
            trackResetCount++
            noteDrop("stalled playback clock; track buffer reset")
            return
        }
        if (primeFrames == 0) {
            // The effective buffer and start threshold can differ from the requested values.
            // Legacy tracks need a full buffer. Newer tracks can play short bursts at deadline.
            val size = output.bufferSizeInFrames
            check(size > 0) { "Invalid AudioTrack buffer size" }
            val threshold = if (Build.VERSION.SDK_INT >= 31) {
                try { output.startThresholdInFrames } catch (_: RuntimeException) { size }
            } else size
            primeFrames = if (threshold in 1..size) threshold else size
            val target = (current.sampleRate * TRACK_AHEAD_US / 1_000_000).toInt()
            trackAheadFrames = target.coerceIn(primeFrames, size)
        }
        var roomFrames = (trackAheadFrames - queuedFrames).toInt().coerceAtLeast(0)
        startPrimedTrack(output, nowUs)
        // Correct a late prefix and refill in the same turn. Sleeping between
        // trimmed packets starves the track and moves its hardware clock later.
        for (attempt in 0 until MAX_QUEUED_FRAMES) {
            if (roomFrames == 0) return
            val first = queue.first ?: break
            val firstPtsUs = queue.presentationTimeUs(first)
            val expectedUs = if (!playing) {
                (primingPtsUs ?: max(nowUs, firstPtsUs)) + writtenFrames * 1_000_000 / current.sampleRate
            } else nextPlaybackUs(output, current.sampleRate, nowUs, writtenFrames == playedFrames)
            if (clockLogsRemaining > 0 && (lastClockLogUs == Long.MIN_VALUE || nowUs - lastClockLogUs >= 200_000)) {
                clockLogsRemaining--
                lastClockLogUs = nowUs
                Log.i(TAG, "audio_playout codec=${current.codec} playing=$playing nextInUs=${firstPtsUs - nowUs} " +
                    "appendInUs=${expectedUs - nowUs} queued=$queuedFrames written=$writtenFrames played=$playedFrames " +
                    "pendingDecoder=${queue.pendingFrames} timestampFrame=${timestamp.framePosition} timestampAgeUs=${nowUs - timestamp.nanoTime / 1000}")
            }
            val trimmed = queue.trimBefore(expectedUs, CLOCK_TOLERANCE_US)
            if (trimmed > 0) {
                lateTrimmedFrames += trimmed
                noteDrop("late PCM trimmed to playback clock latenessUs=${expectedUs - firstPtsUs} written=$writtenFrames played=$playedFrames")
            }
            val next = queue.first ?: break
            val ptsUs = queue.presentationTimeUs(next)
            if (AudioPlaybackTiming.shouldWait(ptsUs, nowUs, expectedUs, MAX_GAP_FILL_US)) break
            val gap = AudioPlaybackTiming.gapFrames(ptsUs, expectedUs, lastPcmEndUs, current.sampleRate,
                current.samplesPerFrame, CLOCK_TOLERANCE_US)
            if (gap > 0) {
                if (writtenFrames == 0L) return
                val frames = minOf(gap, roomFrames, silence.capacity() / frameBytes)
                val count = writeSilence(output, frames, frameBytes)
                roomFrames -= count
                startPrimedTrack(output, nowUs)
                if (count < frames) return
                continue
            }
            val bytes = min(next.buffer.remaining(), roomFrames * frameBytes)
            // AudioTrack advances the supplied buffer by the successful byte count.
            val count = writeTrack(output, next.buffer, bytes, frameBytes)
            totalPcmWrittenFrames += count / frameBytes
            queue.consumeWritten(count)
            if (count > 0) {
                if (primingPtsUs == null) primingPtsUs = ptsUs
                lastPcmEndUs = ptsUs + count / frameBytes * 1_000_000L / current.sampleRate
            }
            startPrimedTrack(output, nowUs)
            roomFrames -= count / frameBytes
            if (count < bytes) return
        }
        // A short sound (or one followed by a discontinuity) may never receive another
        // packet. After a grace period, pad just enough to let the hardware play it.
        // A drained track can require the same threshold again without leaving PLAYING.
        val startUs = when {
            !playing -> primingPtsUs ?: return
            emptyTrackSinceUs != null -> lastHeadProgressUs
            else -> return
        }
        val padding = AudioPlaybackTiming.startPadding(writtenFrames - playedFrames, primeFrames, startUs, nowUs,
            CLOCK_TOLERANCE_US)
        if (padding > 0) {
            writeSilence(output, min(padding, silence.capacity() / frameBytes), frameBytes)
            startPrimedTrack(output, nowUs)
        }
    }

    private fun writeSilence(output: AudioTrack, frames: Int, frameBytes: Int): Int {
        silence.clear()
        val count = writeTrack(output, silence, frames * frameBytes, frameBytes) / frameBytes
        totalSilenceWrittenFrames += count
        return count
    }

    private fun startPrimedTrack(output: AudioTrack, nowUs: Long) {
        val firstPtsUs = primingPtsUs ?: return
        if (!playing && AudioPlaybackTiming.canStart(writtenFrames, primeFrames, firstPtsUs, nowUs,
                CLOCK_TOLERANCE_US)) {
            output.play()
            playing = true
            lastHeadProgressUs = nowUs
        }
    }

    private fun writeTrack(output: AudioTrack, buffer: ByteBuffer, bytes: Int, frameBytes: Int): Int {
        val count = output.write(buffer, bytes, AudioTrack.WRITE_NON_BLOCKING)
        if (count == AudioTrack.ERROR_DEAD_OBJECT) {
            // The route disappeared. Keep the current packet and decoder alive, but
            // propagate repeated failures instead of continually opening new tracks.
            val now = nowUs()
            check(lastTrackRecoveryUs == Long.MIN_VALUE || now - lastTrackRecoveryUs >= TRACK_RECOVERY_INTERVAL_US) {
                "Replacement AudioTrack also became unavailable"
            }
            lastTrackRecoveryUs = now
            output.release()
            track = null
            resetPlaybackClock()
            track = createTrack(checkNotNull(config))
            appliedVolume = Float.NaN
            applyVolume()
            trackResetCount++
            Log.w(TAG, "Recreated unavailable AudioTrack")
            return 0
        }
        check(count in 0..bytes) { "AudioTrack write error $count" }
        check(count % frameBytes == 0) { "AudioTrack wrote a partial PCM sample frame" }
        writtenFrames += count / frameBytes
        // A paused track can accept less than the reported size after a route change.
        // A short transfer is the platform's indication that priming has reached capacity.
        if (!playing && count < bytes && writtenFrames > 0 && writtenFrames < primeFrames) {
            primeFrames = writtenFrames.toInt()
        }
        if (count > 0 && !loggedFirstWrite) {
            loggedFirstWrite = true
            Log.i(TAG, "first_audio_track_write codec=${config?.codec} frames=${count / frameBytes} volume=$volume")
        }
        return count
    }

    private fun playbackHead(output: AudioTrack, nowUs: Long): Long {
        val head = AudioPlaybackTiming.framePosition(output.playbackHeadPosition.toLong(), writtenFrames)
        val played = max(observedPlayedFrames, head)
        if (played > observedPlayedFrames) {
            lastHeadProgressUs = nowUs
            emptyTrackSinceUs = null
        }
        totalPlayedFrames += played - observedPlayedFrames
        observedPlayedFrames = played
        return played
    }

    private fun nextPlaybackUs(output: AudioTrack, sampleRate: Int, nowUs: Long, empty: Boolean): Long {
        if (lastTimestampPollUs == Long.MIN_VALUE || nowUs - lastTimestampPollUs >= playbackClock.pollIntervalUs) {
            lastTimestampPollUs = nowUs
            val frame = if (output.getTimestamp(timestamp)) {
                AudioPlaybackTiming.framePosition(timestamp.framePosition, writtenFrames)
            } else -1L
            playbackClock.observe(frame, timestamp.nanoTime / 1000, writtenFrames, sampleRate, nowUs)
        }
        val fallbackUs = checkNotNull(primingPtsUs) + writtenFrames * 1_000_000 / sampleRate
        return playbackClock.nextPlaybackUs(writtenFrames, sampleRate, fallbackUs, nowUs, empty)
    }

    private fun applyVolume() {
        val requested = volume
        if (requested == appliedVolume) return
        val output = track ?: return
        check(output.setVolume(requested) == AudioTrack.SUCCESS) { "Cannot apply AudioTrack volume" }
        appliedVolume = requested
    }

    private fun flushResources() {
        disableIngress()
        pcm?.clear()
        track?.pause()
        track?.flush()
        decoder?.let {
            it.flush()
            // MediaCodec can discard csd-0 on a flush before output or a format change.
            pendingAacCsd = !aacOutputStarted
        }
        alacDecoder?.flush()
        resetPlaybackClock()
        publishDiagnostics()
    }

    private fun resubmitAacCsd(): Boolean {
        val codec = checkNotNull(decoder)
        val csd = checkNotNull(config?.audioSpecificConfig)
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(csd)
        codec.queueInputBuffer(index, 0, csd.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        pendingAacCsd = false
        return true
    }

    private fun releaseResources() {
        disableIngress()
        pcm = null
        val oldDecoder = decoder
        decoder = null
        aacOutputStarted = false
        pendingAacCsd = false
        decoderName = null
        val oldAlac = alacDecoder
        alacDecoder = null
        try { oldAlac?.close() } catch (error: Exception) { Log.w(TAG, "ALAC decoder release failed", error) }
        try { oldDecoder?.stop() } catch (error: Exception) { Log.w(TAG, "AAC decoder stop failed", error) }
        try { oldDecoder?.release() } catch (error: Exception) { Log.w(TAG, "AAC decoder release failed", error) }
        val oldTrack = track
        track = null
        try { oldTrack?.pause() } catch (error: Exception) { Log.w(TAG, "AudioTrack pause failed", error) }
        try { oldTrack?.flush() } catch (error: Exception) { Log.w(TAG, "AudioTrack flush failed", error) }
        try { oldTrack?.release() } catch (error: Exception) { Log.w(TAG, "AudioTrack release failed", error) }
        val oldFocus = focusRequest
        focusRequest = null
        inbox.resetFocus()
        if (oldFocus != null) {
            try { audioManager.abandonAudioFocusRequest(oldFocus) } catch (error: Exception) {
                Log.w(TAG, "Audio focus cleanup failed", error)
            }
        }
        hasFocus = false
        config = null
        appliedVolume = Float.NaN
        resetPlaybackClock()
        publishDiagnostics()
    }

    private fun resetPlaybackClock() {
        loggedFirstPcm = false
        loggedFirstWrite = false
        playing = false
        primingPtsUs = null
        writtenFrames = 0
        observedPlayedFrames = 0
        primeFrames = 0
        trackAheadFrames = 0
        lastPcmEndUs = Long.MIN_VALUE
        lastHeadProgressUs = nowUs()
        emptyTrackSinceUs = null
        playbackClock.reset()
        lastTimestampPollUs = Long.MIN_VALUE
    }

    private fun publishDiagnostics() {
        val queue = pcm
        val queued = queue?.queuedFrames ?: 0
        val pending = queue?.pendingFrames ?: 0
        val capacity = queue?.capacityFrames ?: 0
        val previous = diagnostics
        if (previous.totalPcmWrittenFrames == totalPcmWrittenFrames && previous.totalPlayedFrames == totalPlayedFrames &&
            previous.queuedPcmFrames == queued && previous.pendingDecoderFrames == pending &&
            previous.pcmCapacityFrames == capacity && previous.pcmOverflowFrames == pcmOverflowFrames &&
            previous.lateTrimmedFrames == lateTrimmedFrames && previous.trackResetCount == trackResetCount &&
            previous.totalSilenceWrittenFrames == totalSilenceWrittenFrames
        ) return
        diagnostics = AudioPlaybackDiagnostics(totalPcmWrittenFrames, totalPlayedFrames, queued, pending, capacity,
            pcmOverflowFrames, lateTrimmedFrames, trackResetCount, totalSilenceWrittenFrames)
    }

    private fun disableIngress() = synchronized(stateLock) {
        ingressConfig = null
        incoming.clear()
    }

    private fun removeInput() = synchronized(stateLock) { incoming.pollFirst() }

    private fun noteDrop(reason: String) {
        val now = nowUs()
        if (lastDropLogUs == Long.MIN_VALUE || now - lastDropLogUs >= 1_000_000) {
            Log.w(TAG, "Audio scheduling drop: $reason")
            lastDropLogUs = now
        }
    }

    private fun reportError(message: String, error: Exception? = null) {
        Log.e(TAG, message, error)
        mainHandler.post {
            try { onError(message) } catch (callbackError: Exception) {
                Log.w(TAG, "Audio error callback failed", callbackError)
            }
        }
    }

    private fun audioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()

    private fun nowUs(): Long = System.nanoTime() / 1000

    private sealed class Command(val result: CompletableFuture<Boolean>) {
        class Configure(val config: AudioConfig, result: CompletableFuture<Boolean>) : Command(result)
        class Flush(result: CompletableFuture<Boolean>) : Command(result)
    }

    companion object {
        // Platform codec metadata is process-wide; negotiated formats and codec instances are not.
        private val aacDecoders = AudioDecoderInventory(
            enumerate = { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() },
            inspect = { info ->
                if (!info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, true) }) {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_AAC)
                } else null
            },
        )

        /** Match the capability-gated 44.1kHz stereo tuples in /info. */
        @JvmStatic
        fun supportedAirPlayAudioFormats(): Long {
            val pcm = if (isSupported(AudioConfig(AudioCodec.PCM, 44_100, 2, 352)))
                AudioSpecificConfig.AIRPLAY_PCM_44100_STEREO_MASK else 0L
            val eld = if (isSupported(AudioConfig(AudioCodec.AAC_ELD, 44_100, 2, 480)))
                AudioSpecificConfig.AIRPLAY_ELD_44100_STEREO_MASK else 0L
            val alac = if (isSupported(AudioConfig(AudioCodec.ALAC, 44_100, 2, 352)))
                AudioSpecificConfig.AIRPLAY_ALAC_44100_STEREO_MASK else 0L
            return pcm or eld or alac
        }

        /**
         * Capability query for /info and negotiation. Does not start platform
         * codecs/tracks or acquire focus; ALAC checks bounded native initialization.
         * configure() is still the
         * authoritative startup check and must succeed before SETUP sends 200.
         */
        @JvmStatic
        fun isSupported(config: AudioConfig): Boolean {
            return try {
                val current = config.copy(audioSpecificConfig = AudioSpecificConfig.resolve(config))
                if (current.samplesPerFrame * 1_000_000L / current.sampleRate > QUEUE_DURATION_US) return false
                val mask = if (current.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minimum = AudioTrack.getMinBufferSize(current.sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (minimum <= 0 || minimum.toLong() * 1_000_000 / (current.channels * 2) /
                    current.sampleRate > MAX_TRACK_BUFFER_US
                ) return false
                if (current.codec == AudioCodec.PCM) return true
                if (current.codec == AudioCodec.ALAC) {
                    return try {
                        NativeAlacDecoder(current.sampleRate, current.channels, current.samplesPerFrame).use { }
                        true
                    } catch (error: LinkageError) {
                        Log.w(TAG, "Native ALAC decoder unavailable", error)
                        false
                    }
                }
                val format = aacFormat(current)
                aacDecoders.decoders.any { entry ->
                    try {
                        supportsDecoder(entry.capabilities, current, format)
                    } catch (error: Exception) {
                        Log.w(TAG, "Cannot inspect decoder ${entry.info.name}", error)
                        false
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Audio capability query rejected ${config.codec} " +
                    "${config.sampleRate}Hz/${config.channels}ch: ${error.javaClass.simpleName}")
                false
            }
        }

        private fun supportsDecoder(
            caps: MediaCodecInfo.CodecCapabilities?,
            current: AudioConfig,
            format: MediaFormat,
        ): Boolean {
            val audio = caps?.audioCapabilities ?: return false
            return caps.profileLevels.any { it.profile == aacProfile(current.codec) } &&
                audio.isSampleRateSupported(current.sampleRate) &&
                audio.maxInputChannelCount >= current.channels && caps.isFormatSupported(format)
        }

        private fun aacProfile(codec: AudioCodec): Int = when (codec) {
            AudioCodec.AAC_LC -> MediaCodecInfo.CodecProfileLevel.AACObjectLC
            AudioCodec.AAC_ELD -> MediaCodecInfo.CodecProfileLevel.AACObjectELD
            AudioCodec.PCM, AudioCodec.ALAC -> error("${codec} must bypass AAC MediaCodec")
        }

        private fun aacFormat(current: AudioConfig): MediaFormat =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, current.sampleRate, current.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, aacProfile(current.codec))
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_ACCESS_UNIT_BYTES)
                setByteBuffer("csd-0", ByteBuffer.wrap(current.audioSpecificConfig!!))
            }

        private const val TAG = "AirPlayAudio"
        private const val OPERATION_TIMEOUT_MS = 5_000L
        private const val MAX_ACCESS_UNIT_BYTES = 65_536
        private const val MAX_QUEUED_FRAMES = 32
        private const val MAX_QUEUE_BYTES = 256 * 1024
        private const val QUEUE_DURATION_US = 160_000L
        private const val TRACK_AHEAD_US = 40_000L
        private const val TRACK_RECOVERY_INTERVAL_US = 5_000_000L
        private const val MAX_TRACK_BUFFER_US = 250_000L
        private const val CLOCK_TOLERANCE_US = 15_000L
        private const val MAX_LATE_US = 120_000L
        private const val MAX_FUTURE_US = 1_000_000L
        private const val MAX_GAP_FILL_US = 80_000L
    }
}

/** Successful discovery is shared; lazy initialization retries exceptions instead of caching failure. */
internal class AudioDecoderInventory<I, C : Any>(
    enumerate: () -> List<I>,
    inspect: (I) -> C?,
) {
    val decoders: List<Decoder<I, C>> by lazy {
        enumerate().map { info -> Decoder(info) { inspect(info) } }
    }

    class Decoder<I, C : Any>(val info: I, inspect: () -> C?) {
        val capabilities: C? by lazy(inspect)
    }
}

internal object AudioPlaybackTiming {
    // Both AudioTrack counters wrap at 2^32. The queue can never span a wrap, so
    // the latest position no later than writtenFrames is unambiguous. A stale
    // backward reading must not be mistaken for an entire extra cycle.
    fun framePosition(position: Long, writtenFrames: Long): Long =
        writtenFrames - ((writtenFrames - position) and 0xffff_ffffL)

    fun startPadding(writtenFrames: Long, primeFrames: Int, firstPtsUs: Long, nowUs: Long, graceUs: Long): Int =
        if (writtenFrames in 1L until primeFrames.toLong() && nowUs - firstPtsUs >= graceUs)
            primeFrames - writtenFrames.toInt() else 0

    fun gapFrames(ptsUs: Long, expectedUs: Long, lastPcmEndUs: Long, sampleRate: Int,
                  samplesPerPacket: Int, toleranceUs: Long): Int {
        val aheadUs = ptsUs - expectedUs
        if (aheadUs <= 0) return 0
        // A missing ALAC or ELD packet is shorter than the clock jitter tolerance.
        // Only fill small offsets when a whole packet is absent from the source timeline.
        val missing = lastPcmEndUs != Long.MIN_VALUE &&
            ptsUs - lastPcmEndUs >= samplesPerPacket * 1_000_000L / sampleRate - 1
        if (!missing && aheadUs <= toleranceUs) return 0
        return ((aheadUs * sampleRate + 500_000) / 1_000_000).toInt()
    }

    fun shouldReprime(emptySinceUs: Long?, nowUs: Long, gapToleranceUs: Long): Boolean =
        emptySinceUs != null && nowUs - emptySinceUs >= gapToleranceUs

    fun canStart(writtenFrames: Long, primeFrames: Int, firstPtsUs: Long, nowUs: Long, toleranceUs: Long): Boolean =
        writtenFrames >= primeFrames && nowUs >= firstPtsUs - toleranceUs

    fun shouldWait(ptsUs: Long, nowUs: Long, nextPlaybackUs: Long, writeAheadUs: Long): Boolean =
        ptsUs > max(nowUs, nextPlaybackUs) + writeAheadUs

    fun lateFrames(latenessUs: Long, sampleRate: Int, remainingFrames: Int): Int {
        require(latenessUs >= 0 && sampleRate in 7_350..96_000 && remainingFrames >= 0)
        val remainingUs = remainingFrames * 1_000_000L / sampleRate
        if (latenessUs >= remainingUs) return remainingFrames
        return min(remainingFrames, ((latenessUs * sampleRate + 999_999) / 1_000_000).toInt())
    }
}

/** Worker-owned PCM plus the capacity promised to not-yet-drained decoder output. */
internal class AudioPcmQueue(private val sampleRate: Int, channels: Int, budgetUs: Long, private val maxBuffers: Int) {
    class Frame(val buffer: ByteBuffer, var ptsUs: Long, val reusable: Boolean = false)

    private val frameBytes = channels * 2
    val capacityFrames = (sampleRate * budgetUs / 1_000_000).toInt()
    private val frames = ArrayDeque<Frame>()
    private val spare = ArrayDeque<Frame>()
    private var lastSubmittedPtsUs = Long.MIN_VALUE
    private var expiredThroughUs = Long.MIN_VALUE
    var queuedFrames = 0
        private set
    var pendingFrames = 0
        private set
    val first: Frame? get() = frames.peekFirst()

    fun presentationTimeUs(frame: Frame): Long =
        frame.ptsUs + frame.buffer.position() / frameBytes * 1_000_000L / sampleRate

    fun trimBefore(playbackUs: Long, toleranceUs: Long): Int {
        var trimmed = 0
        while (true) {
            val next = first ?: break
            val latenessUs = playbackUs - presentationTimeUs(next)
            if (latenessUs <= toleranceUs) break
            val samples = AudioPlaybackTiming.lateFrames(latenessUs, sampleRate, next.buffer.remaining() / frameBytes)
            consume(samples * frameBytes)
            trimmed += samples
        }
        return trimmed
    }

    fun canReserve(samples: Int): Boolean = samples > 0 && frames.size < maxBuffers &&
        samples.toLong() + queuedFrames + pendingFrames <= capacityFrames

    fun reserve(samples: Int, ptsUs: Long = Long.MAX_VALUE) {
        check(canReserve(samples)) { "Decoder input exceeds PCM capacity" }
        pendingFrames += samples
        lastSubmittedPtsUs = ptsUs
    }

    fun needsDrain(cutoffUs: Long): Boolean = pendingFrames > 0 && lastSubmittedPtsUs >= cutoffUs

    fun expirePendingBefore(cutoffUs: Long): Int {
        if (pendingFrames == 0 || needsDrain(cutoffUs)) return 0
        val expired = pendingFrames
        expiredThroughUs = lastSubmittedPtsUs
        pendingFrames = 0
        return expired
    }

    fun decoded(samples: Int, ptsUs: Long = Long.MAX_VALUE) {
        require(samples >= 0)
        if (ptsUs <= expiredThroughUs) return
        pendingFrames = (pendingFrames - samples).coerceAtLeast(0)
    }

    /** Borrow until offer() or the next borrow. A rejected packet leaves its slot reusable. */
    fun writableOutput(samples: Int, direct: Boolean): ByteBuffer {
        check(canReserve(samples)) { "Decoder output exceeds PCM capacity" }
        val bytes = samples * frameBytes
        val cached = spare.peekLast()?.buffer
        val output = if (cached == null || cached.capacity() < bytes || cached.isDirect != direct) {
            if (cached != null) spare.removeLast()
            val storage = if (direct) ByteBuffer.allocateDirect(bytes) else ByteBuffer.allocate(bytes)
            spare.addLast(Frame(storage, 0, reusable = true))
            storage
        } else cached
        output.clear()
        output.limit(bytes)
        return output
    }

    /** Copy borrowed MediaCodec data before its output index is released. */
    fun copyOutput(buffer: ByteBuffer, ptsUs: Long): Boolean {
        require(buffer.remaining() % frameBytes == 0)
        val samples = buffer.remaining() / frameBytes
        if (!canReserve(samples)) return false
        val output = writableOutput(samples, direct = true)
        output.put(buffer)
        output.flip()
        return offer(output, ptsUs)
    }

    /** Transfers ownership of a PCM input or a borrowed decoder slot to this queue. */
    fun offer(buffer: ByteBuffer, ptsUs: Long): Boolean {
        require(buffer.remaining() % frameBytes == 0)
        val samples = buffer.remaining() / frameBytes
        if (!canReserve(samples)) return false
        val frame = if (spare.peekLast()?.buffer === buffer) {
            check(buffer.position() == 0)
            spare.removeLast().also { it.ptsUs = ptsUs }
        } else Frame(if (buffer.position() == 0) buffer else buffer.slice(), ptsUs)
        frames.addLast(frame)
        queuedFrames += samples
        return true
    }

    fun consume(bytes: Int) {
        val frame = checkNotNull(first)
        require(bytes in 0..frame.buffer.remaining() && bytes % frameBytes == 0)
        frame.buffer.position(frame.buffer.position() + bytes)
        consumeWritten(bytes)
    }

    /** AudioTrack.write already advanced the buffer by the returned byte count. */
    fun consumeWritten(bytes: Int) {
        val frame = checkNotNull(first)
        require(bytes in 0..frame.buffer.position() && bytes % frameBytes == 0)
        queuedFrames -= bytes / frameBytes
        if (!frame.buffer.hasRemaining()) {
            frames.removeFirst()
            if (frame.reusable) spare.addLast(frame)
        }
    }

    fun clear() {
        frames.clear()
        spare.clear()
        lastSubmittedPtsUs = Long.MIN_VALUE
        expiredThroughUs = Long.MIN_VALUE
        queuedFrames = 0
        pendingFrames = 0
    }
}

/** Only advancing, rate-consistent timestamp pairs can replace the primed PCM timeline. */
internal class AudioPlaybackClock(private val toleranceUs: Long, private val maxAgeUs: Long) {
    private var frame = -1L
    private var timeUs = 0L
    private var observedAtUs = 0L
    private var stable = false
    private var calibratedOriginUs: Long? = null
    private var resumeOriginUs: Long? = null
    private var calibratedObservationUs = Long.MIN_VALUE

    // AudioTrack's short-term timestamp differences are not meaningful after
    // warmup. Keep the validated mapping; recheck its rate over a longer span.
    val pollIntervalUs: Long get() = if (stable && calibratedOriginUs != null) 10_000_000L else 200_000L

    fun observe(position: Long, presentationUs: Long, writtenFrames: Long, sampleRate: Int, nowUs: Long) {
        if (position !in 0..writtenFrames || presentationUs <= 0 ||
            presentationUs < nowUs - maxAgeUs || presentationUs > nowUs + maxAgeUs
        ) {
            frame = -1
            stable = false
            return
        }
        stable = frame >= 0 && position > frame && presentationUs > timeUs &&
            abs(presentationUs - timeUs - (position - frame) * 1_000_000 / sampleRate) <= toleranceUs
        frame = position
        timeUs = presentationUs
        observedAtUs = nowUs
    }

    fun nextPlaybackUs(writtenFrames: Long, sampleRate: Int, fallbackUs: Long, nowUs: Long,
                       empty: Boolean = false): Long {
        val durationUs = writtenFrames * 1_000_000 / sampleRate
        if (stable && calibratedObservationUs != observedAtUs &&
            nowUs - observedAtUs <= maxAgeUs && frame <= writtenFrames
        ) {
            val predictedUs = timeUs + (writtenFrames - frame) * 1_000_000 / sampleRate
            if (predictedUs >= nowUs - toleranceUs && predictedUs <= nowUs + maxAgeUs) {
                val origin = timeUs - frame * 1_000_000 / sampleRate
                calibratedOriginUs = calibratedOriginUs?.let { it + (origin - it) / 20 } ?: origin
                calibratedObservationUs = observedAtUs
            }
        }
        // Retain the last validated hardware mapping during a temporary timestamp failure.
        val nextUs = (calibratedOriginUs ?: resumeOriginUs)?.let { it + durationUs } ?: fallbackUs
        if (empty && nextUs < nowUs) {
            // No frames advanced during this underrun. Re-anchor on refill so written
            // silence and PCM immediately advance the append time, even without timestamps.
            reset()
            resumeOriginUs = nowUs - durationUs
        }
        return max(nowUs, nextUs)
    }

    fun reset() {
        frame = -1
        timeUs = 0
        observedAtUs = 0
        stable = false
        calibratedOriginUs = null
        resumeOriginUs = null
        calibratedObservationUs = Long.MIN_VALUE
    }
}

/** Immutable observation of the worker; totals survive automatic track underrun recovery. */
internal data class AudioPlaybackDiagnostics(
    val totalPcmWrittenFrames: Long = 0,
    val totalPlayedFrames: Long = 0,
    val queuedPcmFrames: Int = 0,
    val pendingDecoderFrames: Int = 0,
    val pcmCapacityFrames: Int = 0,
    val pcmOverflowFrames: Long = 0,
    val lateTrimmedFrames: Long = 0,
    val trackResetCount: Int = 0,
    val totalSilenceWrittenFrames: Long = 0,
)
