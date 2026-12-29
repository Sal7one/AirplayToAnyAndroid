package com.sal7one.tvtestproject

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import com.sal7one.tvtestproject.receiver.media.AudioPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class AudioShortBurstTest {
    @Test fun isolatedPacketPlaysWithoutAnotherPacketOrEndOfStream() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val error = AtomicReference<String?>()
        try {
            AudioPipeline(context) { error.set(it) }.use { pipeline ->
                assertTrue(pipeline.configure(AudioConfig(AudioCodec.PCM, 44_100, 2, 352)))
                val ptsUs = System.nanoTime() / 1000 + 120_000L
                assertTrue(pipeline.enqueue(ByteArray(352 * 4), ptsUs))
                val deadline = SystemClock.elapsedRealtime() + 2_000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val snapshot = pipeline.diagnostics
                    if (snapshot.totalPlayedFrames >= 352 + snapshot.totalSilenceWrittenFrames) break
                    assertNull(error.get())
                    SystemClock.sleep(10)
                }
                val result = pipeline.diagnostics
                assertNull(error.get())
                assertEquals("Dropped short sound: $result", 352L, result.totalPcmWrittenFrames)
                assertEquals("Unplayed short sound: $result", 352 + result.totalSilenceWrittenFrames,
                    result.totalPlayedFrames)
                assertTrue("Excess padding: $result", result.totalSilenceWrittenFrames <= 44_100 / 4)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
