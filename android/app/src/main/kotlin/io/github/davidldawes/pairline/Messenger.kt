// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.app.Application
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.location.LocationManagerCompat
import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.WifiHotspot
import io.github.davidldawes.pairline.core.deviceId
import io.github.davidldawes.pairline.core.isInviteAddress
import io.github.davidldawes.pairline.core.parseInvite
import io.github.davidldawes.pairline.core.isInternetAddress
import io.github.davidldawes.pairline.data.FileState
import io.github.davidldawes.pairline.data.IdentityStore
import io.github.davidldawes.pairline.data.PairlineStore
import io.github.davidldawes.pairline.net.DiscoveryTags
import io.github.davidldawes.pairline.net.Endpoint
import io.github.davidldawes.pairline.net.FileExchange
import io.github.davidldawes.pairline.net.FileLedger
import io.github.davidldawes.pairline.net.FileOffer
import io.github.davidldawes.pairline.net.FileSpool
import io.github.davidldawes.pairline.net.OfferStatus
import io.github.davidldawes.pairline.net.PairingStep
import io.github.davidldawes.pairline.net.StoredIncoming
import io.github.davidldawes.pairline.net.HostUnreachable
import io.github.davidldawes.pairline.net.HostedHotspot
import io.github.davidldawes.pairline.net.JoinedHotspot
import io.github.davidldawes.pairline.net.LanDiscovery
import io.github.davidldawes.pairline.net.LocalDevice
import io.github.davidldawes.pairline.net.Nearby
import io.github.davidldawes.pairline.net.NewPeer
import io.github.davidldawes.pairline.net.PeerConnection
import io.github.davidldawes.pairline.net.PeerEvent
import io.github.davidldawes.pairline.net.PeerSecret
import io.github.davidldawes.pairline.net.SessionListener
import io.github.davidldawes.pairline.net.discoveryWindows
import io.github.davidldawes.pairline.net.hostPairing
import io.github.davidldawes.pairline.net.ClosedByPeer
import io.github.davidldawes.pairline.net.InternetHost
import io.github.davidldawes.pairline.net.LocalNetworks
import io.github.davidldawes.pairline.net.Allowance
import io.github.davidldawes.pairline.net.joinPairing
import io.github.davidldawes.pairline.net.lanAddresses
import io.github.davidldawes.pairline.net.nameServers
import io.github.davidldawes.pairline.net.newMessageId
import io.github.davidldawes.pairline.net.safeFileName
import io.github.davidldawes.pairline.net.withServer
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * One paired phone and its newest text. [key] is its public key in hex;
 * [lastAtMs] is when the newest text was sent, by its sender's clock.
 */
data class PeerRow(
    val key: String,
    val name: String,
    val deviceId: String,
    val lastBody: String? = null,
    val lastMine: Boolean = false,
    val lastAtMs: Long? = null,
    /** The newest message is a file, and [lastBody] its name. */
    val lastFile: Boolean = false,
    val unread: Int = 0,
    /** Files from this phone are accepted without asking. */
    val autoAcceptFiles: Boolean = false,
    /** Stay connected to this phone while this one is locked, at some cost in battery. */
    val stayConnected: Boolean = true,
    /** Take files from this phone at all. */
    val allowFilesIn: Boolean = true,
    /** That phone takes no files from this one. */
    val refusesFiles: Boolean = false,
    /** The name to offer when renaming: [name] without a device ID added to tell two apart. */
    val plainName: String = name,
    /** That phone deleted the pairing; the chat can be read but not continued. */
    val unpaired: Boolean = false,
)

/**
 * One text or file. [id] rises in the order they were stored on this phone;
 * [messageId] is the sender's ID, in hex. [body] is a file's name.
 */
data class ChatLine(
    val id: Long,
    val messageId: String,
    val body: String,
    val mine: Boolean,
    val delivered: Boolean,
    val sentAtMs: Long,
    val file: FileLine? = null,
)

/**
 * A file's details. [state] is one of [FileState]; [progress] is the bytes
 * moved so far while it is moving. [path] is where it can be opened from, once
 * it is whole on this phone.
 */
data class FileLine(
    val size: Long,
    val mimeType: String,
    val state: Int,
    val error: String?,
    val progress: Long?,
    val path: File?,
)

sealed interface PairingState {
    data object Idle : PairingState
    data class Busy(val doing: String = "Connecting…") : PairingState

    /** Joiner: camera on. [hint] replaces the usual instructions. */
    data class Scanning(val hint: String? = null) : PairingState

    /** Joiner before Android 10: the user joins the host's hotspot in Settings. */
    data class JoinWifi(val ssid: String, val passphrase: String) : PairingState {
        /** Without the password. */
        override fun toString() = "JoinWifi"
    }

    /** Host: showing [uri] as a QR code until someone joins, over its hotspot if [hotspot]. */
    data class Inviting(val uri: String, val hotspot: Boolean = false) : PairingState

    /** Host: the user must accept or decline. */
    data class Deciding(val name: String, val code: String) : PairingState

    /** Joiner: the user must say whether the host shows the same code. */
    data class Comparing(val name: String, val code: String) : PairingState

    /** Joiner: waiting for the host's user. */
    data class Waiting(val name: String, val code: String) : PairingState
}

/** A hotspot that links this phone to one the Wi-Fi keeps it apart from. */
sealed interface HotspotState {
    /** This phone runs it. */
    data object Hosting : HotspotState

    /** This phone joined the one [host] runs. */
    data class Joined(val host: String) : HotspotState
}

/**
 * PROTOTYPE: connections over the internet are on. [address] is this phone's,
 * null while starting; [relay] is the server it can be reached through, null
 * until there is one. [routes] tells how each connection over the internet
 * travels, by the peer's name.
 */
data class InternetState(
    val address: String? = null,
    val relay: String? = null,
    val routes: Map<String, String> = emptyMap(),
)

data class UiState(
    val deviceId: String? = null,
    val lanAddresses: List<String> = emptyList(),
    /** Null while not listening. */
    val port: Int? = null,
    /** Newest conversation first. */
    val peers: List<PeerRow> = emptyList(),
    /** [peers] has been read from the database at least once. */
    val peersLoaded: Boolean = false,
    val pairing: PairingState = PairingState.Idle,
    val hotspot: HotspotState? = null,
    /** Null while off. */
    val internet: InternetState? = null,
    val connecting: Set<String> = emptySet(),
    val connected: Set<String> = emptySet(),
    /** Paired phones seen on this network. */
    val nearby: Set<String> = emptySet(),
    /** Phones whose users disconnected from this one; not tried until they are seen again or the user connects. */
    val refusedBy: Set<String> = emptySet(),
    val notice: String? = null,
    /** A phone just paired, whose chat should open; see [Messenger.openedPaired]. */
    val justPaired: String? = null,
)

/**
 * Pairline's state and work for the whole app: paired phones, pairing,
 * connections, discovery, texts and files. One per process ([get]), so that
 * connections outlive the screens: [MessagingService] keeps the process
 * alive while any are open. Everything here runs on the main thread; the net
 * module moves I/O off it.
 */
class Messenger private constructor(private val application: Application) {
    /** Lives as long as the process. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val identities = IdentityStore(application)
    private val store = PairlineStore.get(application)
    private val device = LocalDevice(
        PeerHello(displayName = cleanName(deviceName()), deviceModel = Build.MODEL, protocolVersion = 1u),
        ::loadIdentity,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val spool = FileSpool(File(application.filesDir, "files"))

    /** Bytes moved so far of each file moving now, by hex ID. */
    private val progress = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val progressAt = ConcurrentHashMap<String, Long>()
    private val ledger = Ledger()

    val notifications = Notifications(application)

    /** The app is on screen, and which chat, if any. */
    private var onScreen = false
    private var openChat: String? = null

    /** Connections go only over Wi-Fi, Ethernet or a hotspot. */
    private val networks = LocalNetworks(application) {
        hosted?.addresses.orEmpty() + joined?.addresses.orEmpty()
    }

    /** When the user last asked to connect to each peer, to tell them if it refuses. */
    private val askedAt = mutableMapOf<String, Long>()

    /** How much each peer may still store here before it has to slow down; kept across connections. */
    private val allowances = ConcurrentHashMap<String, Allowance>()

    /** When the user was last told that this phone is too full for messages. */
    @Volatile private var spaceWarnedAt: Long? = null

    /** The file exchange on each live connection, by peer. */
    private val exchanges = mutableMapOf<String, FileExchange>()

    private val discovery = LanDiscovery(application)
    private var ownPublicKey: ByteArray? = null
    private val connections = mutableMapOf<String, PeerConnection>()
    private val attachedAt = mutableMapOf<String, Long>()
    private var nearby: Map<String, List<Endpoint>> = emptyMap()

    /** What discovery sees now, and where a hotspot's invite said its host is; both make [nearby]. */
    private var discovered: List<Nearby> = emptyList()
    private val invited = mutableMapOf<String, List<Endpoint>>()

    /** The hotspot this phone runs, or the one it joined. [networks] reads them on other threads. */
    @Volatile private var hosted: HostedHotspot? = null
    @Volatile private var joined: JoinedHotspot? = null
    private var joinedByHand: CompletableDeferred<Unit>? = null
    private val autoConnects = mutableMapOf<String, Job>()

    /** Peers the user disconnected; not reconnected until they are seen again or the user connects. */
    private val held = mutableSetOf<String>()
    private var listening: Job? = null
    private var internet: InternetHost? = null
    private var internetJob: Job? = null
    private var pairing: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null

    /** The phone the current pairing stored, and whether it had a chat here already. */
    private var saved: Saved? = null
    private class Saved(val key: ByteArray, val existed: Boolean)

    init {
        scope.launch {
            lanAddresses(application).collect { found ->
                _state.update { it.copy(lanAddresses = found) }
                // After joining by hand, only the address tells that this phone has left.
                if (joined == null) forgetInvited()
            }
        }
        attempt("Could not load this phone's identity") {
            val id = withContext(Dispatchers.IO) {
                val identity = loadIdentity()
                identity.privateKey.fill(0)
                ownPublicKey = identity.publicKey
                deviceId(identity.publicKey).toHex()
            }
            _state.update { it.copy(deviceId = id) }
        }
        scope.launch {
            state.map { it.connected.isNotEmpty() }.distinctUntilChanged().collect { if (it) keepRunning() }
        }
        attempt("Could not load the chats") {
            store.conversations().collect { found ->
                val shared = found.groupingBy { it.displayName }.eachCount().filterValues { it > 1 }.keys
                val peers = found.map {
                    val id = deviceId(it.publicKey).toHex().take(8)
                    // Two phones of the same model would otherwise look the same.
                    val name = if (it.displayName in shared) "${it.displayName} ($id)" else it.displayName
                    PeerRow(
                        it.publicKey.toHex(), name, id, it.lastBody, it.lastOutgoing, it.lastAtMs, it.lastFile,
                        it.unread, it.autoAcceptFiles, it.stayConnected, it.allowFilesIn, it.refusesFiles, it.displayName,
                        it.unpaired,
                    )
                }
                _state.update { it.copy(peers = peers, peersLoaded = true) }
            }
        }
    }

    // ---------- foreground and background ----------

    /**
     * Call from the activity's onStart and onStop, but not for a stop that
     * only restarts it, as for rotation.
     */
    fun onScreen(visible: Boolean) {
        onScreen = visible
        if (visible) {
            openChat?.let(notifications::clear)
            keepRunning()
        } else if (state.value.pairing is PairingState.Inviting) {
            hideInvite()
        }
    }

    /** Nobody should be scanning a code that isn't on screen, so stop answering it. */
    private fun hideInvite() {
        cancelPairing()
        notify("The code stopped working because Pairline left the screen. Show a new one.")
    }

    /** A chat is on screen, so its texts need no notification. */
    fun chatOpened(key: String) {
        openChat = key
        notifications.clear(key)
    }

    fun chatClosed(key: String) {
        if (openChat == key) openChat = null
    }

    /**
     * While any peer is connected, run [MessagingService], which keeps the
     * process and so the connections alive in the background. Android lets
     * only an app on screen start it; it stops itself.
     */
    private fun keepRunning() {
        if (onScreen && state.value.connected.isNotEmpty()) MessagingService.start(application)
    }

    /** Close every connection, and don't reconnect until the user asks or the peers are seen again. */
    fun disconnectAll() {
        held += connections.keys
        connections.values.toList().forEach { leave(it) }
    }

    /** Close, telling the other phone this one's user disconnected, so it stops trying. */
    private fun leave(connection: PeerConnection) {
        scope.launch { connection.leave(PeerConnection.DISCONNECTED) }
    }

    /** Tell the user about something new from [peer], unless its chat is on screen. */
    private suspend fun announce(peer: ByteArray, line: String) = withContext(Dispatchers.Main.immediate) {
        val key = peer.toHex()
        if (onScreen && openChat == key) return@withContext
        val name = state.value.peers.find { it.key == key }?.name ?: "A paired phone"
        notifications.message(key, name, line)
    }

    // ---------- listening ----------

    /**
     * Accept paired phones, and find them on the local network and connect.
     * Call while the app is in the foreground.
     */
    fun startListening() {
        if (listening?.isActive == true) return
        listening = attempt("Stopped listening") {
            try {
                withServer(DEFAULT_PORT) { server ->
                    _state.update { it.copy(port = server.localPort) }
                    coroutineScope {
                        launch { SessionListener(device, store, networks).run(server, ::attach) }
                        launch { discover(server.localPort) }
                    }
                }
            } finally {
                _state.update { it.copy(port = null) }
                onNearby(emptyList())
            }
        }
    }

    private suspend fun discover(port: Int) {
        val own = device.publicKey()
        // New tags every window, and whenever a pairing is added, replaced or
        // ended. The peers table changes for other reasons too, such as reading
        // a chat; advertising anew then would show that activity to the network.
        val tags = combine(store.peers(), discoveryWindows()) { _, window -> window }.map { window ->
            val peers = store.peerSecrets()
            try {
                DiscoveryTags.build(own, peers.map { PeerSecret(it.publicKey, it.pairSecret) }, window)
            } finally {
                peers.forEach { it.pairSecret.fill(0) }
            }
        }.distinctUntilChanged { a, b -> a.sameAs(b) }
        discovery.run(port, tags, ::onNearby)
    }

    private fun onNearby(found: List<Nearby>) {
        discovered = found
        refreshNearby()
    }

    private fun refreshNearby() {
        // An invite's address counts only while listening, as discovery does.
        val known = if (state.value.port != null) invited else emptyMap()
        nearby = known + discovered.associate { it.publicKey.toHex() to it.endpoints + known[it.publicKey.toHex()].orEmpty() }
        _state.update { it.copy(nearby = nearby.keys, refusedBy = it.refusedBy intersect nearby.keys) }
        held.retainAll(nearby.keys)
        autoConnects.entries.removeAll { (key, job) -> (key !in nearby).also { gone -> if (gone) job.cancel() } }
        for (key in nearby.keys) {
            if (autoConnects[key]?.isActive != true) autoConnects[key] = scope.launch { autoConnect(key) }
        }
    }

    /**
     * Keep a connection to a peer while it is in sight. The phone with the
     * lower device ID connects; the other waits a little first, in case
     * discovery works only one way (see docs/design.md).
     */
    private suspend fun autoConnect(key: String) {
        val own = ownPublicKey ?: return
        val goFirst = lowerId(own, key.hexToBytes())
        var failures = 0
        while (true) {
            state.first { key !in it.connected && key !in it.connecting }
            if (key in held || key in state.value.refusedBy) {
                delay(1_000)
                continue
            }
            delay(retryDelay(failures) + if (goFirst) 0 else ONE_WAY_GRACE_MS)
            val now = state.value
            if (key in held || key in now.refusedBy || key in now.connected || key in now.connecting) continue
            val endpoints = nearby[key] ?: return
            failures = if (tryOpen(key, endpoints)) 0 else failures + 1
        }
    }

    /** Connect without telling the user about failures; [autoConnect] retries. */
    private suspend fun tryOpen(key: String, endpoints: List<Endpoint>): Boolean = try {
        open(key, endpoints)
        true
    } catch (_: IOException) {
        false
    } catch (_: CoreException) {
        false
    }

    private suspend fun open(key: String, endpoints: List<Endpoint>) = opening(key) { publicKey, secret, nextNumber ->
        PeerConnection.open(endpoints, device, publicKey, secret, nextNumber, networks)
    }

    private suspend fun opening(
        key: String,
        connect: suspend (publicKey: ByteArray, secret: ByteArray, nextNumber: suspend () -> Long) -> PeerConnection,
    ) {
        _state.update { it.copy(connecting = it.connecting + key) }
        try {
            val publicKey = key.hexToBytes()
            val secret = store.findPairSecret(publicKey) ?: throw IOException("this phone is no longer paired")
            try {
                val nextNumber = suspend {
                    store.nextSession(publicKey) ?: throw IOException("this phone is no longer paired")
                }
                attach(connect(publicKey, secret, nextNumber))
            } finally {
                secret.fill(0)
            }
        } finally {
            _state.update { it.copy(connecting = it.connecting - key) }
        }
    }

    // ---------- internet (prototype) ----------

    /**
     * Go on the internet, or leave it and end the connections over it. Off
     * until the user asks, every time the app starts: the relay servers are
     * someone else's and see this phone's IP address.
     */
    fun useInternet(on: Boolean) {
        val before = internetJob
        before?.cancel()
        internetJob = null
        if (!on) {
            _state.update { it.copy(internet = null) }
            return
        }
        _state.update { it.copy(internet = InternetState()) }
        internetJob = attempt("Internet connections stopped") {
            before?.join()
            try {
                coroutineScope {
                    nameServers(application).collect { servers ->
                        internet?.let {
                            it.networkChanged(servers)
                            return@collect
                        }
                        val host = InternetHost.start(device, servers)
                        internet = host
                        launch { SessionListener(device, store).run(host, ::attach) }
                        launch { watchInternet(host) }
                    }
                }
            } finally {
                internet?.close()
                internet = null
                // Unless the user has turned it off and on again.
                if (internetJob === currentCoroutineContext()[Job]) _state.update { it.copy(internet = null) }
            }
        }
    }

    private suspend fun watchInternet(host: InternetHost) {
        while (true) {
            val routes = connections.mapNotNull { (key, connection) ->
                val route = connection.route ?: return@mapNotNull null
                (state.value.peers.find { it.key == key }?.name ?: key.take(8)) to route
            }.toMap()
            _state.update { it.copy(internet = InternetState(host.address, host.relay(), routes)) }
            delay(1_000)
        }
    }

    private suspend fun openInternet(key: String, address: String) = opening(key) { publicKey, secret, nextNumber ->
        val host = internet ?: throw IOException("turn on internet connections under This phone first")
        PeerConnection.open(host, address, device, publicKey, secret, nextNumber)
    }

    fun stopListening() {
        listening?.cancel()
        listening = null
    }

    // ---------- pairing ----------

    fun host() = pair("hosting", HOST_DECLINED) { step ->
        val addresses = state.value.lanAddresses
        if (addresses.isEmpty()) throw IOException("connect to Wi-Fi first, or use this phone's hotspot")
        if (addresses.none(::isInviteAddress)) {
            throw IOException("this network gives phones public addresses. Use this phone's hotspot instead")
        }
        host(addresses, null, step)
    }

    /**
     * Pair over this phone's own hotspot, for Wi-Fi that keeps phones apart.
     * It stays on afterwards, so the phones can talk, until [endHotspot].
     * Call once the permission for it is granted.
     */
    fun hostOnHotspot() = pair("hosting on a hotspot", HOST_DECLINED) { step ->
        step(PairingStep.HOTSPOT)
        setPairing(PairingState.Busy("Starting the hotspot…"))
        val hotspot = hosted ?: startHotspot()
        host(hotspot.addresses, hotspot.wifi, step)
    }

    private suspend fun host(addresses: List<String>, hotspot: WifiHotspot?, step: (PairingStep) -> Unit): Boolean =
        withServer(port = 0) { server ->
            hostPairing(
                server, addresses, device,
                onInvite = {
                    setPairing(PairingState.Inviting(it, hotspot != null))
                    // Starting a hotspot takes long enough to have left.
                    if (!onScreen) hideInvite()
                },
                decide = { candidate ->
                    val name = cleanName(candidate.hello.displayName)
                    ask(PairingState.Deciding(name, candidate.checkCode)).also {
                        if (it) setPairing(PairingState.Busy("Waiting for $name to check the code"))
                    }
                },
                save = ::save,
                forget = ::forget,
                step = step,
                hotspot = hotspot,
                sessionPort = if (hotspot != null) state.value.port else null,
                filter = networks,
                // Goes on while the phone sleeps, unlike System.nanoTime.
                clock = SystemClock::elapsedRealtime,
            )
        }

    /** Show [question] and wait for [decide]. */
    private suspend fun ask(question: PairingState): Boolean {
        val answer = CompletableDeferred<Boolean>().also { decision = it }
        setPairing(question)
        return answer.await()
    }

    private suspend fun startHotspot(): HostedHotspot {
        // Before Android 13 this counts as using location (docs/design.md, "Permissions").
        val location = application.getSystemService(LocationManager::class.java)
        if (Build.VERSION.SDK_INT < 33 && !LocationManagerCompat.isLocationEnabled(location)) {
            throw IOException("turn on Location first. This Android version needs it to start a hotspot; Pairline doesn't use it.")
        }
        var started: HostedHotspot? = null
        val hotspot = HostedHotspot.start(application) {
            // Also called, late, for one this app closed; by then there may be another.
            if (started != null && hosted === started) {
                stopHotspot()
                notify("This phone's hotspot stopped")
            }
        }
        started = hotspot
        hosted = hotspot
        _state.update { it.copy(hotspot = HotspotState.Hosting) }
        return hotspot
    }

    /**
     * The user stops this phone's hotspot, or leaves the other phone's.
     * Phones connected over it are told first, or they would take a minute or
     * more to notice.
     */
    fun endHotspot() {
        if ((state.value.pairing as? PairingState.Inviting)?.hotspot == true) cancelPairing()
        val own = hosted
        val other = joined
        val ends = own?.addresses.orEmpty() + invited.values.flatten().map { it.host }
        val over = connections.values.filter { it.localAddress in ends || it.remoteAddress in ends }
        forgetInvited()
        scope.launch {
            coroutineScope { over.forEach { launch { it.leave(PeerConnection.DISCONNECTED) } } }
            // Unless it ended by itself meanwhile, and another one started.
            if (hosted === own && joined === other) stopHotspot()
        }
    }

    private fun stopHotspot() {
        hosted?.close()
        hosted = null
        joined?.close()
        joined = null
        forgetInvited()
        _state.update { it.copy(hotspot = null) }
    }

    private fun forgetInvited() {
        if (invited.isEmpty()) return
        invited.clear()
        refreshNearby()
    }

    /** Turn the camera on. Call once the camera permission is granted. */
    fun scan() {
        if (pairing?.isActive != true) setPairing(PairingState.Scanning())
    }

    /** The camera keeps reporting a code while it is in view; only the first counts. */
    fun onScanned(text: String) {
        if (state.value.pairing !is PairingState.Scanning) return
        if (text.startsWith(INVITE_SCHEME)) {
            join(text)
        } else {
            setPairing(PairingState.Scanning("That isn't a Pairline code. Scan the one on the other phone."))
        }
    }

    fun onCameraUnavailable() {
        if (state.value.pairing !is PairingState.Scanning) return
        setPairing(PairingState.Idle)
        notify("Could not start the camera")
    }

    private fun join(invite: String) = pair("joining", "Pairing declined") { step ->
        val info = parseInvite(invite)
        val binder = info.hotspot?.let {
            step(PairingStep.JOINING)
            joinHotspot(it, cleanName(info.hostName))
        } ?: networks
        val paired = try {
            joinPairing(
                invite, device,
                confirm = { candidate ->
                    val name = cleanName(candidate.hello.displayName)
                    ask(PairingState.Comparing(name, candidate.checkCode)).also {
                        if (it) setPairing(PairingState.Waiting(name, candidate.checkCode))
                    }
                },
                binder = binder,
                step = step,
                save = ::save,
            )
        } catch (e: HostUnreachable) {
            val hint = when {
                info.hotspot == null -> "If this Wi-Fi keeps phones apart, tap Use my hotspot on one of them."
                joined == null -> "Check that this phone is on its hotspot, then scan its code again."
                else -> throw e
            }
            throw IOException("couldn't reach the other phone. $hint", e)
        }
        val host = saved
        val port = info.sessionPort
        if (paired && host != null && port != null) {
            invited[host.key.toHex()] = info.addrs.filter(Endpoint::isIpLiteral).map { Endpoint(it, port.toInt()) }
            refreshNearby()
        }
        paired
    }

    /** Join the host's hotspot. Null if the user did it by hand, so it is an ordinary network. */
    private suspend fun joinHotspot(wifi: WifiHotspot, host: String): JoinedHotspot? {
        if (Build.VERSION.SDK_INT < 29) {
            val done = CompletableDeferred<Unit>().also { joinedByHand = it }
            setPairing(PairingState.JoinWifi(wifi.ssid, wifi.passphrase))
            done.await()
            setPairing(PairingState.Busy())
            return null
        }
        stopHotspot()
        setPairing(PairingState.Busy("Joining the hotspot of $host. Agree when Android asks."))
        var current: JoinedHotspot? = null
        val hotspot = JoinedHotspot.join(application, wifi) {
            if (current != null && joined === current) {
                stopHotspot()
                notify("The hotspot of $host is gone")
            }
        }
        current = hotspot
        joined = hotspot
        _state.update { it.copy(hotspot = HotspotState.Joined(host)) }
        setPairing(PairingState.Busy())
        return hotspot
    }

    /** A tap on the pairing screen was ignored, because another app's window was over it. */
    fun onCovered() =
        notify("Another app is showing something over Pairline, so taps don't work here. Turn it off, then try again.")

    /** The user has joined the hotspot in Settings; see [PairingState.JoinWifi]. */
    fun joinedByHand() {
        joinedByHand?.complete(Unit)
    }

    /** The user's answer to [PairingState.Deciding] or [PairingState.Comparing]. */
    fun decide(accept: Boolean) {
        decision?.complete(accept)
    }

    fun cancelPairing() {
        if (state.value.pairing is PairingState.Scanning) setPairing(PairingState.Idle)
        pairing?.cancel()
    }

    /**
     * Run one pairing as [role] ("hosting" or "joining"); [declined] tells the
     * user that one of them said no. The log says how it
     * ended and how far it got, so a failure can be read after its notice has
     * gone. It holds exception types and messages only, which never carry
     * keys, secrets or the invite.
     */
    private fun pair(role: String, declined: String, block: suspend (step: (PairingStep) -> Unit) -> Boolean) {
        if (pairing?.isActive == true) return
        dismissNotice()
        pairing = attempt("Pairing failed") {
            setPairing(PairingState.Busy())
            saved = null
            var reached: PairingStep? = null
            val at = { reached?.doing ?: "starting" }
            try {
                val accepted = block { reached = it }
                Log.i(TAG, "$role: ${if (accepted) "paired" else "declined"}")
                if (accepted) saved?.let { done -> _state.update { it.copy(justPaired = done.key.toHex()) } }
                if (!accepted) stopIdleHotspot()
                notify(if (accepted) "Paired" else declined)
            } catch (e: CancellationException) {
                Log.i(TAG, "$role: cancelled while ${at()}")
                stopIdleHotspot()
                throw e
            } catch (e: Exception) {
                val cause = e.cause?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
                Log.w(TAG, "$role: failed while ${at()}: ${e.javaClass.simpleName}: ${e.message}$cause")
                // This phone's own hotspot stays on for another try.
                if (joined != null) stopIdleHotspot()
                throw e
            } finally {
                decision = null
                joinedByHand = null
                saved = null
                setPairing(PairingState.Idle)
            }
        }
    }

    /** A pairing came to nothing: stop the hotspot, unless someone is connected and may be using it. */
    private fun stopIdleHotspot() {
        if (state.value.connected.isEmpty()) stopHotspot()
    }

    private suspend fun save(peer: NewPeer) {
        val existed = store.hasPeer(peer.peerStatic)
        store.savePeer(peer.peerStatic, peer.pairSecret, cleanName(peer.displayName))
        saved = Saved(peer.peerStatic.copyOf(), existed)
    }

    /**
     * Undo [save]: the other phone hung up before it had the answer, so it
     * isn't paired. A chat that was here before stays, as unpaired.
     */
    private suspend fun forget(publicKey: ByteArray) {
        val undo = saved?.takeIf { it.key.contentEquals(publicKey) } ?: return
        saved = null
        if (undo.existed) {
            store.markUnpaired(publicKey)
        } else {
            val files = store.deletePeer(publicKey)
            withContext(Dispatchers.IO) { files.forEach(spool::delete) }
        }
    }

    /** The screen has opened the chat with the phone that just paired. */
    fun openedPaired() = _state.update { it.copy(justPaired = null) }

    // ---------- texts ----------

    /** The latest texts and files with a peer, oldest first, kept up to date. */
    fun messages(key: String): Flow<List<ChatLine>> =
        combine(store.messagesWith(key.hexToBytes(), SHOWN_MESSAGES), progress) { rows, moving ->
            rows.map { row ->
                val file = row.file?.let {
                    val whole = it.state != FileState.DELETED && (row.outgoing || it.state == FileState.DONE)
                    val path = when {
                        !whole -> null
                        row.outgoing -> spool.sent(row.messageId, row.body)
                        else -> spool.received(row.messageId, row.body)
                    }
                    // The sender's word for the type isn't shown, so it mustn't decide which app opens the file.
                    val mimeType = if (row.outgoing) it.mimeType else typeByName(row.body, MimeTypeMap.getSingleton()::getMimeTypeFromExtension)
                    FileLine(it.size, mimeType, it.state, it.error, moving[row.messageId.toHex()], path)
                }
                ChatLine(row.id, row.messageId.toHex(), row.body, row.outgoing, row.delivered, row.sentAtMs, file)
            }
        }.flowOn(Dispatchers.Default)

    /** The user has seen a peer's texts up to [upTo] (a [ChatLine.id]). */
    fun markRead(key: String, upTo: Long) {
        attempt("Could not update the chat") { store.markRead(key.hexToBytes(), upTo) }
    }

    // ---------- files ----------

    /**
     * Copy a file the user picked into this phone's spool and queue it. It
     * goes out like a text: now if [peer] is connected, otherwise once it is.
     */
    fun sendFile(peer: PeerRow, uri: Uri) = attempt("Could not send the file") {
        if (state.value.peers.any { it.key == peer.key && it.refusesFiles }) return@attempt filesRefusedBy(peer)
        val resolver = application.contentResolver
        val now = System.currentTimeMillis()
        val id = newMessageId(now)
        val (name, size) = withContext(Dispatchers.IO) {
            val found = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (!it.moveToFirst()) return@use null
                it.getString(0) to (if (it.isNull(1)) null else it.getLong(1))
            } ?: (null to null)
            if (found.second != null && spool.usableSpace() - found.second!! < FileExchange.SPACE_MARGIN) {
                throw IOException("not enough space on this phone")
            }
            found
        }
        val safeName = safeFileName(name ?: "file")
        val mimeType = resolver.getType(uri)?.takeIf { it.length <= 255 } ?: GENERIC_TYPE
        val (copied, hash) = withContext(Dispatchers.IO) {
            resolver.openInputStream(uri)?.use { spool.import(it, id, safeName) }
                ?: throw IOException("the file can't be read")
        }
        store.queueFile(peer.key.hexToBytes(), id, safeName, copied, mimeType, hash, now)
    }

    /** Copy a whole file to where the user chose. */
    fun saveFile(line: ChatLine, target: Uri) = attempt("Could not save the file") {
        val source = line.file?.path ?: return@attempt
        withContext(Dispatchers.IO) {
            val output = application.contentResolver.openOutputStream(target)
                ?: throw IOException("can't write there")
            output.use { out -> source.inputStream().use { it.copyTo(out) } }
        }
        notify("Saved ${line.body}")
    }

    /** Say why files can't be sent to [peer]. */
    fun filesRefusedBy(peer: PeerRow) = notify("${peer.name} has file transfers turned off for this phone")

    fun noAppToOpen() = notify("No app on this phone can open that file")

    /**
     * Delete a file's bytes on this phone; its line stays, marked deleted. A
     * file still moving stops, and the other phone is told: now if connected,
     * otherwise (if this phone sends it) on the next connection.
     */
    fun deleteFile(peer: PeerRow, line: ChatLine) = attempt("Could not delete the file") {
        val file = line.file ?: return@attempt
        val id = line.messageId.hexToBytes()
        if (!store.deleteFile(peer.key.hexToBytes(), id, outgoing = line.mine)) return@attempt
        // An outgoing file stops through the outbox, which also tells the other phone later.
        if (!line.mine && (file.state == FileState.PENDING || file.state == FileState.AWAITING)) {
            exchanges[peer.key]?.withdraw(id)
        }
        withContext(Dispatchers.IO) { spool.delete(id) }
    }

    /** Offer a file that failed to send again. */
    fun retryFile(peer: PeerRow, line: ChatLine) = attempt("Could not retry") {
        store.retryFile(peer.key.hexToBytes(), line.messageId.hexToBytes())
    }

    /** Accept files from [peer] without asking, or ask each time. */
    fun setAutoAcceptFiles(peer: PeerRow, on: Boolean) = attempt("Could not change the setting") {
        store.setAutoAcceptFiles(peer.key.hexToBytes(), on)
    }

    /**
     * Take files from [peer], or none at all: then those on their way or
     * awaiting an answer stop, and what arrived of them is deleted. The other
     * phone is told, now or when it next connects.
     */
    fun setAllowFilesIn(peer: PeerRow, on: Boolean) = attempt("Could not change the setting") {
        val key = peer.key.hexToBytes()
        if (on) {
            store.allowFilesIn(key)
        } else {
            val unfinished = store.refuseFilesIn(key, "file transfers are off")
            // Before their bytes go, or a chunk could bring one back.
            exchanges[peer.key]?.let { files -> attempt("Could not tell ${peer.name}") { files.refuseFiles() }.join() }
            withContext(Dispatchers.IO) { unfinished.forEach(spool::deletePartial) }
        }
        connections[peer.key]?.let { tellPreferences(it) }
    }

    private suspend fun tellPreferences(connection: PeerConnection) =
        connection.sendPreferences { !store.allowsFilesIn(connection.peerStatic) }

    fun setStayConnected(peer: PeerRow, on: Boolean) = attempt("Could not change the setting") {
        store.setStayConnected(peer.key.hexToBytes(), on)
    }

    /**
     * Whether [MessagingService] should keep the phone awake: while a peer set
     * to stay connected is, or a file is moving. A foreground service isn't
     * enough everywhere: Motorola freezes an app some 25 s after the screen
     * goes off unless it holds a wake lock, and that ends its connections.
     */
    val keepAwake: Flow<Boolean> = combine(state, progress) { now, moving ->
        moving.isNotEmpty() || now.peers.any { it.stayConnected && it.key in now.connected }
    }.distinctUntilChanged()

    /**
     * Answer an incoming file. If [peer] is connected, the answer goes now;
     * otherwise when it next offers the file.
     */
    fun decideFile(peer: PeerRow, line: ChatLine, accept: Boolean) = attempt("Could not answer") {
        val id = line.messageId.hexToBytes()
        if (!store.decideFile(peer.key.hexToBytes(), id, accept)) return@attempt
        val files = exchanges[peer.key] ?: return@attempt
        if (accept) files.approved(id) else files.declined(id)
    }

    /** Report progress a few times a second, not for every chunk: each report redraws the chat. Any thread. */
    private fun onProgress(id: String, bytes: Long?) {
        val now = SystemClock.elapsedRealtime()
        if (bytes == null) {
            progressAt.remove(id)
            progress.update { it - id }
        } else if (now - (progressAt[id] ?: -PROGRESS_MS) >= PROGRESS_MS) {
            progressAt[id] = now
            progress.update { it + (id to bytes) }
        }
    }

    /** The database side of file transfers. */
    private inner class Ledger : FileLedger {
        override suspend fun offered(peer: ByteArray, offer: FileOffer): StoredIncoming {
            val mimeType = offer.mimeType.takeIf { MIME_TYPE.matches(it) } ?: GENERIC_TYPE
            val isNew = store.incoming(peer, offer.id) == null
            if (isNew) {
                if (isFull()) return StoredIncoming.refused(OfferStatus.NO_SPACE)
                if (store.awaitingFiles(peer) >= MAX_AWAITING) return StoredIncoming.refused(OfferStatus.TOO_MANY)
            }
            val stored = store.offeredFile(peer, offer.id, offer.name, offer.size, mimeType, offer.hash, offer.sentAtMs)
                ?: return StoredIncoming.refused(OfferStatus.FILES_OFF)
            if (isNew && stored.file?.state == FileState.AWAITING) announce(peer, "Wants to send you ${stored.body}")
            val pauseMs = if (isNew) pauseAfter(peer, 0) else 0
            // A text with this ID: nothing matches, so the offer is refused.
            val file = stored.file ?: return StoredIncoming("", -1, ByteArray(0), OfferStatus.DECLINED)
            val status = when (file.state) {
                FileState.DONE -> OfferStatus.COMPLETE
                FileState.AWAITING -> OfferStatus.AWAITING
                FileState.DECLINED -> OfferStatus.DECLINED
                FileState.DELETED -> OfferStatus.DELETED
                else -> OfferStatus.ACCEPTED
            }
            return StoredIncoming(stored.body, file.size, file.hash, status, pauseMs)
        }

        override suspend fun arrived(peer: ByteArray, id: ByteArray) {
            store.fileArrived(peer, id)
            store.incoming(peer, id)?.let { announce(peer, "Sent you ${it.body}") }
        }

        override suspend fun failed(peer: ByteArray, id: ByteArray, outgoing: Boolean, reason: String) =
            store.fileFailed(peer, id, outgoing, reason)

        override suspend fun outgoing(peer: ByteArray, id: ByteArray): FileOffer? {
            val row = store.outgoing(peer, id) ?: return null
            val file = row.file ?: return null
            if (row.delivered || file.state == FileState.FAILED || file.state == FileState.DELETED) return null
            return FileOffer(row.messageId, row.body, file.size, file.mimeType, file.hash, row.sentAtMs)
        }

        override suspend fun withdrawn(peer: ByteArray, id: ByteArray) {
            store.fileWithdrawn(peer, id, "Deleted by the sender")
        }
    }

    // ---------- limits on what a peer can store ----------

    /**
     * Store a text and tell the user. False if this phone is too full: the
     * text then stays on the other phone, which sends it again on the next
     * connection.
     */
    private suspend fun receiveText(peer: ByteArray, text: PeerEvent.TextReceived): Boolean {
        if (isFull()) {
            warnFull(peer)
            return false
        }
        if (store.addReceived(peer, text.messageId, text.body, text.sentAtMs)) {
            announce(peer, text.body)
            // Nothing more is read from this peer meanwhile.
            delay(pauseAfter(peer, text.body.encodeToByteArray().size))
        }
        return true
    }

    private suspend fun isFull() =
        withContext(Dispatchers.IO) { spool.usableSpace() } < FileExchange.TEXT_SPACE_MARGIN

    private suspend fun warnFull(peer: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (spaceWarnedAt?.let { now - it < SPACE_WARNING_MS } == true) return
        spaceWarnedAt = now
        notify("This phone is almost full, so new messages can't be stored. Free some space, then reconnect.")
        announce(peer, "Sent you a message, but this phone is almost full. Free some space, then reconnect.")
    }

    /** How long to wait before reading on, in ms, if [peer] has stored more than its [Allowance] with this. */
    private fun pauseAfter(peer: ByteArray, bytes: Int): Long =
        allowances.computeIfAbsent(peer.toHex()) { Allowance(nowMs = SystemClock::elapsedRealtime) }.use(bytes)

    // ---------- sessions ----------

    /** Connect now: to [address] if one is typed, otherwise where discovery saw the peer. */
    fun connect(peer: PeerRow, address: String) {
        if (peer.key in state.value.connecting) return
        dismissNotice()
        held -= peer.key
        askedAt[peer.key] = SystemClock.elapsedRealtime()
        _state.update { it.copy(refusedBy = it.refusedBy - peer.key) }
        attempt("Could not connect") {
            if (isInternetAddress(address.trim())) {
                openInternet(peer.key, address.trim())
                return@attempt
            }
            val endpoints = if (address.isBlank()) {
                nearby[peer.key] ?: throw IOException(
                    "${peer.name} isn't showing up on this network. Check that both phones are on the same Wi-Fi.",
                )
            } else {
                listOf(parseEndpoint(address))
            }
            try {
                open(peer.key, endpoints)
            } catch (e: SocketException) {
                throw unreachable(peer, e)
            } catch (e: SocketTimeoutException) {
                throw unreachable(peer, e)
            }
        }
    }

    private fun unreachable(peer: PeerRow, cause: IOException) =
        IOException("couldn't reach ${peer.name}. Both phones must be on the same Wi-Fi network.", cause)

    /** Close the connection, and don't reconnect until the user asks or the peer is seen again. */
    fun disconnect(peer: PeerRow) {
        held += peer.key
        connections[peer.key]?.let(::leave)
    }

    /** Show [peer] as [name]; a blank name goes back to the name it gave when pairing. */
    fun rename(peer: PeerRow, name: String) = attempt("Could not rename") {
        val nickname = if (name.isBlank()) null else cleanName(name)
        store.setNickname(peer.key.hexToBytes(), nickname)
    }

    /**
     * Delete [peer] and everything shared with it: the pairing, texts and
     * files. If it is connected, it is told first; otherwise it just can't
     * connect any more.
     */
    fun unpair(peer: PeerRow) = attempt("Could not unpair") {
        val key = peer.key
        held -= key
        autoConnects.remove(key)?.cancel()
        connections[key]?.unpair()
        val files = store.deletePeer(key.hexToBytes())
        withContext(Dispatchers.IO) { files.forEach(spool::delete) }
        notifications.clear(key)
    }

    /** Queue a text. It goes out now if the peer is connected, or else once it is. False if it is too long. */
    fun send(peer: PeerRow, body: String): Boolean {
        if (body.encodeToByteArray().size > PeerConnection.MAX_TEXT_BYTES) {
            notify("That message is too long to send")
            return false
        }
        attempt("Could not save the message") {
            val now = System.currentTimeMillis()
            store.queue(peer.key.hexToBytes(), newMessageId(now), body, now)
        }
        return true
    }

    /**
     * Send everything the peer hasn't acknowledged, then each new text as it is
     * queued. Each goes out once per connection; one whose acknowledgement got
     * lost goes again on the next, and the other phone ignores the repeat. A
     * file that comes back into the outbox (Retry) is offered again, and one
     * the user deleted is withdrawn.
     */
    private suspend fun sendOutbox(connection: PeerConnection, files: FileExchange) {
        // Each row handled on this connection, with the file state it was handled in.
        val handled = mutableMapOf<Long, Int?>()
        store.outbox(connection.peerStatic).collect { waiting ->
            handled.keys.retainAll(waiting.mapTo(HashSet()) { it.id })
            for (message in waiting) {
                val file = message.file
                if (message.id in handled && handled[message.id] == file?.state) continue
                handled[message.id] = file?.state
                when {
                    file == null -> connection.sendText(message.messageId, message.body, message.sentAtMs)
                    file.state == FileState.DELETED -> {
                        files.withdraw(message.messageId)
                        store.markDelivered(connection.peerStatic, listOf(message.messageId))
                    }
                    else -> files.offer(
                        FileOffer(message.messageId, message.body, file.size, file.mimeType, file.hash, message.sentAtMs),
                    )
                }
            }
        }
    }

    /**
     * Take over a live connection. A peer has one at a time and the newest
     * wins, which is safe because both sides have already proved themselves,
     * and replaces a connection the peer may have silently lost. The
     * exception is two phones connecting to each other at once: both then keep
     * the one the lower-ID phone opened.
     */
    private fun attach(connection: PeerConnection) {
        val key = connection.peerStatic.toHex()
        val existing = connections[key]
        val simultaneous = existing != null &&
            SystemClock.elapsedRealtime() - (attachedAt[key] ?: 0) < SIMULTANEOUS_MS &&
            openedByLower(existing) && !openedByLower(connection)
        if (key in held && !connection.outgoing) {
            leave(connection)
            return
        }
        if (simultaneous) {
            connection.close()
            return
        }
        connections.put(key, connection)?.close()
        attachedAt[key] = SystemClock.elapsedRealtime()
        _state.update { it.copy(connected = it.connected + key, refusedBy = it.refusedBy - key) }
        scope.launch {
            try {
                coroutineScope {
                    // Messages and file chunks are handled off the main thread:
                    // each chunk crossing it slows transfers and the screen.
                    val files = FileExchange(connection, spool, ledger, this + Dispatchers.Default, ::onProgress)
                    exchanges[key] = files
                    launch {
                        tellPreferences(connection)
                        sendOutbox(connection, files)
                    }
                    try {
                        withContext(Dispatchers.Default) {
                            connection.run { event ->
                                // A text is acknowledged once this returns, so store it first.
                                when (event) {
                                    is PeerEvent.TextReceived -> event.stored = receiveText(connection.peerStatic, event)
                                    is PeerEvent.Preferences -> store.setRefusesFiles(connection.peerStatic, event.refusesFiles)
                                    is PeerEvent.Delivered -> store.markDelivered(connection.peerStatic, event.messageIds)
                                    is PeerEvent.File -> files.handle(event)
                                }
                            }
                        }
                    } finally {
                        files.stopped()
                        if (exchanges[key] === files) exchanges.remove(key)
                    }
                }
            } catch (e: ClosedByPeer) {
                closedByPeer(key, e.reason)
            } catch (_: IOException) {
            } catch (_: CoreException) {
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A bug, but one that a peer reached must not take the app down.
                Log.e(TAG, "a connection failed: ${e.javaClass.name}")
            } finally {
                connection.close()
                if (connections[key] === connection) {
                    connections.remove(key)
                    _state.update { it.copy(connected = it.connected - key) }
                }
            }
        }
    }

    private fun openedByLower(connection: PeerConnection): Boolean {
        val own = ownPublicKey ?: return connection.outgoing
        return connection.outgoing == lowerId(own, connection.peerStatic)
    }

    // ---------- helpers ----------

    fun dismissNotice() = _state.update { it.copy(notice = null) }

    private fun notify(text: String) = _state.update { it.copy(notice = text) }

    private fun setPairing(pairing: PairingState) = _state.update { it.copy(pairing = pairing) }

    /** Run a task, turning expected failures into a notice. */
    private fun attempt(what: String, block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: IOException) {
            notify("$what: ${e.message}")
        } catch (e: CoreException) {
            notify("$what: ${describe(e)}")
        }
    }

    private fun describe(e: CoreException): String = when (e) {
        is CoreException.Crypto -> "the phones could not verify each other"
        is CoreException.Invalid -> "not valid (${e.detail})"
        is CoreException.InviteExpired -> "the invite expired"
        is CoreException.UnknownPeer -> "unknown phone"
        is CoreException.State -> e.detail
    }

    private fun parseEndpoint(text: String): Endpoint =
        Endpoint.parse(text) ?: throw IOException("enter an address like 192.168.1.5:$DEFAULT_PORT")

    private fun loadIdentity(): Identity = guardKeystore {
        // Off the main thread, as everything that loads the identity is.
        identities.loadOrCreate { runBlocking { store.hasPairings() } }
    }

    /** Keystore failures join the I/O errors that callers already handle. */
    private fun <T> guardKeystore(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IOException("this phone's secure storage failed", e)
    }

    private fun deviceName(): String =
        Settings.Global.getString(application.contentResolver, Settings.Global.DEVICE_NAME)
            ?: Build.MODEL

    /**
     * Keep a name short and printable: the other phone picks its own, and ours
     * has to fit in a QR code that is easy to scan.
     */
    /** The other phone ended the session on purpose; see [PeerConnection.DISCONNECTED] and [PeerConnection.UNPAIRED]. */
    private suspend fun closedByPeer(key: String, reason: String) {
        val name = state.value.peers.find { it.key == key }?.name ?: "The other phone"
        when (reason) {
            PeerConnection.UNPAIRED -> {
                store.markUnpaired(key.hexToBytes())
                notify("$name unpaired from this phone. The chat stays here; pair again to keep talking.")
            }
            PeerConnection.DISCONNECTED -> {
                _state.update { it.copy(refusedBy = it.refusedBy + key) }
                val asked = askedAt[key]?.let { SystemClock.elapsedRealtime() - it < ASKED_RECENTLY_MS } == true
                if (asked) notify("$name is disconnected from this phone. Connect from $name to talk again.")
            }
        }
    }

    private fun cleanName(name: String): String = name
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .trim().take(40)
        .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        .ifEmpty { "Unnamed phone" }

    companion object {
        private const val TAG = "Pairline"

        /** A refusal this soon after the user tapped Connect is reported to them. */
        private const val ASKED_RECENTLY_MS = 15_000L

        /** Someone in the middle could tell the other phone that this one accepted. */
        private const val HOST_DECLINED = "Not paired. If the other phone says Paired, unpair it there."

        /** Preferred session port, so a typed address keeps working. */
        const val DEFAULT_PORT = 47470

        /** How long the higher-ID phone waits for the lower-ID one to connect. */
        private const val ONE_WAY_GRACE_MS = 5_000L

        /** Connections this close together count as both phones connecting at once. */
        private const val SIMULTANEOUS_MS = 10_000L

        private fun retryDelay(failures: Int): Long =
            if (failures == 0) 0 else minOf(60_000L, 2_000L shl minOf(failures - 1, 5))

        /** True if [own]'s device ID sorts before [peer]'s, as unsigned bytes. */
        private fun lowerId(own: ByteArray, peer: ByteArray): Boolean {
            val a = deviceId(own)
            val b = deviceId(peer)
            for (i in a.indices) {
                val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
                if (d != 0) return d < 0
            }
            return false
        }

        @Volatile
        private var instance: Messenger? = null

        fun get(context: Context): Messenger = instance ?: synchronized(this) {
            instance ?: Messenger(context.applicationContext as Application).also { instance = it }
        }


        /** What a MIME type from the other phone must look like to be kept. */
        private val MIME_TYPE = Regex("[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}", RegexOption.IGNORE_CASE)

        private const val PROGRESS_MS = 250L

        /** Most files from one peer that may await the user's answer at once. */
        private const val MAX_AWAITING = 50

        private const val SPACE_WARNING_MS = 10 * 60_000L

        /** Texts a chat shows, newest last. Older ones stay stored. */
        private const val SHOWN_MESSAGES = 500

        private const val INVITE_SCHEME = "pairline://pair?"
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
