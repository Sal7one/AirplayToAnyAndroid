package com.sal7one.tvtestproject

import com.sal7one.tvtestproject.receiver.ReceiverAnnouncement
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor

class ReceiverDiscoveryTest {
    private val server = ReceiverAnnouncement("TV", "device", "id", "key", 1, 7000)
    private val wifi = InetAddress.getByName("192.0.2.1") as Inet4Address
    private val ethernet = InetAddress.getByName("192.0.2.2") as Inet4Address
    private val dns = ArrayDeque<Runnable>()
    private val lifecycle = ArrayDeque<() -> Unit>()
    private val opened = mutableListOf<Inet4Address>()
    private val closed = mutableListOf<Inet4Address>()
    private var failures = emptySet<Inet4Address>()
    private var duringOpen: (() -> Unit)? = null
    private var publications = 0
    private val discovery = ReceiverDiscovery(
        Executor { dns.addLast(it) },
        { lifecycle.addLast(it) },
        { address, _ ->
            if (address in failures) throw IOException("No interface")
            opened += address
            duringOpen?.invoke()
            AutoCloseable { closed += address }
        },
        { publications++ },
    )

    private fun drain() {
        while (dns.isNotEmpty()) dns.removeFirst().run()
        while (lifecycle.isNotEmpty()) lifecycle.removeFirst().invoke()
    }

    @Test fun rapidlyChangingLinksCoalesceWithoutBlockingLifecycle() {
        repeat(100) { discovery.update(server, mapOf(wifi to it.toLong())) }
        discovery.update(server, mapOf(ethernet to 200L))
        assertEquals(1, dns.size)
        assertTrue(opened.isEmpty())
        assertFalse(discovery.ready)

        drain()
        assertTrue(discovery.ready)
        assertEquals(listOf(ethernet), opened)
        assertEquals(1, publications)
        discovery.update(server, mapOf(ethernet to 200L))
        discovery.retry()
        assertTrue(dns.isEmpty())
    }

    @Test fun networkReplacementRebindsOnlyChangedInterfaceEvenWhenIpIsReused() {
        discovery.update(server, mapOf(wifi to 1L, ethernet to 2L))
        drain()
        discovery.update(server, mapOf(wifi to 3L, ethernet to 2L))
        assertTrue(discovery.ready)
        drain()
        assertEquals(listOf(wifi, ethernet, wifi), opened)
        assertEquals(listOf(wifi), closed)

        discovery.update(server, emptyMap())
        assertFalse(discovery.ready)
        drain()
        assertEquals(opened.size, closed.size)
    }

    @Test fun stopDuringProbeSkipsOtherInterfacesAndClosesUnpublishedRegistration() {
        duringOpen = { discovery.update(null) }
        discovery.update(server, mapOf(wifi to 1L, ethernet to 2L))
        drain()
        assertEquals(listOf(wifi), opened)
        assertEquals(opened, closed)
        assertFalse(discovery.ready)
        assertEquals(0, publications)
    }

    @Test fun restartWithIdenticalAnnouncementIgnoresLateReadyOfPreviousGeneration() {
        discovery.update(server, mapOf(wifi to 1L))
        dns.removeFirst().run()
        discovery.update(null)
        discovery.update(server.copy(), mapOf(wifi to 1L))
        lifecycle.removeFirst().invoke()
        assertFalse(discovery.ready)
        assertEquals(0, publications)
        drain()
        assertTrue(discovery.ready)
        assertEquals(listOf(wifi, wifi), opened)
        assertEquals(listOf(wifi), closed)
        assertEquals(1, publications)
    }

    @Test fun retriesOnlyFailedNetworksAndPreservesReadyOnHealthyInterface() {
        failures = setOf(wifi)
        discovery.update(server, mapOf(wifi to 1L, ethernet to 2L))
        drain()
        assertTrue(discovery.ready)
        assertTrue(discovery.failure is IOException)
        assertEquals(listOf(ethernet), opened)
        failures = emptySet()
        discovery.retry()
        drain()
        assertNull(discovery.failure)
        assertEquals(listOf(ethernet, wifi), opened)
        assertTrue(closed.isEmpty())
    }

    @Test fun lostNetworkClearsFailureAndCancelsPendingRetry() {
        failures = setOf(wifi)
        discovery.update(server, mapOf(wifi to 1L))
        drain()
        assertFalse(discovery.ready)
        assertTrue(discovery.failure is IOException)
        failures = emptySet()
        discovery.retry()
        discovery.update(server, emptyMap())
        drain()
        assertNull(discovery.failure)
        assertFalse(discovery.ready)
        assertTrue(opened.isEmpty())
        discovery.retry()
        assertTrue(dns.isEmpty())
    }
}
