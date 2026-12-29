package com.sal7one.tvtestproject

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sal7one.tvtestproject.receiver.AudioCodec
import com.sal7one.tvtestproject.receiver.AudioConfig
import com.sal7one.tvtestproject.receiver.PlaybackMode
import com.sal7one.tvtestproject.receiver.media.AudioPipeline
import com.sal7one.tvtestproject.receiver.protocol.SessionCrypto
import com.sal7one.tvtestproject.receiver.transport.AudioRtpReceiver
import com.sal7one.tvtestproject.receiver.transport.SessionClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** UDP through native ALAC and AudioTrack, with the real Android JCA provider and selector. */
@RunWith(AndroidJUnit4::class)
class RtpAudioPlaybackTest {
    @Test fun reorderedAlacSurvivesWrapFlushAndReplay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val frame = instrumentation.context.assets.open("alac/ramp352.alac").use { it.readBytes() }
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (31 - it).toByte() }
        val encrypted = frame.copyOf()
        Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(frame, 0, frame.size / 16 * 16).copyInto(encrypted)
        }
        val peer = InetAddress.getByName("127.0.0.1")
        val error = AtomicReference<String?>()
        val received = AtomicInteger()
        val clock = SessionClock(PlaybackMode.RESPONSIVE.playoutDelayUs)
        val format = AudioConfig(AudioCodec.ALAC, samplesPerFrame = 352)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            AudioPipeline(context) { error.set(it) }.use { sink ->
                sink.setVolume(-144f)
                assertTrue(sink.configure(format))
                SessionCrypto(key, iv).use { session ->
                    AudioRtpReceiver(peer, format, clock, session::decryptAudioPacket,
                        { error.set(it.toString()) }) { packet, pts ->
                        if (!packet.contentEquals(frame)) error.set("Decrypted frame mismatch")
                        if (!sink.enqueueOwned(packet, pts)) error.set("Rejected packet at $pts")
                        received.incrementAndGet()
                    }.use { receiver ->
                        receiver.start()
                        DatagramSocket(0, peer).use { sender ->
                            repeat(2) { round ->
                                val start = if (round == 0) 0xfffc else 100
                                if (round > 0) receiver.flush(start) { sink.flush() }
                                val baseline = sink.diagnostics
                                // Two packets out of order, one duplicate, and both RTP counters wrap.
                                for (i in intArrayOf(0, 2, 1, 2, 3, 4, 5, 7, 6, 8, 9, 10, 11)) {
                                    val wire = ByteBuffer.allocate(12 + encrypted.size)
                                        .put(0x80.toByte()).put(96).putShort((start + i).toShort())
                                        .putInt(-800 + i * 352).putInt(1).put(encrypted).array()
                                    sender.send(DatagramPacket(wire, wire.size, peer, receiver.dataPort))
                                }
                                val deadline = SystemClock.elapsedRealtime() + 3000
                                while (SystemClock.elapsedRealtime() < deadline && error.get() == null) {
                                    val stats = sink.diagnostics
                                    if (stats.totalPlayedFrames - baseline.totalPlayedFrames +
                                        stats.lateTrimmedFrames - baseline.lateTrimmedFrames >= 12 * 352) break
                                    SystemClock.sleep(5)
                                }
                                val stats = sink.diagnostics
                                assertNull(error.get())
                                assertEquals(12 * (round + 1), received.get())
                                assertEquals(0L, stats.pcmOverflowFrames)
                                val written = stats.totalPcmWrittenFrames - baseline.totalPcmWrittenFrames
                                assertEquals(12L * 352, written + stats.lateTrimmedFrames - baseline.lateTrimmedFrames)
                                assertTrue("AudioTrack failed to advance: $stats", written > 0 &&
                                    stats.totalPlayedFrames - baseline.totalPlayedFrames >= written)
                            }
                        }
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
