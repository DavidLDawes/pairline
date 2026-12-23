// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.isIpAddress

/** An IP literal and TCP port. Never a host name, so using one never needs DNS. */
data class Endpoint(val host: String, val port: Int) {
    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        /** Parse `192.168.1.5:4000` or `[fd00::1]:4000`; null if it is neither. */
        fun parse(text: String): Endpoint? {
            val trimmed = text.trim()
            val port = trimmed.substringAfterLast(':', "")
                .takeIf { it.length in 1..5 && it.all { c -> c in '0'..'9' } }
                ?.toInt()
                ?.takeIf { it in 1..65535 }
                ?: return null
            val address = trimmed.substringBeforeLast(':')
            val host = if (address.startsWith("[") && address.endsWith("]")) {
                address.substring(1, address.length - 1).takeIf(::isIpv6)
            } else {
                address.takeIf(::isIpv4)
            }
            return host?.let { Endpoint(it, port) }
        }

        /** True for an IPv4 or IPv6 literal. */
        fun isIpLiteral(host: String): Boolean = isIpAddress(host)

        private fun isIpv4(host: String): Boolean = ':' !in host && isIpAddress(host)

        // Checked in full: Android looks a malformed one up like a host name.
        private fun isIpv6(host: String): Boolean = ':' in host && isIpAddress(host)
    }
}
