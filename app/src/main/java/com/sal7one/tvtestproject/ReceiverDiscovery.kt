package com.sal7one.tvtestproject

import com.sal7one.tvtestproject.receiver.ReceiverAnnouncement
import java.net.Inet4Address
import java.util.concurrent.Executor

/**
 * JmDNS probes and goodbyes can block for seconds. Run them serially off the lifecycle
 * worker, keeping only the latest requested set of network bindings behind an active probe.
 * update, retry, and reads of ready/failure belong to the lifecycle worker.
 */
internal class ReceiverDiscovery(
    private val dnsWorker: Executor,
    private val postToLifecycle: (() -> Unit) -> Unit,
    private val advertise: (Inet4Address, ReceiverAnnouncement) -> AutoCloseable,
    private val publish: () -> Unit,
) {
    private class Target(val server: ReceiverAnnouncement?, val networks: Map<Inet4Address, Long>)
    private class Registration(val server: ReceiverAnnouncement, val network: Long, val handle: AutoCloseable)

    // Each server instance owns its registrations even if a restart gets the same port and keys.
    @Volatile private var target = Target(null, emptyMap())
    private var queued = false
    private val registrations = mutableMapOf<Inet4Address, Registration>() // DNS worker only
    private var advertised = emptySet<Inet4Address>()
    val ready get() = advertised.isNotEmpty()
    var failure: Exception? = null
        private set

    fun update(server: ReceiverAnnouncement?, networks: Map<Inet4Address, Long> = emptyMap()) {
        val previous = target
        if (previous.server === server && previous.networks == networks) return
        // A handoff may reuse an IP while the old socket is still bound to the previous interface.
        advertised = if (previous.server !== server) emptySet() else advertised.filterTo(mutableSetOf()) {
            previous.networks[it] == networks[it]
        }
        failure = null
        request(Target(server, networks.toMap()))
    }

    fun retry() {
        if (failure != null) request(target)
    }

    @Synchronized private fun request(next: Target) {
        target = next
        if (queued) return
        queued = true
        dnsWorker.execute {
            val latest = synchronized(this) {
                queued = false
                target
            }
            reconcile(latest)
        }
    }

    private fun reconcile(next: Target) {
        var error: Exception? = null
        val iterator = registrations.iterator()
        while (iterator.hasNext()) {
            if (target !== next) return
            val (address, active) = iterator.next()
            if (active.server !== next.server || active.network != next.networks[address]) {
                iterator.remove()
                try { active.handle.close() } catch (e: Exception) { error = e }
            }
        }
        val server = next.server ?: return
        for ((address, network) in next.networks) {
            if (target !== next) return
            if (address in registrations) continue
            try {
                registrations[address] = Registration(server, network, advertise(address, server))
            } catch (e: Exception) {
                error = e
            }
        }
        val addresses = registrations.keys.toSet()
        postToLifecycle {
            if (target === next) {
                advertised = addresses
                failure = error
                publish()
            }
        }
    }
}
