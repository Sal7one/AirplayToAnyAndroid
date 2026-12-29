package com.sal7one.tvtestproject.receiver.transport

import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class TimingReceiverTest {
    @Test fun waitsUntilTheRequestDeadlineWithoutIdlePollingOrInfiniteTimeouts() {
        assertEquals(3_000, TimingReceiver.receiveTimeoutMs(3_000_000))
        assertEquals(250, TimingReceiver.receiveTimeoutMs(249_001))
        assertEquals(1, TimingReceiver.receiveTimeoutMs(1))
        assertEquals(1, TimingReceiver.receiveTimeoutMs(0))
        assertEquals(1, TimingReceiver.receiveTimeoutMs(-1))
    }

    @Test fun invalidReplyCannotConsumeTheOutstandingRequestAndCloseUnblocksReceive() {
        val address = InetAddress.getLoopbackAddress()
        val clock = SessionClock(monotonicNanos = { 1_000_000_000L }, wallMillis = { 1000L })
        DatagramSocket(0, address).use { peer ->
            peer.soTimeout = 3000
            val receiver = TimingReceiver(address, peer.localPort, clock)
            fun receive(): RaopTimingPacket {
                val packet = DatagramPacket(ByteArray(128), 128)
                peer.receive(packet)
                return checkNotNull(RaopTimingPacket.parse(packet.data, packet.length))
            }
            fun send(bytes: ByteArray) = peer.send(DatagramPacket(bytes, bytes.size, address, receiver.port))

            receiver.use {
                receiver.start()
                val request = receive()
                val remote = SessionClock.ntpFromUnixUs(500_000)
                send(RaopTimingPacket.reply(request, 0L, remote))
                send(RaopTimingPacket.reply(request, remote, remote))
                // Reading the response to a later probe synchronizes with the worker.
                send(RaopTimingPacket.request(1234L))
                assertEquals(1234L, receive().originate)
                assertEquals(1_000_000L, clock.remoteNtpToLocalUs(remote))
            }
            receiver.close()
            assertNull(receiver.failure)
        }
    }

    @Test fun requestUsesUxPlayNtpLayoutAndBigEndianTimestamp() {
        val transmit = 0x0102030405060708L
        val request = RaopTimingPacket.request(transmit)
        assertEquals(32, request.size)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xd2.toByte(), 0, 7), request.copyOfRange(0, 4))
        assertArrayEquals(ByteArray(20), request.copyOfRange(4, 24))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), request.copyOfRange(24, 32))
        val parsed = RaopTimingPacket.parse(request)!!
        assertTrue(parsed.isRequest)
        assertEquals(transmit, parsed.transmit)
        assertEquals(7, parsed.sequence)
    }

    @Test fun responseIsRealNtpWithSeparateOriginReceiveAndTransmit() {
        val request = RaopTimingPacket.parse(RaopTimingPacket.request(1234))!!
        val reply = RaopTimingPacket.reply(request, 2345, 3456)
        assertEquals(0xd3, reply[1].toInt() and 0xff)
        val parsed = RaopTimingPacket.parse(reply)!!
        assertFalse(parsed.isRequest)
        assertEquals(request.sequence, parsed.sequence)
        assertEquals(1234L, parsed.originate)
        assertEquals(2345L, parsed.receive)
        assertEquals(3456L, parsed.transmit)
        assertFalse(reply.contentEquals(RaopTimingPacket.request(1234)))
    }

    @Test fun requestCanCarryPreviousTimingReferences() {
        val parsed = RaopTimingPacket.parse(RaopTimingPacket.request(1234, 2345, 3456))!!
        assertEquals(2345L, parsed.originate)
        assertEquals(3456L, parsed.receive)
    }

    @Test fun rejectsWrongTypesVersionsTruncationAndZeroTransmit() {
        val valid = RaopTimingPacket.request(1234)
        assertNull(RaopTimingPacket.parse(valid, 31))
        assertNull(RaopTimingPacket.parse(valid, 33))
        assertNull(RaopTimingPacket.parse(valid.copyOf().also { it[0] = 0x90.toByte() }))
        assertNull(RaopTimingPacket.parse(valid.copyOf().also { it[1] = 0xd4.toByte() }))
        assertNull(RaopTimingPacket.parse(valid.copyOf().also { it.fill(0, 24, 32); it[1] = 0xd3.toByte() }))
        assertNull(RaopTimingPacket.parse(valid.copyOf(129)))
    }

    @Test fun acceptsZeroTimestampRequestAndGeneratesRealTimingReply() {
        val request = RaopTimingPacket.parse(RaopTimingPacket.request(0))!!
        val response = RaopTimingPacket.parse(RaopTimingPacket.reply(request, 4567, 5678))!!
        assertFalse(response.isRequest)
        assertEquals(0L, response.originate)
        assertEquals(4567L, response.receive)
        assertEquals(5678L, response.transmit)
    }
}
