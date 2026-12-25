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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long an invite waits for a joiner; the core enforces the same limit. */
private const val INVITE_TTL_MS = 120_000L

/** How long both users have to answer before it counts as Decline. */
private const val DECISION_TIMEOUT_MS = 60_000L

/** A newly paired device, to be stored. [pairSecret] is wiped after the save callback. */
class NewPeer(val peerStatic: ByteArray, val pairSecret: ByteArray, val displayName: String)

/** The other phone hung up before the pairing finished. */
class PairingAbandoned : IOException("the other phone stopped pairing")

/** The joiner's user said that the check codes differ. */
class CodesDiffer(message: String = "the codes didn't match") : IOException(message)

/** None of the addresses in the invite answered. */
class HostUnreachable(cause: IOException) : IOException("couldn't reach the other phone", cause)

/** How far a pairing got, for saying where one failed. No step involves secrets. */
enum class PairingStep(val doing: String) {
    HOTSPOT("starting the hotspot"),
    WAITING("waiting for the other phone"),
    JOINING("joining the hotspot"),
    CONNECTING("connecting"),
    HANDSHAKE("in the handshake"),
    COMPARING("waiting for the user to compare the codes"),
    DECIDING("waiting for the decision"),
    SAVING("saving the pairing"),
    ANSWERING("sending the decision"),
}

/**
 * Host one pairing on [server], closing it at the end. The invite is good for
 * one attempt: any handshake failure ends the pairing.
 *
 * [onInvite] gets the invite to show. [decide] asks the user, and [save]
 * stores the peer if they accept and the joiner's user confirmed the check
 * code. Returns whether both did. If the joiner hangs up first, this throws
 * [PairingAbandoned], and [CodesDiffer] if its user said no; if it hangs up
 * after [save] but before it can have the answer, [forget] undoes the save.
 * [step] hears how far it got.
 *
 * [clock] is in milliseconds and must go on while the phone sleeps: the
 * timeouts here and in the core don't, and the invite must not outlive its
 * two minutes.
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
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
): Boolean = server.use {
    val deadline = clock() + INVITE_TTL_MS
    val checkDeadline = { if (clock() > deadline) throw InviteExpired() }
    val host = device.withIdentity {
        PairingHost(it, addresses, server.localPort.toUShort(), device.hello, hotspot, sessionPort?.toUShort())
    }
    host.use {
        step(PairingStep.WAITING)
        onInvite(host.inviteUri())
        val (connection, candidate) = withTimeoutOrNull(INVITE_TTL_MS) { awaitJoiner(server, host, filter, checkDeadline, step) }
            ?: throw InviteExpired()
        connection.use { answer(connection, host, candidate, decide, save, forget, step) }
    }
}

private class InviteExpired : IOException("the invite expired")

private suspend fun answer(
    connection: FramedConnection,
    host: PairingHost,
    candidate: PairingCandidate,
    decide: suspend (PairingCandidate) -> Boolean,
    save: suspend (NewPeer) -> Unit,
    forget: suspend (ByteArray) -> Unit,
    step: (PairingStep) -> Unit,
): Boolean = coroutineScope {
    // The joiner sends its user's answer and nothing more, so a read that
    // ends after that means it hung up: its user cancelled, it gave up
    // waiting, or it lost the network.
    val confirmed = CompletableDeferred<Unit>()
    val hangUp = async {
        runCatching {
            if (!host.readConfirm(connection.receive())) throw CodesDiffer()
            confirmed.complete(Unit)
            connection.receive()
        }.exceptionOrNull() as? CodesDiffer ?: PairingAbandoned()
    }
    try {
        step(PairingStep.DECIDING)
        val choice = async {
            withTimeoutOrNull(DECISION_TIMEOUT_MS) { decide(candidate).also { if (it) confirmed.await() } } ?: false
        }
        val failure = select {
            choice.onAwait { null }
            hangUp.onAwait { it }
        }
        if (failure != null) {
            choice.cancel()
            throw failure
        }
        // Cancelling now closes the connection, but must not stop this half
        // way: it either sends the decision or forgets the peer again.
        try {
            withContext(NonCancellable) {
                finish(connection, host, candidate, choice.await(), hangUp::isCompleted, save, forget, step)
            }
        } catch (e: IOException) {
            ensureActive() // it was this phone that stopped
            throw e
        }
    } finally {
        hangUp.cancel()
    }
}

/** Store the peer if [accepted], and send the decision. */
private suspend fun finish(
    connection: FramedConnection,
    host: PairingHost,
    candidate: PairingCandidate,
    accepted: Boolean,
    hungUp: () -> Boolean,
    save: suspend (NewPeer) -> Unit,
    forget: suspend (ByteArray) -> Unit,
    step: (PairingStep) -> Unit,
): Boolean {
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
        if (hungUp()) throw PairingAbandoned()
        connection.send(decision.message)
    } catch (e: IOException) {
        // The joiner was gone before the answer reached it, so it stored
        // nothing; neither should this phone.
        if (secret != null) forget(candidate.peerStatic)
        throw if (hungUp()) PairingAbandoned() else e
    }
    return accepted
}

private suspend fun awaitJoiner(
    server: ServerSocket,
    host: PairingHost,
    filter: SocketFilter,
    checkDeadline: () -> Unit,
    step: (PairingStep) -> Unit,
): Pair<FramedConnection, PairingCandidate> {
    while (true) {
        val connection = server.acceptFramed(filter)
        // Nothing has touched the invite until a first message arrives, so a
        // connection that sends none doesn't use it up.
        val first = try {
            handshake(connection) { connection.receive() }
        } catch (_: IOException) {
            checkDeadline()
            continue
        }
        step(PairingStep.HANDSHAKE)
        return handshake(connection) {
            checkDeadline()
            connection.send(host.readFirst(first))
            val last = connection.receive()
            checkDeadline()
            val reply = host.readFinal(last)
            connection.send(reply.message)
            connection to reply.peer
        }
    }
}

/**
 * Join a pairing from an invite, trying each of its addresses in turn.
 *
 * [confirm] shows the host's name and the check code, and asks the user
 * whether the host shows the same code; if not, this throws [CodesDiffer].
 * Nothing is saved unless they say yes and the host's user accepts too.
 * Returns whether the host accepted. [step] hears how far it got.
 */
suspend fun joinPairing(
    inviteUri: String,
    device: LocalDevice,
    confirm: suspend (PairingCandidate) -> Boolean,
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
                connection.send(joiner.readReply(connection.receive()))
                joiner.readReveal(connection.receive())
            }
            confirmAndSave(connection, joiner, candidate, confirm, step, save)
        }
    }
}

private suspend fun confirmAndSave(
    connection: FramedConnection,
    joiner: PairingJoiner,
    candidate: PairingCandidate,
    confirm: suspend (PairingCandidate) -> Boolean,
    step: (PairingStep) -> Unit,
    save: suspend (NewPeer) -> Unit,
): Boolean = coroutineScope {
    step(PairingStep.COMPARING)
    // Read during the question too: the host's user may decline first, or it may hang up.
    val decision = async {
        runCatching { handshake(connection, DECISION_TIMEOUT_MS + HANDSHAKE_TIMEOUT_MS) { connection.receive() } }
    }
    val answer = async { confirm(candidate) }
    try {
        val matches = select {
            decision.onAwait { null }
            answer.onAwait { it }
        }
        if (matches != null) {
            connection.send(joiner.confirm(matches))
            // Someone in the middle could keep the answer from the host.
            if (!matches) throw CodesDiffer("the codes didn't match. If the other phone says Paired, unpair it there")
            step(PairingStep.DECIDING)
        }
        val secret = joiner.readDecision(decision.await().getOrThrow()) ?: return@coroutineScope false
        try {
            // A host waits for the confirmation before it accepts.
            if (matches == null) throw IOException("the other phone didn't wait for the codes to be compared")
            step(PairingStep.SAVING)
            // The host counts as paired now, so cancelling comes too late.
            withContext(NonCancellable) { save(NewPeer(candidate.peerStatic, secret, candidate.hello.displayName)) }
        } finally {
            secret.fill(0)
        }
        true
    } finally {
        answer.cancel()
        decision.cancel()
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
