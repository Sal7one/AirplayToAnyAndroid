package com.sal7one.tvtestproject.receiver.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlayoutTimingTest {
    @Test fun shortSoundNeedsOnlyTheHardwareThresholdAtItsDeadline() {
        val ptsUs = 1_070_000L
        assertFalse(AudioPlaybackTiming.canStart(480, 441, ptsUs, 1_000_000, 15_000))
        assertTrue(AudioPlaybackTiming.canStart(480, 441, ptsUs, 1_055_000, 15_000))
        // On an older device the full buffer remains the startup threshold.
        assertFalse(AudioPlaybackTiming.canStart(480, 1764, ptsUs, ptsUs, 15_000))
    }

    @Test fun isolatedPacketWaitsForRealSamplesBeforePaddingOnlyToThreshold() {
        fun padding(frames: Long, now: Long) =
            AudioPlaybackTiming.startPadding(frames, 441, 1_000_000, now, 15_000)
        assertEquals(0, padding(352, 1_014_999))
        assertEquals(89, padding(352, 1_015_000))
        assertEquals(39, padding(402, 1_016_000))
        assertEquals(0, padding(441, 1_020_000))
        assertEquals(0, padding(0, 1_120_000))
    }

    @Test fun singleMissingPacketIsFilledEvenInsideClockTolerance() {
        for (packet in listOf(352, 480, 1024)) {
            val ptsUs = 1_000_000L + packet * 1_000_000L / 44_100
            val gap = AudioPlaybackTiming.gapFrames(ptsUs, 1_000_000, 1_000_000, 44_100, packet, 15_000)
            assertEquals(packet, gap)
            // A nonblocking partial write must not count the first 100 frames twice.
            val afterPartial = 1_000_000L + 100_000_000L / 44_100
            assertEquals(packet - 100, AudioPlaybackTiming.gapFrames(ptsUs, afterPartial, 1_000_000,
                44_100, packet, 15_000))
            assertEquals(0, AudioPlaybackTiming.gapFrames(ptsUs, ptsUs, 1_000_000, 44_100, packet, 15_000))
        }
    }

    @Test fun clockJitterDoesNotInsertSilenceInContinuousAudio() {
        for (offset in -15_000L..15_000L step 500) {
            assertEquals(0, AudioPlaybackTiming.gapFrames(1_000_000, 1_000_000 + offset,
                999_999, 44_100, 352, 15_000))
        }
        assertEquals(0, AudioPlaybackTiming.gapFrames(1_000_000, 999_000, Long.MIN_VALUE, 44_100, 352, 15_000))
    }

    @Test fun playbackHeadAndTimestampFollowWrittenFrameEpochAcrossWrap() {
        val wrap = 1L shl 32
        assertEquals(wrap - 20, AudioPlaybackTiming.framePosition(-20, wrap + 200))
        assertEquals(wrap - 20, AudioPlaybackTiming.framePosition(0xffff_ffecL, wrap + 200))
        assertEquals(wrap + 20, AudioPlaybackTiming.framePosition(20, wrap + 200))
        assertEquals(3 * wrap + 20, AudioPlaybackTiming.framePosition(20, 3 * wrap + 200))
        // A stale read after flush cannot imply playback ahead of all submitted data.
        assertTrue(AudioPlaybackTiming.framePosition(500, 100) < 0)
    }

    @Test fun refillImmediatelyAdvancesTimelineAfterShortUnderrun() {
        val clock = AudioPlaybackClock(15_000, 250_000)
        // A 40 ms buffer ran dry 30 ms ago. Only 10 ms of this 40 ms gap remains.
        val now = 1_070_000L
        val nextUs = clock.nextPlaybackUs(1764, 44_100, 1_040_000, now, empty = true)
        val gap = AudioPlaybackTiming.gapFrames(1_080_000, nextUs, 1_040_000, 44_100, 480, 15_000)
        assertEquals(441, gap)
        assertEquals(1_080_000L, clock.nextPlaybackUs(1764L + gap, 44_100, 1_050_000, now))
        clock.reset()
        assertEquals(2_040_000L, clock.nextPlaybackUs(1764, 44_100, 2_040_000, 2_000_000))
    }

    @Test fun hardwareLatencySurvivesAnEmptyHeadUntilThePresentationTimePasses() {
        val clock = AudioPlaybackClock(15_000, 250_000)
        clock.observe(0, 1_100_000, 1764, 44_100, 1_000_000)
        clock.observe(8820, 1_300_000, 8820, 44_100, 1_200_000)
        assertEquals(1_300_000L, clock.nextPlaybackUs(8820, 44_100, 1_200_000, 1_200_000, empty = true))
        assertEquals(10_000_000L, clock.pollIntervalUs)
        assertEquals(1_320_000L, clock.nextPlaybackUs(8820, 44_100, 1_200_000, 1_320_000, empty = true))
        assertEquals(200_000L, clock.pollIntervalUs)
        assertEquals(1_330_000L, clock.nextPlaybackUs(9261, 44_100, 1_210_000, 1_320_000))
    }
}
