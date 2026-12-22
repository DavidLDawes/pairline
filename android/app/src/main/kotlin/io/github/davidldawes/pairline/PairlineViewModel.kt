// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.app.Application
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.deviceId
import io.github.davidldawes.pairline.data.IdentityStore
import io.github.davidldawes.pairline.data.PairlineStore
import io.github.davidldawes.pairline.net.DiscoveryTags
import io.github.davidldawes.pairline.net.Endpoint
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
import io.github.davidldawes.pairline.net.joinPairing
import io.github.davidldawes.pairline.net.lanAddresses
import io.github.davidldawes.pairline.net.newMessageId
import io.github.davidldawes.pairline.net.withServer
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    val unread: Int = 0,
)

/** One text. [id] rises in the order texts were stored on this phone. */
data class ChatLine(val id: Long, val body: String, val mine: Boolean, val delivered: Boolean, val sentAtMs: Long)

sealed interface PairingState {
    data object Idle : PairingState
    data object Busy : PairingState

    /** Joiner: camera on. [hint] replaces the usual instructions. */
    data class Scanning(val hint: String? = null) : PairingState

    /** Host: showing [uri] as a QR code until someone joins. */
    data class Inviting(val uri: String) : PairingState

    /** Host: the user must accept or decline. */
    data class Deciding(val name: String, val code: String) : PairingState

    /** Joiner: waiting for the host's user. */
    data class Waiting(val name: String, val code: String) : PairingState
}

data class UiState(
    val deviceId: String? = null,
    val lanAddresses: List<String> = emptyList(),
    /** Null while not listening. */
    val port: Int? = null,
    /** Newest conversation first. */
    val peers: List<PeerRow> = emptyList(),
    val pairing: PairingState = PairingState.Idle,
    val connecting: Set<String> = emptySet(),
    val connected: Set<String> = emptySet(),
    /** Paired phones seen on this network. */
    val nearby: Set<String> = emptySet(),
    val notice: String? = null,
    /** A phone just paired, whose chat should open; see [PairlineViewModel.openedPaired]. */
    val justPaired: String? = null,
)

/** Everything here runs on the main thread; the net module moves I/O off it. */
class PairlineViewModel(application: Application) : AndroidViewModel(application) {
    private val identities = IdentityStore(application)
    private val store = PairlineStore.get(application)
    private val device = LocalDevice(
        PeerHello(displayName = cleanName(deviceName()), deviceModel = Build.MODEL, protocolVersion = 1u),
        ::loadIdentity,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val discovery = LanDiscovery(application)
    private var ownPublicKey: ByteArray? = null
    private val connections = mutableMapOf<String, PeerConnection>()
    private val attachedAt = mutableMapOf<String, Long>()
    private var nearby: Map<String, List<Endpoint>> = emptyMap()
    private val autoConnects = mutableMapOf<String, Job>()

    /** Peers the user disconnected; not reconnected until they are seen again or the user connects. */
    private val held = mutableSetOf<String>()
    private var listening: Job? = null
    private var pairing: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null

    init {
        viewModelScope.launch {
            lanAddresses(application).collect { found -> _state.update { it.copy(lanAddresses = found) } }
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
        attempt("Could not load the chats") {
            store.conversations().collect { found ->
                val shared = found.groupingBy { it.displayName }.eachCount().filterValues { it > 1 }.keys
                val peers = found.map {
                    val id = deviceId(it.publicKey).toHex().take(8)
                    // Two phones of the same model would otherwise look the same.
                    val name = if (it.displayName in shared) "${it.displayName} ($id)" else it.displayName
                    PeerRow(it.publicKey.toHex(), name, id, it.lastBody, it.lastOutgoing, it.lastAtMs, it.unread)
                }
                _state.update { it.copy(peers = peers) }
            }
        }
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
                        launch { SessionListener(device, store).run(server, ::attach) }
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
        // New tags every window, and whenever a peer is added or changed.
        val tags = combine(store.peers(), discoveryWindows()) { _, window -> window }.map { window ->
            val peers = store.peerSecrets()
            try {
                DiscoveryTags.build(own, peers.map { PeerSecret(it.publicKey, it.pairSecret) }, window)
            } finally {
                peers.forEach { it.pairSecret.fill(0) }
            }
        }
        discovery.run(port, tags, ::onNearby)
    }

    private fun onNearby(found: List<Nearby>) {
        nearby = found.associate { it.publicKey.toHex() to it.endpoints }
        _state.update { it.copy(nearby = nearby.keys) }
        held.retainAll(nearby.keys)
        autoConnects.entries.removeAll { (key, job) -> (key !in nearby).also { gone -> if (gone) job.cancel() } }
        for (key in nearby.keys) {
            if (autoConnects[key]?.isActive != true) autoConnects[key] = viewModelScope.launch { autoConnect(key) }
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
            if (key in held) {
                delay(1_000)
                continue
            }
            delay(retryDelay(failures) + if (goFirst) 0 else ONE_WAY_GRACE_MS)
            val now = state.value
            if (key in held || key in now.connected || key in now.connecting) continue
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

    private suspend fun open(key: String, endpoints: List<Endpoint>) {
        _state.update { it.copy(connecting = it.connecting + key) }
        try {
            val publicKey = key.hexToBytes()
            val secret = store.findPairSecret(publicKey) ?: throw IOException("this phone is no longer paired")
            try {
                attach(PeerConnection.open(endpoints, device, publicKey, secret))
            } finally {
                secret.fill(0)
            }
        } finally {
            _state.update { it.copy(connecting = it.connecting - key) }
        }
    }

    fun stopListening() {
        listening?.cancel()
        listening = null
    }

    // ---------- pairing ----------

    fun host() = pair {
        val addresses = state.value.lanAddresses
        if (addresses.isEmpty()) throw IOException("connect to Wi-Fi first")
        withServer(port = 0) { server ->
            hostPairing(
                server, addresses, device,
                onInvite = { setPairing(PairingState.Inviting(it)) },
                decide = { candidate ->
                    val answer = CompletableDeferred<Boolean>().also { decision = it }
                    setPairing(PairingState.Deciding(cleanName(candidate.hello.displayName), candidate.checkCode))
                    answer.await()
                },
                save = ::save,
            )
        }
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

    private fun join(invite: String) = pair {
        joinPairing(
            invite, device,
            onCandidate = {
                setPairing(PairingState.Waiting(cleanName(it.hello.displayName), it.checkCode))
            },
            save = ::save,
        )
    }

    fun decide(accept: Boolean) {
        decision?.complete(accept)
    }

    fun cancelPairing() {
        if (state.value.pairing is PairingState.Scanning) setPairing(PairingState.Idle)
        pairing?.cancel()
    }

    private fun pair(block: suspend () -> Boolean) {
        if (pairing?.isActive == true) return
        dismissNotice()
        pairing = attempt("Pairing failed") {
            setPairing(PairingState.Busy)
            try {
                notify(if (block()) "Paired" else "Pairing declined")
            } finally {
                decision = null
                setPairing(PairingState.Idle)
            }
        }
    }

    private suspend fun save(peer: NewPeer) {
        store.savePeer(peer.peerStatic, peer.pairSecret, cleanName(peer.displayName))
        _state.update { it.copy(justPaired = peer.peerStatic.toHex()) }
    }

    /** The screen has opened the chat with the phone that just paired. */
    fun openedPaired() = _state.update { it.copy(justPaired = null) }

    // ---------- texts ----------

    /** The latest texts with a peer, oldest first, kept up to date. */
    fun messages(key: String): Flow<List<ChatLine>> = store.messagesWith(key.hexToBytes(), SHOWN_MESSAGES).map { rows ->
        rows.map { ChatLine(it.id, it.body, it.outgoing, it.delivered, it.sentAtMs) }
    }

    /** The user has seen a peer's texts up to [upTo] (a [ChatLine.id]). */
    fun markRead(key: String, upTo: Long) {
        attempt("Could not update the chat") { store.markRead(key.hexToBytes(), upTo) }
    }

    // ---------- sessions ----------

    /** Connect now: to [address] if one is typed, otherwise where discovery saw the peer. */
    fun connect(peer: PeerRow, address: String) {
        if (peer.key in state.value.connecting) return
        dismissNotice()
        held -= peer.key
        attempt("Could not connect") {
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
        connections[peer.key]?.close()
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
     * lost goes again on the next, and the other phone ignores the repeat.
     */
    private suspend fun sendOutbox(connection: PeerConnection) {
        var last = 0L
        store.outbox(connection.peerStatic).collect { waiting ->
            for (text in waiting) {
                if (text.id <= last) continue
                connection.sendText(text.messageId, text.body, text.sentAtMs)
                last = text.id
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
        if ((key in held && !connection.outgoing) || simultaneous) {
            connection.close()
            return
        }
        connections.put(key, connection)?.close()
        attachedAt[key] = SystemClock.elapsedRealtime()
        _state.update { it.copy(connected = it.connected + key) }
        viewModelScope.launch {
            try {
                coroutineScope {
                    launch { sendOutbox(connection) }
                    connection.run { event ->
                        // A text is acknowledged once this returns, so store it first.
                        when (event) {
                            is PeerEvent.TextReceived ->
                                store.addReceived(connection.peerStatic, event.messageId, event.body, event.sentAtMs)
                            is PeerEvent.Delivered -> store.markDelivered(connection.peerStatic, event.messageIds)
                        }
                    }
                }
            } catch (_: IOException) {
            } catch (_: CoreException) {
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
    private fun attempt(what: String, block: suspend () -> Unit): Job = viewModelScope.launch {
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

    private fun loadIdentity(): Identity = guardKeystore { identities.loadOrCreate() }

    /** Keystore failures join the I/O errors that callers already handle. */
    private fun <T> guardKeystore(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IOException("this phone's secure storage failed", e)
    }

    private fun deviceName(): String =
        Settings.Global.getString(getApplication<Application>().contentResolver, Settings.Global.DEVICE_NAME)
            ?: Build.MODEL

    /**
     * Keep a name short and printable: the other phone picks its own, and ours
     * has to fit in a QR code that is easy to scan.
     */
    private fun cleanName(name: String): String = name
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .trim().take(40)
        .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        .ifEmpty { "Unnamed phone" }

    companion object {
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

        /** Texts a chat shows, newest last. Older ones stay stored. */
        private const val SHOWN_MESSAGES = 500

        private const val INVITE_SCHEME = "pairline://pair?"
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
