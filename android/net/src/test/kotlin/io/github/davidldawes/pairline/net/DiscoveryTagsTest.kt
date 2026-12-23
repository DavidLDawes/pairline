// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.generateIdentity
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryTagsTest {
    private val ann = generateIdentity().publicKey
    private val bob = generateIdentity().publicKey
    private val cat = generateIdentity().publicKey
    private val annBob = ByteArray(32) { 1 }
    private val annCat = ByteArray(32) { 2 }

    private fun annTags(window: Long) = DiscoveryTags.build(ann, listOf(PeerSecret(bob, annBob), PeerSecret(cat, annCat)), window)
    private fun bobTags(window: Long) = DiscoveryTags.build(bob, listOf(PeerSecret(ann, annBob)), window)

    /** What another phone reads back from an advert. */
    private fun advertised(tags: DiscoveryTags) =
        DiscoveryTags.parse(tags.attributes().mapValues { it.value.encodeToByteArray() })

    @Test
    fun pairedPhonesRecogniseEachOther() {
        assertArrayEquals(ann, bobTags(100).match(advertised(annTags(100))))
        assertArrayEquals(bob, annTags(100).match(advertised(bobTags(100))))
    }

    @Test
    fun theTwoDirectionsPublishDifferentTags() {
        val fromAnn = annTags(100).published.toSet()
        val fromBob = bobTags(100).published.toSet()
        assertTrue(fromAnn.intersect(fromBob).isEmpty())
        // Ann's own advert doesn't look like a peer to her.
        assertNull(annTags(100).match(advertised(annTags(100))))
    }

    @Test
    fun clocksMayDifferByOneWindow() {
        val bobSees = bobTags(100)
        for (w in 99L..101L) assertArrayEquals(ann, bobSees.match(advertised(annTags(w))))
        assertNull(bobSees.match(advertised(annTags(98))))
        assertNull(bobSees.match(advertised(annTags(102))))
    }

    @Test
    fun tagsChangeOnlyWithTheWindowOrThePairings() {
        assertTrue(annTags(100).sameAs(annTags(100)))
        assertFalse(annTags(100).sameAs(annTags(101)))
        assertFalse(annTags(100).sameAs(DiscoveryTags.build(ann, emptyList(), 100)))
        // Pairing again replaces the secret.
        assertFalse(annTags(100).sameAs(DiscoveryTags.build(ann, listOf(PeerSecret(bob, ByteArray(32) { 9 })), 100)))
    }

    @Test
    fun strangersAreNotRecognised() {
        val stranger = DiscoveryTags.build(cat, listOf(PeerSecret(ann, ByteArray(32) { 9 })), 100)
        assertNull(bobTags(100).match(advertised(stranger)))
        assertNull(bobTags(100).match(advertised(annTags(100)).map { it.reversed() }))
    }

    @Test
    fun manyPeersFitInTheTxtRecord() {
        val peers = List(80) { i -> PeerSecret(generateIdentity().publicKey, ByteArray(32) { i.toByte() }) }
        val tags = DiscoveryTags.build(ann, peers, 100)
        val attributes = tags.attributes()
        assertEquals(DiscoveryTags.MAX_TAGS, tags.published.size)
        assertTrue(attributes.all { (k, v) -> k.length + 1 + v.length <= 255 })
        assertTrue(attributes.entries.sumOf { (k, v) -> 1 + k.length + 1 + v.length } <= 1300)
        assertEquals(tags.published, advertised(tags))
        // The last peer has no published tag, but Ann still recognises it.
        val last = peers.last()
        val lastTags = DiscoveryTags.build(last.publicKey, listOf(PeerSecret(ann, last.pairSecret)), 100)
        assertArrayEquals(last.publicKey, tags.match(advertised(lastTags)))
    }

    @Test
    fun malformedAdvertsAreIgnored() {
        val good = annTags(100).published.first()
        fun parse(vararg pairs: Pair<String, String?>) =
            DiscoveryTags.parse(pairs.toMap().mapValues { it.value?.encodeToByteArray() })
        assertEquals(listOf(good), parse("v" to "1", "t" to good))
        assertEquals(emptyList<String>(), parse("v" to "2", "t" to good))
        assertEquals(emptyList<String>(), parse("t" to good))
        assertEquals(emptyList<String>(), parse("v" to "1", "t" to good.dropLast(1)))
        assertEquals(emptyList<String>(), parse("v" to "1", "t" to good.uppercase()))
        assertEquals(emptyList<String>(), parse("v" to "1", "t" to null, "tx" to good))
    }

    @Test
    fun windowsAreTenMinutes() = runBlocking {
        assertEquals(2_964_000L, DiscoveryTags.window(1_778_400_000_000))
        assertEquals(2_964_000L, DiscoveryTags.window(1_778_400_599_999))
        var now = 1_778_400_599_000L
        // A clock that jumps forward 600 ms each time it is read.
        val windows = discoveryWindows { now.also { now += 600 } }.take(2).toList()
        assertEquals(listOf(2_964_000L, 2_964_001L), windows)
    }
}
