// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

/**
 * How much one paired phone may add to this phone's storage without its user
 * agreeing to it, as texts and file offers. [burst] bytes go straight
 * through, far more than people write; after that it is [perSecond], so a
 * misbehaving phone can't fill the storage before anyone notices. The caller
 * waits before reading on, which makes the sender wait too: nothing is lost.
 */
class Allowance(
    private val burst: Long = 4L * 1024 * 1024,
    private val perSecond: Long = 4L * 1024,
    private val nowMs: () -> Long,
) {
    private var left = burst.toDouble()
    private var countedAt = nowMs()

    /** Count something of [bytes] just stored. Returns how long to wait, in ms, before taking more. */
    @Synchronized
    fun use(bytes: Int): Long {
        val now = nowMs()
        left = minOf(burst.toDouble(), left + (now - countedAt) * perSecond / 1000.0)
        countedAt = now
        left -= bytes + ROW_BYTES
        return if (left >= 0) 0 else (-left * 1000 / perSecond).toLong() + 1
    }

    private companion object {
        /** What storing anything costs besides its contents, generously. */
        const val ROW_BYTES = 1024
    }
}
