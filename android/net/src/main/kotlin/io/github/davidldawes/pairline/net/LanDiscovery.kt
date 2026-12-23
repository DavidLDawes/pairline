// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.annotation.TargetApi
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch

/** A paired peer seen on the local network, with addresses to try in order. */
class Nearby(val publicKey: ByteArray, val endpoints: List<Endpoint>)

/**
 * Finds paired phones on the local network with DNS-SD, and lets them find
 * this one. The advert carries only a random name and the discovery tags
 * (see docs/protocol.md), and both change every window.
 */
class LanDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)

    /**
     * Advertise [port] and watch for peers until cancelled. Each value from
     * [tags] re-registers under a new name. [onChange] gets every paired peer
     * currently seen, each time that changes.
     */
    suspend fun run(port: Int, tags: Flow<DiscoveryTags>, onChange: (List<Nearby>) -> Unit): Nothing = coroutineScope {
        val events = Channel<Event>(Channel.UNLIMITED)
        val shared = tags.shareIn(this, SharingStarted.Eagerly, replay = 1)
        launch { shared.collectLatest { advertise(port, it, events) } }
        launch { shared.collect { events.send(Event.NewTags(it)) } }
        launch { browse(events) }
        Tracker(this, events, onChange).run()
    }

    private suspend fun advertise(port: Int, tags: DiscoveryTags, events: SendChannel<Event>): Nothing {
        while (true) {
            val info = NsdServiceInfo().apply {
                serviceName = "pairline-" + ByteArray(4).also(random::nextBytes).toHex()
                serviceType = DiscoveryTags.SERVICE_TYPE
                setPort(port)
                tags.attributes().forEach { (key, value) -> setAttribute(key, value) }
            }
            val failed = CompletableDeferred<Int>()
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    events.trySend(Event.Registered(info.serviceName))
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                    failed.complete(code)
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }
            if (start("advertise") { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }) {
                try {
                    Log.w(TAG, "could not advertise (error ${failed.await()})")
                } finally {
                    if (!failed.isCompleted) start("stop advertising") { nsd.unregisterService(listener) }
                }
            }
            delay(RETRY_MS)
        }
    }

    private suspend fun browse(events: SendChannel<Event>): Nothing {
        while (true) {
            val failed = CompletableDeferred<Int>()
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    events.trySend(Event.Found(info))
                }

                override fun onServiceLost(info: NsdServiceInfo) {
                    events.trySend(Event.Lost(info.serviceName))
                }

                override fun onStartDiscoveryFailed(type: String, code: Int) {
                    failed.complete(code)
                }

                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
            }
            val started = start("search") {
                nsd.discoverServices(DiscoveryTags.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
            if (started) {
                try {
                    Log.w(TAG, "could not search (error ${failed.await()})")
                } finally {
                    if (!failed.isCompleted) start("stop searching") { nsd.stopServiceDiscovery(listener) }
                }
            }
            delay(RETRY_MS)
        }
    }

    /** Call into NsdManager, which throws for a missing permission and similar. */
    private inline fun start(what: String, call: () -> Unit): Boolean = try {
        call()
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "could not $what", e)
        false
    }

    private sealed interface Event {
        class Registered(val name: String) : Event
        class Found(val info: NsdServiceInfo) : Event
        class Lost(val name: String) : Event
        class Resolved(val name: String, val attributes: Map<String, ByteArray?>, val addresses: List<InetAddress>, val port: Int) : Event
        class ResolveFailed(val name: String) : Event
        class NewTags(val tags: DiscoveryTags) : Event
    }

    private class Service(val info: NsdServiceInfo) {
        var tags: List<String> = emptyList()
        var endpoints: List<Endpoint> = emptyList()
        var peer: ByteArray? = null
        var failures = 0
    }

    /** Owns all discovery state; runs on one coroutine, fed by NSD's callbacks. */
    private inner class Tracker(
        private val scope: CoroutineScope,
        private val events: Channel<Event>,
        private val onChange: (List<Nearby>) -> Unit,
    ) {
        private var ownName: String? = null
        private var tags: DiscoveryTags? = null
        private val services = mutableMapOf<String, Service>()
        private val queue = ResolveQueue()
        private var resolving: String? = null
        private var resolveTimeout: Job? = null
        private var callback: Any? = null
        private var published: Map<String, List<Endpoint>> = emptyMap()

        suspend fun run(): Nothing {
            try {
                for (event in events) handle(event)
                error("discovery events ended")
            } finally {
                stopResolving()
            }
        }

        private fun handle(event: Event) {
            when (event) {
                is Event.Registered -> {
                    ownName = event.name
                    forget(event.name)
                }
                is Event.Found -> {
                    val name = event.info.serviceName
                    if (name == ownName || name in services) return
                    if (services.size >= MAX_SERVICES) {
                        // The oldest that is no paired phone. A real one advertises
                        // under a new name within ten minutes.
                        val oldest = services.entries.firstOrNull { it.value.peer == null && it.key != resolving } ?: return
                        services.remove(oldest.key)
                        queue.remove(oldest.key)
                    }
                    services[name] = Service(event.info)
                    queue.add(name)
                }
                is Event.Lost -> forget(event.name)
                is Event.Resolved -> {
                    if (event.name != resolving) return
                    finishResolving()
                    val service = services[event.name] ?: return
                    service.tags = DiscoveryTags.parse(event.attributes)
                    service.endpoints = endpoints(event.addresses, event.port)
                    service.peer = tags?.match(service.tags)
                }
                is Event.ResolveFailed -> {
                    if (event.name != resolving) return
                    finishResolving()
                    // NSD often fails once and then works.
                    val service = services[event.name] ?: return
                    if (++service.failures < MAX_RESOLVE_ATTEMPTS) queue.retry(event.name)
                }
                is Event.NewTags -> {
                    tags = event.tags
                    for (service in services.values) service.peer = event.tags.match(service.tags)
                }
            }
            resolveNext()
            publish()
        }

        private fun forget(name: String) {
            services.remove(name)
            queue.remove(name)
            if (resolving == name) finishResolving()
        }

        /** One resolve at a time: older Android versions reject a second. */
        private fun resolveNext() {
            if (resolving != null) return
            val name = queue.next() ?: return
            val info = services[name]?.info ?: return resolveNext()
            resolving = name
            resolveTimeout = scope.launch {
                delay(RESOLVE_TIMEOUT_MS)
                events.send(Event.ResolveFailed(name))
            }
            val started = start("resolve a service") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) resolveNew(name, info) else resolveOld(name, info)
            }
            if (!started) events.trySend(Event.ResolveFailed(name))
        }

        @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private fun resolveNew(name: String, info: NsdServiceInfo) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    // The first update can come before any address is known.
                    if (info.hostAddresses.isNotEmpty()) {
                        events.trySend(Event.Resolved(name, info.attributes, info.hostAddresses, info.port))
                    }
                }

                override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                    events.trySend(Event.ResolveFailed(name))
                }

                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            callback = cb
            nsd.registerServiceInfoCallback(info, Runnable::run, cb)
        }

        @Suppress("DEPRECATION")
        private fun resolveOld(name: String, info: NsdServiceInfo) {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    events.trySend(Event.Resolved(name, info.attributes, listOfNotNull(info.host), info.port))
                }

                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    events.trySend(Event.ResolveFailed(name))
                }
            })
        }

        private fun finishResolving() {
            stopResolving()
            resolving = null
        }

        private fun stopResolving() {
            resolveTimeout?.cancel()
            resolveTimeout = null
            val cb = callback ?: return
            callback = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                start("stop resolving") { nsd.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) }
            }
        }

        private fun publish() {
            val now = LinkedHashMap<String, List<Endpoint>>()
            val keys = HashMap<String, ByteArray>()
            for (service in services.values) {
                val peer = service.peer ?: continue
                if (service.endpoints.isEmpty()) continue
                val hex = peer.toHex()
                keys[hex] = peer
                // A peer briefly has two adverts when it rotates; keep both sets of addresses.
                now[hex] = (now[hex].orEmpty() + service.endpoints).distinct()
            }
            if (now == published) return
            published = now
            onChange(now.map { (hex, endpoints) -> Nearby(keys.getValue(hex), endpoints) })
        }
    }

    private companion object {
        const val TAG = "LanDiscovery"
        const val RETRY_MS = 30_000L
        const val RESOLVE_TIMEOUT_MS = 5_000L
        const val MAX_RESOLVE_ATTEMPTS = 3

        /** Adverts to remember, so that false ones can't fill the memory. */
        const val MAX_SERVICES = 256
        val random = SecureRandom()

        /** IPv4 first; link-local IPv6 needs an interface, which an Endpoint can't carry. */
        fun endpoints(addresses: List<InetAddress>, port: Int): List<Endpoint> = addresses
            .filterNot { it.isLoopbackAddress || it.isAnyLocalAddress || (it is Inet6Address && it.isLinkLocalAddress) }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .distinct()
            .map { Endpoint(it, port) }
    }
}
