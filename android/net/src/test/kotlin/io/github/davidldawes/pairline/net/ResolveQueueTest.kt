// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResolveQueueTest {
    @Test
    fun newestComesFirstAndFailedOnesLast() {
        val queue = ResolveQueue()
        repeat(100) { queue.add("false $it") }
        assertEquals("false 99", queue.next())
        queue.retry("false 99")
        queue.add("real")
        assertEquals("real", queue.next())
        assertEquals("false 98", queue.next())
        repeat(98) { queue.next() }
        assertEquals("false 99", queue.next())
        assertNull(queue.next())
    }

    @Test
    fun removedNamesAreNotLookedUp() {
        val queue = ResolveQueue()
        queue.add("gone")
        queue.retry("gone too")
        queue.remove("gone")
        queue.remove("gone too")
        assertNull(queue.next())
    }
}
