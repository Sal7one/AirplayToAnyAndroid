package com.sal7one.tvtestproject.receiver.media

import android.media.AudioManager
import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AudioWorkerTest {
    private val pcm = AudioConfig(AudioCodec.PCM, 44_100, 2, 352)

    @Test fun copiesBorrowedFramesAndTransfersExclusiveRtpPayloads() {
        val queue = AudioInputQueue(2, 8, 160_000)
        val borrowed = byteArrayOf(1, 2, 3, 4)
        val owned = byteArrayOf(5, 6, 7, 8)
        assertTrue(queue.offer(pcm, borrowed, 100L, owned = false))
        assertTrue(queue.offer(pcm, owned, 200L, owned = true))
        borrowed.fill(0)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), queue.pollFirst()!!.bytes)
        assertSame(owned, queue.peekFirst()!!.bytes)
        assertSame(owned, queue.pollFirst()!!.bytes)
        assertNull(queue.pollFirst())
    }

    @Test fun tracksFractionalSampleDurationsWithoutRoundingTheBudgetUp() {
        // At 44.1 kHz, 3 samples occupy 68.03 us, even though each one rounds down to 22 us.
        val queue = AudioInputQueue(10, 128, 67)
        val packet = ByteArray(4)
        assertFalse(queue.offer(pcm, ByteArray(0), 1, true))
        assertFalse(queue.offer(pcm, ByteArray(3), 1, true))
        assertTrue(queue.offer(pcm, packet, 1, true))
        assertTrue(queue.offer(pcm, packet, 2, true))
        assertFalse(queue.offer(pcm, packet, 3, true))
        assertEquals(22L, queue.pollFirst()!!.durationUs)
        assertTrue(queue.offer(pcm, packet, 3, true))
        assertEquals(2L, queue.pollFirst()!!.ptsUs)
    }

    @Test fun compressedDataRespectsSampleBytePacketAndSequenceBounds() {
        val config = AudioConfig(AudioCodec.AAC_ELD, samplesPerFrame = 480)
        val packet = ByteArray(8)
        val queue = AudioInputQueue(2, 16, 160_000)
        assertTrue(queue.offer(config, packet, 1, true))
        assertFalse(queue.offer(config, packet, 1, true))
        assertFalse(queue.offer(config, ByteArray(9), 2, true))
        assertTrue(queue.offer(config, ByteArray(1), 2, true))
        assertFalse(queue.offer(config, ByteArray(1), 3, true))
        assertEquals(480, queue.pollFirst()!!.samples)
        assertTrue(queue.offer(config, packet, 3, true))
        queue.clear()
        assertTrue(queue.offer(config, packet, 1, true))
        assertFalse(AudioInputQueue(2, 16, 10_000).offer(config, ByteArray(1), 1, true))
    }

    @Test(timeout = 3000) fun packetsWakeAnIdleWorkerAndDoNotDisplaceControl() {
        val inbox = AudioWorkerInbox<Any>()
        repeat(1000) { inbox.wake() }
        assertNull(inbox.await(active = false))
        val command = Any()
        assertTrue(inbox.submit(command))
        assertFalse(inbox.submit(Any()))
        inbox.wake()
        assertSame(command, inbox.await(active = false))
        // With no input the active worker still polls asynchronous decoder output.
        assertNull(inbox.await(active = true))
    }

    @Test(timeout = 3000) fun staleAndSupersededFocusCallbacksCannotMaskPermanentLoss() {
        val inbox = AudioWorkerInbox<Any>()
        val old = inbox.resetFocus()
        val current = inbox.resetFocus()
        inbox.offerFocus(current, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        inbox.offerFocus(old, AudioManager.AUDIOFOCUS_GAIN)
        assertNull(inbox.await(active = false))
        assertEquals(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, inbox.takeFocus())
        inbox.offerFocus(current, AudioManager.AUDIOFOCUS_LOSS)
        inbox.offerFocus(current, AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(AudioManager.AUDIOFOCUS_LOSS, inbox.takeFocus())
        assertNull(inbox.takeFocus())
        inbox.offerFocus(current, AudioManager.AUDIOFOCUS_LOSS)
        inbox.resetFocus()
        assertNull(inbox.takeFocus())
    }

    @Test fun cancellationAndShutdownReleasePendingRequests() {
        val inbox = AudioWorkerInbox<Any>()
        val cancelled = Any()
        val pending = Any()
        assertTrue(inbox.submit(cancelled))
        inbox.cancel(cancelled)
        assertTrue(inbox.submit(pending))
        inbox.cancel(cancelled)
        assertSame(pending, inbox.close())
        assertNull(inbox.close())
        assertFalse(inbox.submit(Any()))
        assertTrue(inbox.closed)
    }

    @Test fun idleWorkerAlwaysWakesOnClose() {
        val executor = Executors.newSingleThreadExecutor()
        val inbox = AudioWorkerInbox<Any>()
        try {
            val entered = CountDownLatch(1)
            val worker = executor.submit<Any?> {
                entered.countDown()
                inbox.await(active = false)
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            inbox.close()
            assertNull(worker.get(3, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }
}
