// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.PairingCandidate
import io.github.davidldawes.pairline.core.PairingHost
import io.github.davidldawes.pairline.core.PairingJoiner
import io.github.davidldawes.pairline.core.WifiHotspot
import io.github.davidldawes.pairline.core.parseInvite
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** How long an invite waits for a joiner; the core enforces the same limit. */
private const val INVITE_TTL_MS = 120_000L

/** How long the host's Accept prompt stays up before it counts as Decline. */
private const val DECISION_TIMEOUT_MS = 60_000L

/** A newly paired device, to be stored. [pairSecret] is wiped after the save callback. */
class NewPeer(val peerStatic: ByteArray, val pairSecret: ByteArray, val displayName: String)

/** The other phone hung up before the pairing finished. */
class PairingAbandoned : IOException("the other phone stopped pairing")

/** None of the addresses in the invite answered. */
class HostUnreachable(cause: IOException) : IOException("couldn't reach the other phone", cause)

/** How far a pairing got, for saying where one failed. No step involves secrets. */
enum class PairingStep(val doing: String) {
    HOTSPOT("starting the hotspot"),
    WAITING("waiting for the other phone"),
    JOINING("joining the hotspot"),
    CONNECTING("connecting"),
    HANDSHAKE("in the handshake"),
    DECIDING("waiting for the decision"),
    SAVING("saving the pairing"),
    ANSWERING("sending the decision"),
}

/**
 * Host one pairing on [server], closing it at the end. The invite is good for
 * one attempt: any handshake failure ends the pairing.
 *
 * [onInvite] gets the invite to show. [decide] asks the user, and [save]
 * stores the peer if they accept. Returns whether they did. If the joiner
 * hangs up first, this throws [PairingAbandoned]; if that happens after
 * [save] but before the joiner can have the answer, [forget] undoes it.
 * [step] hears how far it got.
 *
 * With a [hotspot], the invite has the joiner join it first; [addresses] are
 * then this phone's on it, and [sessionPort] is where the joiner can connect
 * once paired. Only connections that [filter] allows are answered.
 */
suspend fun hostPairing(
    server: ServerSocket,
    addresses: List<String>,
    device: LocalDevice,
    onInvite: (String) -> Unit,
    decide: suspend (PairingCandidate) -> Boolean,
    save: suspend (NewPeer) -> Unit,
    forget: suspend (peerStatic: ByteArray) -> Unit = {},
    step: (PairingStep) -> Unit = {},
    hotspot: WifiHotspot? = null,
    sessionPort: Int? = null,
    filter: SocketFilter = SocketFilter.ANY,
): Boolean = server.use {
    val host = device.withIdentity {
        PairingHost(it, addresses, server.localPort.toUShort(), device.hello, hotspot, sessionPort?.toUShort())
    }
    host.use {
        step(PairingStep.WAITING)
        onInvite(host.inviteUri())
        val (connection, candidate) = withTimeoutOrNull(INVITE_TTL_MS) { awaitJoiner(server, host, filter, step) }
            ?: throw IOException("the invite expired")
        connection.use { answer(connection, host, candidate, decide, save, forget, step) }
    }
}

private suspend fun answer(
    connection: FramedConnection,
    host: PairingHost,
    candidate: PairingCandidate,
    decide: suspend (PairingCandidate) -> Boolean,
    save: suspend (NewPeer) -> Unit,
    forget: suspend (ByteArray) -> Unit,
    step: (PairingStep) -> Unit,
): Boolean = coroutineScope {
    // The joiner sends nothing more, so a read that ends means it hung up:
    // its user cancelled, it gave up waiting, or it lost the network.
    val hangUp = async { runCatching { connection.receive() } }
    try {
        step(PairingStep.DECIDING)
        val choice = async { withTimeoutOrNull(DECISION_TIMEOUT_MS) { decide(candidate) } ?: false }
        val accepted = select {
            choice.onAwait { it }
            hangUp.onAwait { null }
        }
        if (accepted == null) {
            choice.cancel()
            throw PairingAbandoned()
        }
        val decision = host.decide(accepted)
        val secret = decision.pairSecret
        // Save first: if the send fails, the joiner just has nothing
        // stored. The other order could leave the joiner alone paired.
        if (secret != null) {
            step(PairingStep.SAVING)
            try {
                save(NewPeer(candidate.peerStatic, secret, candidate.hello.displayName))
            } finally {
                secret.fill(0)
            }
        }
        step(PairingStep.ANSWERING)
        try {
            if (hangUp.isCompleted) throw PairingAbandoned()
            connection.send(decision.message)
        } catch (e: IOException) {
            // The joiner was gone before the answer reached it, so it stored
            // nothing; neither should this phone.
            if (secret != null) forget(candidate.peerStatic)
            throw if (hangUp.isCompleted) PairingAbandoned() else e
        }
        accepted
    } finally {
        hangUp.cancel()
    }
}

private suspend fun awaitJoiner(
    server: ServerSocket,
    host: PairingHost,
    filter: SocketFilter,
    step: (PairingStep) -> Unit,
): Pair<FramedConnection, PairingCandidate> {
    while (true) {
        val connection = server.acceptFramed(filter)
        // Nothing has touched the invite until a first message arrives, so a
        // connection that sends none doesn't use it up.
        val first = try {
            handshake(connection) { connection.receive() }
        } catch (_: IOException) {
            continue
        }
        step(PairingStep.HANDSHAKE)
        return handshake(connection) {
            connection.send(host.readFirst(first))
            connection to host.readFinal(connection.receive())
        }
    }
}

/**
 * Join a pairing from an invite, trying each of its addresses in turn.
 *
 * [onCandidate] gets the host's name and check code to show while the host's
 * user decides. Returns whether they accepted. [step] hears how far it got.
 */
suspend fun joinPairing(
    inviteUri: String,
    device: LocalDevice,
    onCandidate: (PairingCandidate) -> Unit,
    binder: SocketBinder = SocketBinder.ANY,
    step: (PairingStep) -> Unit = {},
    save: suspend (NewPeer) -> Unit,
): Boolean {
    step(PairingStep.CONNECTING)
    val invite = parseInvite(inviteUri)
    val endpoints = invite.addrs.filter(Endpoint::isIpLiteral).map { Endpoint(it, invite.port.toInt()) }
    return connectToAny(endpoints, binder).use { connection ->
        device.withIdentity { PairingJoiner(it, inviteUri, device.hello) }.use { joiner ->
            step(PairingStep.HANDSHAKE)
            val candidate = handshake(connection) {
                connection.send(joiner.firstMessage())
                val reply = joiner.readReply(connection.receive())
                connection.send(reply.message)
                reply.peer
            }
            onCandidate(candidate)
            step(PairingStep.DECIDING)
            val decision = handshake(connection, DECISION_TIMEOUT_MS + HANDSHAKE_TIMEOUT_MS) { connection.receive() }
            val secret = joiner.readDecision(decision)
            if (secret != null) {
                step(PairingStep.SAVING)
                try {
                    save(NewPeer(candidate.peerStatic, secret, candidate.hello.displayName))
                } finally {
                    secret.fill(0)
                }
            }
            secret != null
        }
    }
}

private suspend fun connectToAny(endpoints: List<Endpoint>, binder: SocketBinder): FramedConnection {
    var failure = IOException("the invite has no usable address")
    for (endpoint in endpoints) {
        try {
            return FramedConnection.connect(endpoint, timeoutMs = 3_000, binder = binder)
        } catch (e: IOException) {
            failure = e
        }
    }
    throw if (failure is SocketException || failure is SocketTimeoutException) HostUnreachable(failure) else failure
}
