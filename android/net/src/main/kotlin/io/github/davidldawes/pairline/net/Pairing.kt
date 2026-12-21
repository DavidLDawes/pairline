// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.PairingCandidate
import io.github.davidldawes.pairline.core.PairingHost
import io.github.davidldawes.pairline.core.PairingJoiner
import io.github.davidldawes.pairline.core.parseInvite
import java.io.IOException
import java.net.ServerSocket
import kotlinx.coroutines.withTimeoutOrNull

/** How long an invite waits for a joiner; the core enforces the same limit. */
private const val INVITE_TTL_MS = 120_000L

/** How long the host's Accept prompt stays up before it counts as Decline. */
private const val DECISION_TIMEOUT_MS = 60_000L

/** A newly paired device, to be stored. [pairSecret] is wiped after the save callback. */
class NewPeer(val peerStatic: ByteArray, val pairSecret: ByteArray, val displayName: String)

/**
 * Host one pairing on [server], closing it at the end. The invite is good for
 * one attempt: any handshake failure ends the pairing.
 *
 * [onInvite] gets the invite to show. [decide] asks the user, and [save]
 * stores the peer if they accept. Returns whether they did.
 */
suspend fun hostPairing(
    server: ServerSocket,
    addresses: List<String>,
    device: LocalDevice,
    onInvite: (String) -> Unit,
    decide: suspend (PairingCandidate) -> Boolean,
    save: suspend (NewPeer) -> Unit,
): Boolean = server.use {
    val host = device.withIdentity { PairingHost(it, addresses, server.localPort.toUShort(), device.hello) }
    host.use {
        onInvite(host.inviteUri())
        val (connection, candidate) = withTimeoutOrNull(INVITE_TTL_MS) { awaitJoiner(server, host) }
            ?: throw IOException("the invite expired")
        connection.use {
            val accepted = withTimeoutOrNull(DECISION_TIMEOUT_MS) { decide(candidate) } ?: false
            val decision = host.decide(accepted)
            // Save first: if the send fails, the joiner just has nothing
            // stored. The other order could leave the joiner alone paired.
            decision.pairSecret?.let { secret ->
                try {
                    save(NewPeer(candidate.peerStatic, secret, candidate.hello.displayName))
                } finally {
                    secret.fill(0)
                }
            }
            connection.send(decision.message)
            accepted
        }
    }
}

private suspend fun awaitJoiner(server: ServerSocket, host: PairingHost): Pair<FramedConnection, PairingCandidate> {
    while (true) {
        val connection = server.acceptFramed()
        // Nothing has touched the invite until a first message arrives, so a
        // connection that sends none doesn't use it up.
        val first = try {
            handshake(connection) { connection.receive() }
        } catch (_: IOException) {
            continue
        }
        return handshake(connection) {
            connection.send(host.readFirst(first))
            connection to host.readFinal(connection.receive())
        }
    }
}

/**
 * Join a pairing from an invite. [address] overrides the invite's own
 * addresses, for networks where the host can't know how it is reached.
 *
 * [onCandidate] gets the host's name and check code to show while the host's
 * user decides. Returns whether they accepted.
 */
suspend fun joinPairing(
    inviteUri: String,
    address: Endpoint?,
    device: LocalDevice,
    onCandidate: (PairingCandidate) -> Unit,
    save: suspend (NewPeer) -> Unit,
): Boolean {
    val invite = parseInvite(inviteUri)
    val endpoints = address?.let(::listOf)
        ?: invite.addrs.filter(Endpoint::isIpLiteral).map { Endpoint(it, invite.port.toInt()) }
    return connectToAny(endpoints).use { connection ->
        device.withIdentity { PairingJoiner(it, inviteUri, device.hello) }.use { joiner ->
            val candidate = handshake(connection) {
                connection.send(joiner.firstMessage())
                val reply = joiner.readReply(connection.receive())
                connection.send(reply.message)
                reply.peer
            }
            onCandidate(candidate)
            val decision = handshake(connection, DECISION_TIMEOUT_MS + HANDSHAKE_TIMEOUT_MS) { connection.receive() }
            val secret = joiner.readDecision(decision)
            if (secret != null) {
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

private suspend fun connectToAny(endpoints: List<Endpoint>): FramedConnection {
    var failure = IOException("the invite has no usable address")
    for (endpoint in endpoints) {
        try {
            return FramedConnection.connect(endpoint, timeoutMs = 3_000)
        } catch (e: IOException) {
            failure = e
        }
    }
    throw failure
}
