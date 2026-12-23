// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.discoveryTag
import io.github.davidldawes.pairline.core.discoveryWindow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A paired peer's public key and pair secret, for building tags. */
class PeerSecret(val publicKey: ByteArray, val pairSecret: ByteArray)

/**
 * The discovery tags for one 10-minute window (see docs/protocol.md): the
 * ones this phone publishes, and the ones it accepts from each peer. Built
 * from the pair secrets, which it doesn't keep.
 */
class DiscoveryTags private constructor(
    val window: Long,
    /** This phone's tags, one per peer, as lowercase hex. */
    val published: List<String>,
    /** Every tag a peer may publish in this window or the ones either side, to its public key. */
    private val expected: Map<String, ByteArray>,
) {
    /** The peer that published one of [tags], or null if none is ours. */
    fun match(tags: Collection<String>): ByteArray? = tags.firstNotNullOfOrNull { expected[it] }

    /** The TXT attributes to advertise. */
    fun attributes(): Map<String, String> = buildMap {
        put("v", "1")
        published.chunked(TAGS_PER_ATTRIBUTE).forEachIndexed { i, chunk ->
            put(if (i == 0) "t" else "t${i + 1}", chunk.joinToString(""))
        }
    }

    /** Built for the same window, phone and pairings, so advertising again would change nothing. */
    fun sameAs(other: DiscoveryTags): Boolean =
        window == other.window && published == other.published && expected.keys == other.expected.keys

    companion object {
        const val SERVICE_TYPE = "_pairline._tcp"

        /** Each TXT string holds at most 255 bytes: "t=" and 15 tags of 16 hex digits. */
        private const val TAGS_PER_ATTRIBUTE = 15

        /** Android allows about 1,300 bytes of TXT data in all, so five strings. */
        const val MAX_TAGS = 5 * TAGS_PER_ATTRIBUTE

        private const val TAG_HEX = 16

        fun window(nowMs: Long): Long = discoveryWindow((nowMs / 1000).toULong()).toLong()

        /**
         * Tags for [window]. Only the first [MAX_TAGS] peers get a published
         * tag, but every peer is recognised. Doesn't wipe the secrets.
         */
        fun build(ownPublicKey: ByteArray, peers: List<PeerSecret>, window: Long): DiscoveryTags {
            val published = peers.take(MAX_TAGS).map { tag(it.pairSecret, ownPublicKey, window) }
            val expected = HashMap<String, ByteArray>()
            for (peer in peers) {
                for (w in window - 1..window + 1) expected[tag(peer.pairSecret, peer.publicKey, w)] = peer.publicKey
            }
            return DiscoveryTags(window, published, expected)
        }

        /** The tags in an advert's TXT attributes. Anything malformed is skipped. */
        fun parse(attributes: Map<String, ByteArray?>): List<String> {
            if (attributes["v"]?.decodeToString() != "1") return emptyList()
            return attributes.filterKeys { it == "t" || (it.startsWith("t") && it.drop(1).toIntOrNull() != null) }
                .values.filterNotNull()
                .map { it.decodeToString() }
                .filter { it.length % TAG_HEX == 0 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                .flatMap { it.chunked(TAG_HEX) }
        }

        private fun tag(secret: ByteArray, sender: ByteArray, window: Long): String =
            discoveryTag(secret, sender, window.toULong()).toHex()
    }
}

/** The current discovery window, then each new one as it starts. */
fun discoveryWindows(clock: () -> Long = System::currentTimeMillis): Flow<Long> = flow {
    var last: Long? = null
    while (true) {
        val now = clock()
        val window = DiscoveryTags.window(now)
        if (window != last) emit(window)
        last = window
        // A delay can end a little early, hence the margin and the check above.
        delay((window + 1) * WINDOW_MS - now + 50)
    }
}

private const val WINDOW_MS = 600_000L

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
