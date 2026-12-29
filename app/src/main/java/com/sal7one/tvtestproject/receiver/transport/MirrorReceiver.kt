package com.sal7one.tvtestproject.receiver.transport

import android.util.Log
import com.sal7one.tvtestproject.receiver.VideoConfig
import com.sal7one.tvtestproject.receiver.VideoSink
import com.sal7one.tvtestproject.receiver.media.H264Config
import com.sal7one.tvtestproject.receiver.protocol.SessionCrypto
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Wire definitions checked against UxPlay lib/raop_rtp_mirror.c and byteutils.c. */
internal data class MirrorHeader(val payloadSize: Int, val type: Int, val flags: Int, val timestamp: Long) {
    companion object {
        const val SIZE = 128

        fun parse(bytes: ByteArray): MirrorHeader = parse(ByteBuffer.wrap(bytes))

        fun parse(buffer: ByteBuffer): MirrorHeader {
            require(buffer.limit() == SIZE) { "Mirror header must be 128 bytes" }
            val size = buffer.order(ByteOrder.LITTLE_ENDIAN).getInt(0).toLong() and 0xffff_ffffL
            val type = buffer.get(4).toInt() and 0xff
            require(size <= H264Config.MAX_ACCESS_UNIT_BYTES) { "Mirror payload exceeds 8 MiB" }
            if (type == 1) require(size in 7L..H264Config.MAX_CONFIG_BYTES.toLong()) { "Invalid avcC size" }
            return MirrorHeader(size.toInt(), type, buffer.get(6).toInt() and 0xff, buffer.getLong(8))
        }
    }
}

/** Bound synchronously before SETUP succeeds; one continuous CTR stream per connection. */
class MirrorReceiver(
    private val peer: InetAddress,
    private val decryptor: SessionCrypto.MirrorDecryptor,
    private val clock: SessionClock,
    private val video: VideoSink,
    private val sessionId: Long,
    private val onFrameQueued: () -> Unit,
    private val onFailure: (String) -> Unit,
    requestedPort: Int = 7100,
    private val onIdr: ((VideoConfig, ByteArray) -> Unit)? = null,
) : AutoCloseable {
    private val listener = ServerSocket()
    @Volatile private var socket: Socket? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var config: VideoConfig? = null
    private var firstIdr = false
    private var firstQueued = false

    val port: Int get() = listener.localPort

    init {
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(requestedPort), 2)
            log("mirror TCP socket bound/listening port=$port before SETUP response")
        } catch (error: Exception) {
            listener.close()
            decryptor.close()
            throw error
        }
    }

    @Synchronized
    fun start() {
        check(!listener.isClosed) { "Mirror receiver is closed" }
        if (running) return
        running = true
        val worker = Thread(::receiveLoop, "FossMirrorTV-Mirror-$sessionId").apply { isDaemon = true }
        thread = worker
        worker.start()
    }

    private fun receiveLoop() {
        try {
            var client: Socket? = null
            while (running && client == null) {
                val accepted = listener.accept()
                if (accepted.inetAddress != peer) {
                    accepted.close()
                    continue
                }
                client = accepted
            }
            if (client == null) return
            // Publish before checking running so close() cannot miss a freshly accepted socket.
            socket = client
            if (!running) return
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = 20_000
            log("AirPlay mirror TCP client connected peer=${peer.hostAddress}:${client.port}")
            val input = BufferedInputStream(client.getInputStream(), 64 * 1024)
            val headerBytes = ByteBuffer.allocate(MirrorHeader.SIZE)
            val scratch = ByteArray(8192)
            var logged = 0
            while (running) {
                if (readHeader(input, headerBytes.array()) == null) {
                    log("mirror TCP client closed cleanly between packets")
                    break
                }
                val header = MirrorHeader.parse(headerBytes)
                if (logged++ < 16) {
                    log("mirror packet header: type=${header.type} flags=${header.flags} bytes=${header.payloadSize}")
                }
                when (header.type) {
                    0 -> if (header.payloadSize > 0) receiveVideo(header, readExactly(input, header.payloadSize))
                    1 -> {
                        val parsed = H264Config.parseAvcc(readExactly(input, header.payloadSize))
                        require(video.configure(parsed)) { "AVC configuration rejected" }
                        config = parsed
                        log("codec_data AVC ${parsed.width}x${parsed.height} SPS=${parsed.sps.size} PPS=${parsed.pps.size}")
                        log("first_sps_seen first_pps_seen")
                    }
                    // Keepalives, reports and unknown packets do not participate in video CTR.
                    else -> discardPayload(input, header.payloadSize, scratch)
                }
            }
        } catch (error: Exception) {
            if (running) {
                Log.w(TAG, "session=$sessionId mirror stopped: ${error.message}")
                onFailure(error.message ?: "Mirror transport failed")
            }
        } finally {
            running = false
            socket?.close()
            listener.close()
            decryptor.close()
            log("mirror receiver stopped")
        }
    }

    private fun receiveVideo(header: MirrorHeader, encrypted: ByteArray) {
        // Anchor to packet completion, before decoding or an optional diagnostic write.
        val receivedAtUs = clock.nowUs()
        // Consume every ciphertext byte, even while the Surface is detached or frames are dropped.
        val clear = decryptor.decrypt(encrypted)
        try {
            val active = config ?: return
            val unit = video.prepareAccessUnit(clear, active.nalLengthSize)
            if (!unit.hasVcl) {
                // A sender may send new parameter sets before the associated IDR.
                // Do not advance the video clock or announce a picture for metadata.
                if (unit.sps.isNotEmpty() || unit.pps.isNotEmpty()) video.enqueuePrepared(unit, receivedAtUs)
                return
            }
            if (unit.isIdr) {
                if (!firstIdr) {
                    firstIdr = true
                    log("first_idr_seen decryptedBytes=${clear.size}")
                }
                // An opt-in diagnostic can be armed after the sender's blank intro.
                onIdr?.invoke(active, unit.annexB)
            }
            val pts = clock.videoPresentationTimeUs(header.timestamp, receivedAtUs)
            if (video.enqueuePrepared(unit, pts) && !firstQueued) {
                firstQueued = true
                log("first_frame_queued ptsUs=$pts")
                onFrameQueued()
            }
        } finally {
            clear.fill(0)
        }
    }

    override fun close() {
        val worker = synchronized(this) {
            running = false
            listener.close()
            socket?.close()
            thread
        }
        if (worker != null && Thread.currentThread() !== worker) {
            // A full decoder queue can pause the TCP producer even after its socket closes.
            worker.interrupt()
            worker.join(2_000)
            check(!worker.isAlive) { "Mirror worker did not stop" }
        }
        decryptor.close()
    }

    private fun log(message: String) = Log.i(TAG, "session=$sessionId $message")

    companion object {
        private const val TAG = "FossAirPlay"

        internal fun readHeader(input: InputStream, bytes: ByteArray = ByteArray(MirrorHeader.SIZE)): ByteArray? {
            require(bytes.size == MirrorHeader.SIZE)
            return readFramePart(input, bytes, bytes.size, "header", allowCleanEof = true)
        }

        internal fun readExactly(input: InputStream, size: Int): ByteArray {
            require(size in 0..H264Config.MAX_ACCESS_UNIT_BYTES)
            return checkNotNull(readFramePart(input, ByteArray(size), size, "payload", allowCleanEof = false))
        }

        internal fun discardPayload(input: InputStream, size: Int, scratch: ByteArray) {
            require(size in 0..H264Config.MAX_ACCESS_UNIT_BYTES && scratch.isNotEmpty())
            readFramePart(input, scratch, size, "payload", allowCleanEof = false)
        }

        private fun readFramePart(input: InputStream, bytes: ByteArray, size: Int, part: String, allowCleanEof: Boolean): ByteArray? {
            var offset = 0
            while (offset < size) {
                // Only discarded packets may be larger than the supplied buffer.
                val start = if (size > bytes.size) 0 else offset
                val count = input.read(bytes, start, minOf(bytes.size - start, size - offset))
                if (count < 0) {
                    if (allowCleanEof && offset == 0) return null
                    throw EOFException("Truncated mirror $part: received $offset of $size bytes")
                }
                check(count > 0) { "Mirror input made no progress" }
                offset += count
            }
            return bytes
        }
    }
}
