// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * This phone's Wi-Fi and Ethernet addresses, IPv4 first, as they change.
 * Never mobile data or VPNs, which the default request excludes.
 */
fun lanAddresses(context: Context): Flow<List<String>> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        // Callbacks arrive one at a time, so a plain map is enough.
        private val links = LinkedHashMap<Network, LinkProperties>()

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            links[network] = properties
            trySend(addressesOf(links.values))
        }

        override fun onLost(network: Network) {
            links.remove(network)
            trySend(addressesOf(links.values))
        }
    }
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build()
    manager.registerNetworkCallback(request, callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.conflate().distinctUntilChanged()

private fun addressesOf(links: Collection<LinkProperties>): List<String> = links
    .flatMap { it.linkAddresses }
    .map { it.address }
    .filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
    .mapNotNull { it.hostAddress?.substringBefore('%') }
    .distinct()
    .sortedBy { ':' in it }
