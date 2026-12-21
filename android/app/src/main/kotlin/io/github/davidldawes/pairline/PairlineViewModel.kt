// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.deviceId
import io.github.davidldawes.pairline.data.IdentityStore
import io.github.davidldawes.pairline.data.PeerTable
import io.github.davidldawes.pairline.net.Endpoint
import io.github.davidldawes.pairline.net.LocalDevice
import io.github.davidldawes.pairline.net.NewPeer
import io.github.davidldawes.pairline.net.PeerConnection
import io.github.davidldawes.pairline.net.PeerEvent
import io.github.davidldawes.pairline.net.SessionListener
import io.github.davidldawes.pairline.net.hostPairing
import io.github.davidldawes.pairline.net.joinPairing
import io.github.davidldawes.pairline.net.lanAddresses
import io.github.davidldawes.pairline.net.withServer
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One paired phone. [key] is its public key in hex. */
data class PeerRow(val key: String, val name: String, val deviceId: String)

data class ChatLine(val id: String, val body: String, val mine: Boolean)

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
    val peers: List<PeerRow> = emptyList(),
    val pairing: PairingState = PairingState.Idle,
    val connecting: Set<String> = emptySet(),
    val connected: Set<String> = emptySet(),
    val chats: Map<String, List<ChatLine>> = emptyMap(),
    val delivered: Set<String> = emptySet(),
    val notice: String? = null,
)

/** Everything here runs on the main thread; the net module moves I/O off it. */
class PairlineViewModel(application: Application) : AndroidViewModel(application) {
    private val identities = IdentityStore(application)
    private val peerTable = PeerTable(application)
    private val device = LocalDevice(
        PeerHello(displayName = cleanName(deviceName()), deviceModel = Build.MODEL, protocolVersion = 1u),
        ::loadIdentity,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val connections = mutableMapOf<String, PeerConnection>()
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
                deviceId(identity.publicKey).toHex()
            }
            _state.update { it.copy(deviceId = id) }
            refreshPeers()
        }
    }

    // ---------- listening ----------

    /** Accept paired phones. Call while the app is in the foreground. */
    fun startListening() {
        if (listening?.isActive == true) return
        listening = attempt("Stopped listening") {
            try {
                withServer(DEFAULT_PORT) { server ->
                    _state.update { it.copy(port = server.localPort) }
                    SessionListener(device, peerTable).run(server, ::attach)
                }
            } finally {
                _state.update { it.copy(port = null) }
            }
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
        withContext(Dispatchers.IO) {
            guardKeystore { peerTable.save(peer.peerStatic, peer.pairSecret, cleanName(peer.displayName)) }
        }
        refreshPeers()
    }

    private suspend fun refreshPeers() {
        val peers = withContext(Dispatchers.IO) {
            guardKeystore { peerTable.list() }.map {
                PeerRow(it.publicKey.toHex(), it.displayName, deviceId(it.publicKey).toHex().take(8))
            }
        }
        _state.update { it.copy(peers = peers) }
    }

    // ---------- sessions ----------

    fun connect(peer: PeerRow, address: String) {
        if (peer.key in state.value.connecting) return
        dismissNotice()
        _state.update { it.copy(connecting = it.connecting + peer.key) }
        attempt("Could not connect") {
            try {
                val endpoint = parseEndpoint(address)
                val publicKey = peer.key.hexToBytes()
                val secret = withContext(Dispatchers.IO) { peerTable.pairSecret(publicKey) }
                    ?: throw IOException("this phone is no longer paired")
                try {
                    attach(PeerConnection.open(endpoint, device, publicKey, secret))
                } finally {
                    secret.fill(0)
                }
            } finally {
                _state.update { it.copy(connecting = it.connecting - peer.key) }
            }
        }
    }

    fun disconnect(peer: PeerRow) {
        connections[peer.key]?.close()
    }

    fun send(peer: PeerRow, body: String) {
        val connection = connections[peer.key] ?: return
        attempt("Could not send") {
            val id = connection.sendText(body).toHex()
            addLine(peer.key, ChatLine(id, body, mine = true))
        }
    }

    /**
     * Take over a live connection. A peer has one at a time and the newest
     * wins, which is safe because both sides have already proved themselves.
     */
    private fun attach(connection: PeerConnection) {
        val key = connection.peerStatic.toHex()
        connections.put(key, connection)?.close()
        _state.update { it.copy(connected = it.connected + key) }
        viewModelScope.launch {
            try {
                connection.run { event ->
                    when (event) {
                        is PeerEvent.TextReceived ->
                            addLine(key, ChatLine(event.messageId.toHex(), event.body, mine = false))
                        is PeerEvent.Delivered -> _state.update { state ->
                            state.copy(delivered = state.delivered + event.messageIds.map { it.toHex() })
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

    private fun addLine(key: String, line: ChatLine) = _state.update { state ->
        val lines = state.chats[key].orEmpty()
        // A repeated message ID is a resend, not a new message.
        if (lines.any { it.id == line.id && it.mine == line.mine }) return@update state
        state.copy(chats = state.chats + (key to lines + line))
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

        private const val INVITE_SCHEME = "pairline://pair?"
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
