// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * This phone, as handshakes see it. [loadIdentity] unwraps the identity each
 * time one is needed, so the private key stays in memory only briefly.
 */
class LocalDevice(val hello: PeerHello, private val loadIdentity: () -> Identity) {
    /** This phone's public key. */
    suspend fun publicKey(): ByteArray = withIdentity { it.publicKey.copyOf() }

    internal suspend fun <T> withIdentity(block: (Identity) -> T): T = withContext(Dispatchers.IO) {
        val identity = loadIdentity()
        try {
            block(identity)
        } finally {
            identity.privateKey.fill(0)
        }
    }
}
