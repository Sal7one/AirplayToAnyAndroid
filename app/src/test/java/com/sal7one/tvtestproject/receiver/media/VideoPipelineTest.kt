package com.sal7one.tvtestproject.receiver.media

import org.junit.Assert.*
import org.junit.Test

class VideoPipelineTest {
    @Test fun startupBurstPreservesTheOnlyIdrAndAllOfItsReferences() {
        val queue = VideoInputQueue()
        val burst = List(13) { byteArrayOf(it.toByte()) }
        repeat(12) { i ->
            assertTrue(queue.offer(burst[i], i.toLong(), isIdr = i == 0, nowNs = 1_000_000))
        }
        assertFalse(queue.offer(burst.last(), 12L, isIdr = false, nowNs = 1_000_000))
        assertEquals(12, queue.size)
        assertEquals(12, queue.bytes)
        repeat(12) { i ->
            val frame = queue.removeFirst()
            assertSame(burst[i], frame.bytes)
            assertEquals(i == 0, frame.isIdr)
            assertEquals(i + 1, frame.queueDepth)
        }
        assertEquals(0, queue.bytes)
    }

    @Test fun onlyANewerDueIdrCanReplaceAnExpiredChain() {
        val queue = VideoInputQueue(maxFrames = 2)
        assertTrue(queue.offer(ByteArray(4), 1L, true, 0L))
        assertTrue(queue.offer(ByteArray(1), 3L, false, 0L))
        val next = ByteArray(2)
        assertFalse(queue.offer(next, 2L, true, 5_000L))
        assertFalse(queue.offer(next, 3L, true, 5_000L))
        assertFalse(queue.offer(next, 4L, true, 3_999L))
        assertEquals(5, queue.bytes)
        assertTrue(queue.offer(next, 4L, true, 4_000L))
        assertEquals(2, queue.bytes)
        val frame = queue.removeFirst()
        assertSame(next, frame.bytes)
        assertEquals(1, frame.queueDepth)
        assertTrue(frame.isIdr)
        assertEquals(0, queue.size)
    }

    @Test fun byteLimitAndResetAreIndependentOfFrameCount() {
        val queue = VideoInputQueue(maxBytes = 6)
        val key = ByteArray(5)
        assertTrue(queue.offer(key, 1L, true, 0L))
        assertFalse(queue.offer(ByteArray(2), 2L, false, 3_000L))
        assertFalse(queue.offer(ByteArray(7), 3L, true, 3_000L))
        assertSame(key, queue.removeFirst().bytes)
        assertTrue(queue.offer(ByteArray(6), 4L, true, 0L))
        queue.clear()
        assertEquals(0, queue.size)
        assertEquals(0, queue.bytes)
        assertTrue(queue.offer(key, 5L, true, 0L))
    }

    @Test fun overdueBurstRendersTheNewestAvailablePictureAndAllFutureDeadlines() {
        val rendered = mutableListOf<Long>()
        val released = mutableListOf<Int>()
        val batch = VideoOutputBatch { index, ptsUs, render ->
            released += index
            if (render) rendered += ptsUs
        }
        for ((index, ptsUs) in listOf(1L, 3L, 2L, 4L, 6L, 7L).withIndex()) {
            batch.receive(index, ptsUs, nowUs = 5L)
        }
        batch.finish()
        assertEquals(listOf(4L, 6L, 7L), rendered)
        assertEquals((0..5).toList(), released.sorted())
    }

    @Test fun staticScenesDoNotWaitForAnotherPictureOrReleaseTheLastOneTwice() {
        val rendered = mutableListOf<Int>()
        val batch = VideoOutputBatch { index, _, render -> if (render) rendered += index }
        batch.receive(4, 100L, 150L)
        batch.finish()
        batch.finish()
        assertEquals(listOf(4), rendered)
        batch.receive(5, 200L, 200L)
        batch.finish()
        assertEquals(listOf(4, 5), rendered)
    }

    @Test fun pollingBacksOffForReorderedFramesAndSleepsOnceAllOutputArrives() {
        val batch = VideoOutputBatch { _, _, _ -> }
        assertEquals(0L, batch.outputTimeoutUs(0L))
        assertEquals(0L, batch.idleWaitMs())
        batch.submitted(100L)
        batch.submitted(200L)
        batch.receive(0, 300L, 250L)
        assertTrue(batch.outputTimeoutUs(500L) in 1L..2_000L)
        assertEquals(0L, batch.outputTimeoutUs(200_000L))
        assertTrue(batch.idleWaitMs() in 1L..50L)
        batch.receive(1, 400L, 200_000L)
        batch.finish()
        assertEquals(0L, batch.outputTimeoutUs(200_001L))
        assertEquals(0L, batch.idleWaitMs())
    }
}
