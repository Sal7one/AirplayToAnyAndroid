package com.sal7one.tvtestproject.receiver

import com.sal7one.tvtestproject.receiver.media.H264Config
import com.sal7one.tvtestproject.receiver.protocol.SessionCrypto
import com.sal7one.tvtestproject.receiver.transport.AudioRtpReceiver
import com.sal7one.tvtestproject.receiver.transport.RaopJitterBuffer
import com.sal7one.tvtestproject.receiver.transport.RaopRtpPacket
import com.sun.management.ThreadMXBean
import org.junit.Test
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer

/**
 * A small deterministic replay in CI. For host timings and heap allocation counts run
 * FOSSMIRROR_BENCHMARK=1 ./gradlew :app:testDebugUnitTest --rerun --tests '*MediaHotPathBenchmarkTest' --info
 * and look for MEDIA_BENCH in the output or JUnit XML. Compare the same JVM and machine.
 * These are per-operation costs, excluding sockets, native codecs and rendering.
 */
class MediaHotPathBenchmarkTest {
    @Test fun replayMedia() {
        // A fresh result models the transform callback. Exercise both a full block and a clear tail.
        val copyBlocks: (ByteArray) -> ByteArray = { it.copyOf() }
        for (size in intArrayOf(1408, 125)) {
            val wire = ByteArray(12 + size) { it.toByte() }
            wire[0] = 0x80.toByte()
            wire[1] = 96
            benchmark("rtp-parse-and-copy-$size", 32_768) { count ->
                repeat(count) { i ->
                    wire[12] = i.toByte()
                    val packet = checkNotNull(RaopRtpPacket.parse(wire))
                    val output = AudioRtpReceiver.decryptPayload(packet.payload, copyBlocks)
                    check(output.size == size && output.first() == i.toByte() && output.last() == wire.last())
                }
            }
            SessionCrypto(ByteArray(16) { it.toByte() }, ByteArray(16) { (it + 16).toByte() }).use { session ->
                val decrypt = session::decryptAudioPacket
                val expected = decrypt(wire.copyOfRange(12, wire.size))
                benchmark("rtp-parse-and-session-decrypt-$size", 16_384) { count ->
                    repeat(count) {
                        val packet = checkNotNull(RaopRtpPacket.parse(wire))
                        val output = AudioRtpReceiver.decryptPayload(packet.payload, decrypt)
                        check(output.contentEquals(expected))
                    }
                }
            }
        }

        // Isolate reorder bookkeeping with prebuilt packets. Cross 65535 aligned to a delayed burst.
        val packets = Array(4096) { i ->
            RaopRtpPacket((0xfffe + i) and 0xffff, i * 352L, 1L, byteArrayOf(42))
        }
        val jitter = RaopJitterBuffer(32, 0L, 60_000L)
        benchmark("jitter-reorder", 131_072) { count ->
            var delivered = 0
            repeat(count) { i ->
                val offset = i % packets.size
                if (offset == 0) jitter.flush(packets[0].sequence)
                // Delay the first in each group of 16 by three slots. The remaining 12 arrive in order.
                val index = when (offset % 16) {
                    0, 1, 2 -> offset + 1
                    3 -> offset - 3
                    else -> offset
                }
                val nowUs = i * 8_000L
                check(jitter.offer(packets[index], nowUs))
                while (true) {
                    val packet = jitter.poll(nowUs) ?: break
                    check(packet.sequence == packets[delivered % packets.size].sequence)
                    delivered++
                }
                jitter.resendDue(nowUs)?.let { check(it.first == packets[delivered % packets.size].sequence) }
            }
            check(delivered == count && jitter.size == 0)
        }

        // Four synthetic 4 KiB length-prefixed P slices, all referencing PPS 0.
        val unit = ByteBuffer.wrap(ByteArray(16_384) { 0x55 })
        for ((i, header) in listOf(0xe0, 0x58, 0x78, 0x26).withIndex()) {
            unit.position(i * 4096)
            unit.putInt(4092).put(0x41).put(header.toByte())
        }
        benchmark("managed-avc-16k", 2_048) { count ->
            repeat(count) { i ->
                unit.put(unit.capacity() - 1, i.toByte())
                val parsed = H264Config.parseAccessUnit(unit.array(), 4)
                check(parsed.hasVcl && !parsed.isIdr && parsed.ppsId == 0)
                check(parsed.annexB[3] == 1.toByte() && parsed.annexB.last() == i.toByte())
            }
        }
    }

    private fun benchmark(name: String, count: Int, replay: (Int) -> Unit) {
        replay(64)
        if (System.getenv("FOSSMIRROR_BENCHMARK") != "1") return
        val bean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
        @Suppress("DEPRECATION") // threadId() requires JDK 19, the project also builds on 17.
        val thread = Thread.currentThread().id
        repeat(6) { replay(count) }
        val nanos = LongArray(11)
        val bytes = LongArray(nanos.size)
        for (i in nanos.indices) {
            val before = bean?.getThreadAllocatedBytes(thread) ?: 0L
            val start = System.nanoTime()
            replay(count)
            nanos[i] = System.nanoTime() - start
            bytes[i] = (bean?.getThreadAllocatedBytes(thread) ?: 0L) - before
        }
        fun median(values: LongArray) = values.sorted()[values.size / 2].toDouble() / count
        val allocated = if (bean == null) "unavailable" else median(bytes).toString()
        println("MEDIA_BENCH $name median_ns/op=${median(nanos)} median_heap_bytes/op=$allocated")
    }
}
