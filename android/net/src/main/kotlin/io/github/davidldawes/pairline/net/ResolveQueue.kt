// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

/**
 * Names of adverts to look up, one at a time. The newest goes first and those
 * that failed go last, so a pile of false adverts can't hold up a real one
 * that comes after them.
 */
internal class ResolveQueue {
    private val new = ArrayDeque<String>()
    private val failed = ArrayDeque<String>()

    fun add(name: String) = new.addLast(name)

    fun retry(name: String) = failed.addLast(name)

    fun remove(name: String) {
        new.remove(name)
        failed.remove(name)
    }

    fun next(): String? = new.removeLastOrNull() ?: failed.removeFirstOrNull()
}
