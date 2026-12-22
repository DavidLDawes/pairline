// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** Chooses the network an outgoing connection uses. */
fun interface SocketBinder {
    /**
     * Bind [socket], not yet connected, for a connection to [endpoint]. Throws
     * [IOException] if there is no network it may use. Called on an I/O thread.
     */
    fun bind(socket: Socket, endpoint: Endpoint)

    companion object {
        /** Leave it to the system, as on a computer. */
        val ANY = SocketBinder { _, _ -> }
    }
}

/**
 * Sends connections only over Wi-Fi or Ethernet, never over mobile data or a
 * VPN (docs/design.md, "Network quirks"). It picks the network with a route
 * to the address, or else the first one. Watches the networks from creation
 * until [close].
 */
class LocalNetworks(context: Context) : SocketBinder, Closeable {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val links = ConcurrentHashMap<Network, LinkProperties>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            links[network] = properties
        }

        override fun onLost(network: Network) {
            links.remove(network)
        }
    }

    init {
        // The default request excludes VPNs, as for lanAddresses.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        manager.registerNetworkCallback(request, callback)
    }

    override fun bind(socket: Socket, endpoint: Endpoint) {
        // An IP literal, so this never looks anything up.
        val target = InetAddress.getByName(endpoint.host)
        val known = links.entries.toList()
        val network = known.firstOrNull { (_, link) -> link.routes.any { !it.isDefaultRoute && it.matches(target) } }?.key
            ?: known.firstOrNull()?.key
            ?: throw IOException("this phone isn't on Wi-Fi")
        network.bindSocket(socket)
    }

    override fun close() = manager.unregisterNetworkCallback(callback)
}
