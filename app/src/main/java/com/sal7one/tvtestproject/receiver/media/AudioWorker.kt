package com.sal7one.tvtestproject.receiver.media

import android.media.AudioManager
import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import java.util.ArrayDeque

/**
 * The operation lock allows one outstanding control request. Frame/volume notifications
 * coalesce without taking a command slot or allocating a message per audio packet.
 */
internal class AudioWorkerInbox<C : Any> {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // JVM monitor wait/notify, with one consumer.
    private val monitor = Object()
    private var command: C? = null
    private var signaled = false
    private var focusGeneration = 0L
    private var focusChange: Int? = null
    @Volatile var closed = false
        private set

    fun submit(value: C): Boolean = synchronized(monitor) {
        if (closed || command != null) return false
        command = value
        signalLocked()
        true
    }

    fun cancel(value: C) = synchronized(monitor) {
        if (command === value) command = null
    }

    fun wake() = synchronized(monitor) { signalLocked() }

    private fun signalLocked() {
        if (!signaled) {
            signaled = true
            monitor.notify()
        }
    }

    fun resetFocus(): Long = synchronized(monitor) {
        focusChange = null
        ++focusGeneration
    }

    fun offerFocus(generation: Long, change: Int) = synchronized(monitor) {
        // A late callback from a released request must never mask a new loss.
        if (!closed && generation == focusGeneration && focusChange != AudioManager.AUDIOFOCUS_LOSS) {
            focusChange = change
            signalLocked()
        }
    }

    fun takeFocus(): Int? = synchronized(monitor) {
        focusChange.also { focusChange = null }
    }

    /** No periodic wakeup until input arrives. While busy, keep draining async codec and track output. */
    fun await(active: Boolean): C? = synchronized(monitor) {
        if (active) {
            if (!signaled && !closed) monitor.wait(2L)
        } else {
            while (!signaled && !closed) monitor.wait()
        }
        signaled = false
        command.also { command = null }
    }

    fun close(): C? = synchronized(monitor) {
        closed = true
        signalLocked()
        command.also { command = null }
    }
}

/** Access is guarded by the pipeline's state lock. Charge exact samples, including variable-size PCM. */
internal class AudioInputQueue(
    private val maxPackets: Int,
    private val maxBytes: Int,
    private val budgetUs: Long,
) {
    class Input(val bytes: ByteArray, val ptsUs: Long, val samples: Int, val durationUs: Long)

    private val frames = ArrayDeque<Input>()
    private var bytes = 0
    private var samples = 0
    private var lastPtsUs = Long.MIN_VALUE

    fun offer(config: AudioConfig, frame: ByteArray, ptsUs: Long, owned: Boolean): Boolean {
        if (frame.isEmpty() || ptsUs <= lastPtsUs || frames.size >= maxPackets || frame.size > maxBytes - bytes) {
            return false
        }
        val count = if (config.codec == AudioCodec.PCM) {
            val frameBytes = config.channels * 2
            if (frame.size % frameBytes != 0) return false
            frame.size / frameBytes
        } else config.samplesPerFrame
        if (samples + count > config.sampleRate * budgetUs / 1_000_000L) return false
        frames.addLast(Input(if (owned) frame else frame.copyOf(), ptsUs, count, count * 1_000_000L / config.sampleRate))
        bytes += frame.size
        samples += count
        lastPtsUs = ptsUs
        return true
    }

    fun peekFirst(): Input? = frames.peekFirst()

    fun pollFirst(): Input? {
        val input = frames.pollFirst() ?: return null
        bytes -= input.bytes.size
        samples -= input.samples
        return input
    }

    fun clear() {
        frames.clear()
        bytes = 0
        samples = 0
        lastPtsUs = Long.MIN_VALUE
    }
}
