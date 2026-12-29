package com.sal7one.tvtestproject

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sal7one.tvtestproject.receiver.media.NativeAlacDecoder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlacOutputTest {
    @Test fun reusableOutputReportsOnlyValidPcmAndSurvivesMalformedPackets() {
        NativeAlacDecoder(44_100, 2, 4096).use { decoder ->
            val output = ByteArray(4096 * 4)
            for (name in listOf("ramp4096", "ramp352", "noise352", "ramp4096")) {
                val packet = alacBoundaryAsset("$name.alac")
                val expected = alacBoundaryAsset("$name.pcm")
                val size = decoder.decodeInto(packet, output)
                assertEquals(expected.size, size)
                assertArrayEquals(expected, output.copyOf(size))
                val saved = output.copyOf()
                assertThrows(IllegalArgumentException::class.java) {
                    decoder.decodeInto(packet.copyOf(1), output)
                }
                assertArrayEquals(saved, output)
            }
        }
    }

    @Test fun nativeOutputBoundsAndHandleChecksPrecedeWrites() {
        val packet = alacBoundaryAsset("ramp352.alac")
        withAlacJni { session ->
            for (bad in listOf(null, ByteArray(0), ByteArray(1407), ByteArray(1409))) {
                assertThrows(IllegalArgumentException::class.java) {
                    session.call("nativeDecodeInto", session.handle, packet, bad)
                }
            }
            val output = ByteArray(1408)
            assertThrows(IllegalStateException::class.java) {
                session.call("nativeDecodeInto", 0L, packet, output)
            }
            assertEquals(1408, session.call("nativeDecodeInto", session.handle, packet, output))
            assertArrayEquals(alacBoundaryAsset("ramp352.pcm"), output)
        }
    }
}
