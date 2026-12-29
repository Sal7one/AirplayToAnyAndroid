package com.sal7one.tvtestproject.receiver.transport

import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector

/**
 * RAOP type-96 UDP audio (UxPlay lib/raop_rtp.c and lib/raop_buffer.c).
 * decrypt receives only the complete AES-CBC blocks; it MUST reset to the negotiated IV each call
 * and return exactly the same number of bytes. The partial clear tail is appended here.
 * onFrame takes ownership of the raw codec frame (no AAC AU/ADTS headers) and receives monotonic PTS.
 * Callbacks must be nonblocking; exceptions stop this receiver and are exposed through failure.
 * https://github.com/FDH2/UxPlay/blob/master/lib/raop_rtp.c
 * https://github.com/FDH2/UxPlay/blob/master/lib/raop_buffer.c
 */
class AudioRtpReceiver(
    private val peer: InetAddress,
    private val config: AudioConfig,
    private val clock: SessionClock,
    private val decrypt: (ByteArray) -> ByteArray,
    private val onFailure: (Throwable) -> Unit = {},
    private val onFrame: (ByteArray, Long) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val lifecycle = Any()
    private val selector: Selector
    private val data: DatagramChannel
    private val control: DatagramChannel
    private val jitter: RaopJitterBuffer
    private var remoteControl: InetSocketAddress? = null
    private var remoteDataPort = -1
    private var ssrc = -1L
    private var controlSequence = 0
    private var frameDelivered = false
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var closed = false
    @Volatile var failure: Throwable? = null
        private set

    val dataPort: Int get() = data.socket().localPort
    val controlPort: Int get() = control.socket().localPort

    init {
        require(config.sampleRate in 1..384_000 && config.samplesPerFrame > 0)
        val capacity = ((config.sampleRate.toLong() * clock.playoutDelayUs /
            (config.samplesPerFrame.toLong() * 1_000_000L)) + 8L).coerceIn(16L, 256L).toInt()
        jitter = RaopJitterBuffer(capacity, gapWaitUs = RaopJitterBuffer.lossWindowUs(clock.playoutDelayUs))
        selector = Selector.open()
        try {
            data = openChannel()
            try {
                control = openChannel()
            } catch (error: Throwable) {
                data.close()
                throw error
            }
        } catch (error: Throwable) {
            selector.close()
            throw error
        }
    }

    private fun openChannel(): DatagramChannel {
        val channel = DatagramChannel.open()
        try {
            channel.configureBlocking(false)
            channel.socket().receiveBufferSize = 256 * 2048
            channel.socket().bind(InetSocketAddress(0))
            channel.register(selector, SelectionKey.OP_READ)
            return channel
        } catch (error: Throwable) {
            channel.close()
            throw error
        }
    }

    /** Optional negotiated sender control port. Otherwise learned from its first valid control packet. */
    fun setRemoteControlPort(port: Int) {
        require(port in 1..65535)
        synchronized(lock) {
            check(!closed)
            remoteControl = InetSocketAddress(peer, port)
            if (running) selector.wakeup()
        }
    }

    fun start() {
        synchronized(lifecycle) {
            check(!closed) { "Audio receiver is closed" }
            if (running) return
            running = true
            thread = Thread(::receiveLoop, "raop-audio-$dataPort").apply { isDaemon = true; start() }
        }
    }

    /** seq is the next sequence to accept, inclusive, as in UxPlay raop_buffer_flush. */
    fun flush(seq: Int? = null) = flush(seq) {}

    /** Serialize the sink reset with frame delivery, including packets returned on the control port. */
    internal fun flush(seq: Int?, flushSink: () -> Unit) {
        synchronized(lock) {
            jitter.flush(seq)
            // Without RTP-Info the next packet establishes the new sequence. A queued
            // pre-seek packet must not win that race. With a sequence, keep valid early
            // data and let the normal window filter reject older packets.
            if (seq == null && !closed) {
                discardQueued(data)
                discardQueued(control)
            }
            frameDelivered = false
            clock.resetAudio()
            flushSink()
        }
    }

    private fun discardQueued(channel: DatagramChannel) {
        // Truncate discarded packets. Bound work to one maximum window per socket
        // so even a continuously transmitting sender cannot hold up the RTSP thread.
        val scratch = ByteBuffer.allocate(1)
        repeat(256) {
            scratch.clear()
            if (channel.receive(scratch) == null) return
        }
    }

    // One owner for both sockets. An empty buffer has no timer, a gap wakes exactly for
    // a retry/expiry, and retransmissions trigger delivery without waiting for more data.
    private fun receiveLoop() {
        val buffer = ByteBuffer.allocate(65536)
        try {
            val dataKey = data.keyFor(selector)
            val controlKey = control.keyFor(selector)
            var timeoutMs = 0L
            while (running) {
                selector.select(timeoutMs)
                synchronized(lock) {
                    if (!running) return
                    val ready = selector.selectedKeys()
                    if (controlKey in ready) receiveControl(buffer)
                    if (dataKey in ready) receiveData(buffer)
                    ready.clear()
                    val nowUs = clock.nowUs()
                    drainAndResend(nowUs)
                    val wakeUs = jitter.nextWakeUs(nowUs, remoteControl != null)
                    // Selector.select(0) blocks indefinitely. Round finite deadlines up to 1 ms.
                    timeoutMs = if (wakeUs == Long.MAX_VALUE) 0L else
                        ((wakeUs - clock.nowUs() + 999L) / 1000L).coerceAtLeast(1L)
                }
            }
        } catch (error: Exception) {
            synchronized(lifecycle) {
                if (!running) return
                failure = error
                stop()
            }
            onFailure(error)
        }
    }

    private fun receiveData(buffer: ByteBuffer) {
        buffer.clear()
        val sender = data.receive(buffer) as? InetSocketAddress ?: return
        if (sender.address != peer || (remoteDataPort != -1 && sender.port != remoteDataPort)) return
        val packet = RaopRtpPacket.parse(buffer.array(), buffer.position()) ?: return
        if (ssrc != -1L && packet.ssrc != ssrc) return
        if (jitter.offer(packet, clock.nowUs())) {
            remoteDataPort = sender.port
            ssrc = packet.ssrc
        }
    }

    private fun receiveControl(buffer: ByteBuffer) {
        buffer.clear()
        val sender = control.receive(buffer) as? InetSocketAddress ?: return
        if (sender.address != peer || (remoteControl != null && remoteControl != sender)) return
        when (val packet = RaopControlPacket.parse(buffer.array(), buffer.position()) ?: return) {
            is RaopControlPacket.Sync -> clock.updateAudioSync(packet.rtp, packet.ntp, clock.nowUs())
            is RaopControlPacket.Resent -> {
                if (packet.packet.ssrc != ssrc || !jitter.offerResent(packet.packet, clock.nowUs())) return
            }
        }
        if (remoteControl == null) remoteControl = sender
    }

    private fun drainAndResend(nowUs: Long) {
        while (running) {
            val packet = jitter.poll(nowUs) ?: break
            if (packet.payload.isEmpty() || (config.codec == AudioCodec.AAC_ELD && packet.isNoData())) continue
            val frame = decryptPayload(packet.payload, decrypt)
            val referenceUs = if (frameDelivered) nowUs else jitter.lastPolledArrivalUs
            val ptsUs = clock.audioPresentationTimeUs(packet.timestamp, config.sampleRate, referenceUs)
            frameDelivered = true
            onFrame(frame, ptsUs)
        }
        val remote = remoteControl ?: return
        val missing = jitter.resendDue(nowUs) ?: return
        val request = RaopControlPacket.resendRequest(controlSequence++, missing.first, missing.count)
        control.send(ByteBuffer.wrap(request), remote)
    }

    private fun stop() {
        closed = true
        running = false
        selector.wakeup()
        try {
            data.close()
        } finally {
            try { control.close() } finally { selector.close() }
        }
    }

    override fun close() {
        val worker = synchronized(lifecycle) {
            if (!closed) stop()
            thread
        }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(1000L)
                check(!worker.isAlive) { "Audio RTP worker did not stop" }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Audio RTP shutdown interrupted")
            }
        }
        synchronized(lock) { jitter.flush() }
    }

    companion object {
        internal fun decryptPayload(payload: ByteArray, decrypt: (ByteArray) -> ByteArray): ByteArray {
            val encryptedLength = payload.size / 16 * 16
            // parse() already detached this packet from the reusable datagram. For aligned
            // payloads hand it straight to the callback and transfer its result to the sink.
            if (encryptedLength == 0) return payload
            val clear = decrypt(if (encryptedLength == payload.size) payload else payload.copyOf(encryptedLength))
            if (clear.size != encryptedLength) throw IOException("AES-CBC callback changed frame length")
            if (encryptedLength == payload.size) return clear
            return clear.copyOf(payload.size).also { payload.copyInto(it, encryptedLength, encryptedLength) }
        }
    }
}

internal data class RaopRtpPacket(
    val sequence: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payload: ByteArray,
) {
    fun isNoData(): Boolean = payload.contentEquals(NO_DATA)

    companion object {
        private val NO_DATA = byteArrayOf(0x00, 0x68, 0x34, 0x00)

        fun parse(bytes: ByteArray, length: Int = bytes.size, offset: Int = 0): RaopRtpPacket? {
            if (offset < 0 || length < 12 || offset > bytes.size - length) return null
            val header = bytes[offset].toInt() and 0xff
            if (header ushr 6 != 2 || (bytes[offset + 1].toInt() and 0x7f) != 96) return null
            val end = offset + length
            var payloadOffset = offset + 12 + (header and 0x0f) * 4
            if (payloadOffset > end) return null
            if (header and 0x10 != 0) {
                if (end - payloadOffset < 4) return null
                val extensionWords = unsigned16(bytes, payloadOffset + 2)
                payloadOffset += 4 + extensionWords * 4
                if (payloadOffset > end) return null
            }
            var payloadEnd = end
            if (header and 0x20 != 0) {
                val padding = bytes[end - 1].toInt() and 0xff
                if (padding == 0 || padding > end - payloadOffset) return null
                payloadEnd -= padding
            }
            return RaopRtpPacket(unsigned16(bytes, offset + 2), unsigned32(bytes, offset + 4),
                unsigned32(bytes, offset + 8), bytes.copyOfRange(payloadOffset, payloadEnd))
        }
    }
}

internal sealed class RaopControlPacket {
    data class Sync(val rtp: Long, val ntp: Long, val nextRtp: Long) : RaopControlPacket()
    data class Resent(val packet: RaopRtpPacket) : RaopControlPacket()

    companion object {
        fun parse(bytes: ByteArray, length: Int = bytes.size): RaopControlPacket? {
            if (length < 4 || length > bytes.size || (bytes[0].toInt() and 0xc0) != 0x80) return null
            return when (bytes[1].toInt() and 0x7f) {
                0x54 -> if (length >= 20 && SessionClock.readNtp(bytes, 8) != 0L) {
                    Sync(unsigned32(bytes, 4), SessionClock.readNtp(bytes, 8), unsigned32(bytes, 16))
                } else null
                0x56 -> RaopRtpPacket.parse(bytes, length - 4, 4)?.let { Resent(it) }
                else -> null
            }
        }

        fun resendRequest(requestSequence: Int, firstMissing: Int, count: Int): ByteArray {
            require(firstMissing in 0..65535 && count in 1..65535)
            return byteArrayOf(0x80.toByte(), 0xd5.toByte(), (requestSequence ushr 8).toByte(),
                requestSequence.toByte(), (firstMissing ushr 8).toByte(), firstMissing.toByte(),
                (count ushr 8).toByte(), count.toByte())
        }
    }
}

internal fun unsigned16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

internal fun unsigned32(bytes: ByteArray, offset: Int): Long =
    (unsigned16(bytes, offset).toLong() shl 16) or unsigned16(bytes, offset + 2).toLong()

/** Sequence numbers span at most one window, including on either side of 65535 -> 0. */
internal class RaopJitterBuffer(
    private val capacity: Int = 32,
    private val startupHoldUs: Long = 20_000L,
    private val gapWaitUs: Long = 60_000L,
) {
    init { require(capacity in 2..256 && startupHoldUs >= 0L && gapWaitUs > 0L) }

    data class Missing(val first: Int, val count: Int)

    // Round storage up to a power of two dividing 65536. Keep the negotiated capacity
    // as the admission bound, even when it is not a power of two.
    private val slots = arrayOfNulls<RaopRtpPacket>(Integer.highestOneBit(capacity - 1) * 2)
    private val arrivals = LongArray(slots.size)
    private val mask = slots.lastIndex
    private var expected = -1
    private var newest = -1
    private var firstArrivalUs = 0L
    private var gapSinceUs = Long.MIN_VALUE
    private var retryUs = Long.MIN_VALUE
    private var requestedUntil = -1
    private var fixedSequence = false
    var size = 0
        private set
    var lastPolledArrivalUs: Long = 0L
        private set

    fun offer(packet: RaopRtpPacket, nowUs: Long): Boolean {
        val sequence = packet.sequence
        if (sequence !in 0..65535) return false
        if (expected == -1) expected = sequence
        val distance = sequenceDifference(sequence, expected)
        if (distance < 0) {
            if (fixedSequence || -distance >= capacity || nowUs - firstArrivalUs >= startupHoldUs ||
                sequenceDifference(newest, sequence) >= capacity
            ) return false
            expected = sequence
        } else if (distance >= capacity) {
            // Reset on a forward discontinuity of the primary stream only.
            flush(sequence)
        }
        val index = sequence and mask
        if (slots[index] != null) return false
        if (newest == -1) firstArrivalUs = nowUs
        if (size == 0 || sequenceDifference(sequence, newest) > 0) newest = sequence
        slots[index] = packet
        arrivals[index] = nowUs
        size++
        return true
    }

    /** Late control traffic must never establish a new stream or reset its sequence window. */
    fun offerResent(packet: RaopRtpPacket, nowUs: Long): Boolean {
        if (size == 0 || sequenceDifference(packet.sequence, expected) < 0 ||
            sequenceDifference(packet.sequence, newest) >= 0
        ) return false
        return offer(packet, nowUs)
    }

    fun poll(nowUs: Long): RaopRtpPacket? {
        if (size == 0 || nowUs - firstArrivalUs < startupHoldUs) return null
        var index = expected and mask
        if (slots[index] == null) {
            if (nowUs - gapStartUs() < gapWaitUs) return null
            index = (expected + missingCount()) and mask
        }
        val packet = checkNotNull(slots[index])
        slots[index] = null
        size--
        expected = (packet.sequence + 1) and 0xffff
        lastPolledArrivalUs = arrivals[index]
        fixedSequence = true
        gapSinceUs = Long.MIN_VALUE
        // A partially repaired range is still in flight. Do not request its remainder
        // again on each arriving packet. An unrelated gap gets its own retry timer.
        if (requestedUntil == -1 || sequenceDifference(expected, requestedUntil) >= 0) {
            retryUs = Long.MIN_VALUE
            requestedUntil = -1
        }
        return packet
    }

    private fun missingCount(): Int {
        for (count in 1 until capacity) {
            if (slots[(expected + count) and mask] != null) return count
        }
        error("Missing packet in nonempty reorder window")
    }

    // Start at the oldest evidence for this gap. A nearer out-of-order arrival or a
    // partial retransmission must not buy another full loss window.
    private fun gapStartUs(): Long {
        if (gapSinceUs == Long.MIN_VALUE) {
            var oldest = Long.MAX_VALUE
            for (i in slots.indices) if (slots[i] != null) oldest = minOf(oldest, arrivals[i])
            gapSinceUs = oldest
            retryUs = maxOf(retryUs, oldest + 5_000L)
        }
        return gapSinceUs
    }

    fun resendDue(nowUs: Long): Missing? {
        if (size == 0 || slots[expected and mask] != null) return null
        if (nowUs - gapStartUs() >= gapWaitUs || nowUs < retryUs) return null
        val count = missingCount()
        retryUs = nowUs + 20_000L
        requestedUntil = (expected + count) and 0xffff
        return Missing(expected, count)
    }

    /** Absolute wake time after draining packets and servicing any due resend. */
    fun nextWakeUs(nowUs: Long, canResend: Boolean): Long {
        if (size == 0) return Long.MAX_VALUE
        val startupUs = firstArrivalUs + startupHoldUs
        if (slots[expected and mask] != null) return startupUs
        val expiresUs = gapStartUs() + gapWaitUs
        val pollUs = maxOf(startupUs, expiresUs)
        return if (canResend && nowUs < expiresUs) minOf(pollUs, retryUs) else pollUs
    }

    fun flush(seq: Int? = null) {
        require(seq == null || seq in 0..65535)
        slots.fill(null)
        size = 0
        lastPolledArrivalUs = 0L
        expected = seq ?: -1
        newest = -1
        gapSinceUs = Long.MIN_VALUE
        retryUs = Long.MIN_VALUE
        requestedUntil = -1
        fixedSequence = seq != null
    }

    companion object {
        fun lossWindowUs(playoutDelayUs: Long): Long = minOf(60_000L, playoutDelayUs / 2L)
        fun sequenceDifference(end: Int, start: Int): Int = (end - start).toShort().toInt()
    }
}
