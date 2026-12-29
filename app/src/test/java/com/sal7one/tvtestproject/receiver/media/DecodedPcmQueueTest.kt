package com.sal7one.tvtestproject.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class DecodedPcmQueueTest {
    private fun queue() = AudioPcmQueue(44_100, 2, 160_000, 32)

    @Test fun codecRangeCopiedBeforeReleaseAndReusedOnlyAfterFullWrite() {
        val queue = queue()
        val codec = ByteBuffer.allocateDirect(1928)
        repeat(1928) { codec.put(it, it.toByte()) }
        codec.position(4)
        codec.limit(1924)
        assertTrue(queue.copyOutput(codec.asReadOnlyBuffer(), 12_000L))
        val first = checkNotNull(queue.first)
        assertTrue(first.buffer.isDirect)
        assertEquals(1920, first.buffer.remaining())
        assertEquals(1923.toByte(), first.buffer.get(1919))
        codec.put(4, 66)
        assertEquals(4, first.buffer.get(0).toInt())

        // Simulate AudioTrack.write advancing the position during a partial write.
        first.buffer.position(400)
        queue.consumeWritten(400)
        assertEquals(380, queue.queuedFrames)
        assertEquals(14_267L, queue.presentationTimeUs(first))
        assertTrue(queue.copyOutput(codec.asReadOnlyBuffer(), 23_000L))
        assertEquals(4, first.buffer.get(0).toInt())
        queue.consume(1520)
        assertEquals(66, queue.first!!.buffer.get(0).toInt())

        codec.limit(964)
        assertTrue(queue.copyOutput(codec, 34_000L))
        queue.consume(1920)
        assertSame(first, queue.first)
        assertEquals(960, first.buffer.remaining())
        assertEquals(34_000L, first.ptsUs)
    }

    @Test fun repeatedBurstsNeedNoNewSlotsAfterWarmup() {
        val queue = queue()
        val codec = ByteBuffer.allocateDirect(1920)
        val slots = mutableSetOf<AudioPcmQueue.Frame>()
        repeat(1_000) { burst ->
            repeat(14) { packet ->
                codec.rewind()
                codec.putInt(0, burst * 14 + packet)
                assertTrue(queue.copyOutput(codec, packet.toLong()))
            }
            repeat(14) { packet ->
                val frame = checkNotNull(queue.first)
                slots += frame
                assertEquals(burst * 14 + packet, frame.buffer.getInt(0))
                assertEquals(packet.toLong(), frame.ptsUs)
                queue.consume(1920)
            }
        }
        assertEquals(14, slots.size)
        assertEquals(0, queue.queuedFrames)
    }

    @Test fun shortAlacOutputLimitsPlaybackAndMalformedPacketDoesNotLoseSlot() {
        val queue = queue()
        val slot = queue.writableOutput(4096, direct = false)
        // A failed decode never reaches offer().
        assertSame(slot, queue.writableOutput(4096, direct = false))
        slot.array().fill(8)
        slot.limit(352 * 4)
        assertTrue(queue.offer(slot, 11_000))
        assertEquals(352, queue.queuedFrames)
        queue.consume(352 * 4)
        assertNull(queue.first)
        val again = queue.writableOutput(4096, direct = false)
        assertSame(slot, again)
        assertEquals(4096 * 4, again.remaining())
        queue.clear()
        assertNotSame(again, queue.writableOutput(4096, direct = false))
    }

    @Test fun rejectedOutputIsNotCopiedAndCannotEvictEarlierAudio() {
        val queue = queue()
        queue.reserve(queue.capacityFrames - 480, 1)
        assertTrue(queue.copyOutput(ByteBuffer.wrap(ByteArray(1920) { 7 }), 2))
        val rejected = ByteBuffer.allocateDirect(1920)
        assertFalse(queue.copyOutput(rejected, 3))
        assertEquals(0, rejected.position())
        assertEquals(7, queue.first!!.buffer.get(0).toInt())
        assertEquals(480, queue.queuedFrames)
        assertEquals(queue.capacityFrames - 480, queue.pendingFrames)
    }

    @Test fun stalledDecoderCanAdmitNewInputOnlyAfterAllReservationsExpire() {
        val queue = queue()
        repeat(14) { queue.reserve(480, 10_000L * it) }
        assertTrue(queue.needsDrain(130_000))
        assertEquals(0, queue.expirePendingBefore(130_000))
        assertFalse(queue.canReserve(480))
        assertFalse(queue.needsDrain(130_001))
        assertEquals(14 * 480, queue.pendingFrames)
        assertEquals(14 * 480, queue.expirePendingBefore(130_001))
        assertEquals(0, queue.pendingFrames)
        queue.reserve(480, 160_000)
        queue.decoded(480, 130_000)
        assertEquals(480, queue.pendingFrames)
        queue.decoded(480, 160_000)
        assertEquals(0, queue.pendingFrames)
        queue.clear()
        queue.reserve(480, 1)
        queue.decoded(480, 1)
        assertEquals(0, queue.pendingFrames)
    }
}
