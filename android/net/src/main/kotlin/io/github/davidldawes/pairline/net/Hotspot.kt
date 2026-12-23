// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.davidldawes.pairline.core.WifiHotspot
import io.github.davidldawes.pairline.core.WifiSecurity
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long a started hotspot may take to get its own address. */
private const val ADDRESS_TIMEOUT_MS = 10_000L

/**
 * How long the user has to agree to join a hotspot, and the phone to join it.
 * Android searches for 30 s and then offers to try again; the invite lasts
 * 120 s, so a later join would be no use.
 */
private const val JOIN_TIMEOUT_MS = 100_000L

/**
 * A Wi-Fi hotspot on this phone that only links phones: no internet, a random
 * name and password, gone once closed. For networks that keep phones apart
 * (docs/design.md, "Network quirks").
 */
class HostedHotspot private constructor(
    /** What the other phone needs to join. Never log it: it has the password. */
    val wifi: WifiHotspot,
    /** This phone's addresses on it, likeliest first. */
    val addresses: List<String>,
    private val reservation: WifiManager.LocalOnlyHotspotReservation,
) : Closeable {
    override fun close() = reservation.close()

    companion object {
        /**
         * Start one. The caller must hold NEARBY_WIFI_DEVICES, or before
         * Android 13 ACCESS_FINE_LOCATION with location turned on.
         * [onStopped] runs on the main thread if Android stops it later.
         */
        suspend fun start(context: Context, onStopped: () -> Unit): HostedHotspot {
            val reservation = reserve(context, onStopped)
            try {
                val addresses = withTimeoutOrNull(ADDRESS_TIMEOUT_MS) {
                    var found = hotspotAddresses(context)
                    while (found.isEmpty()) {
                        delay(200)
                        found = hotspotAddresses(context)
                    }
                    found
                } ?: throw IOException("the hotspot got no address")
                return HostedHotspot(describe(reservation), addresses, reservation)
            } catch (e: Throwable) {
                reservation.close()
                throw e
            }
        }

        private suspend fun reserve(context: Context, onStopped: () -> Unit): WifiManager.LocalOnlyHotspotReservation =
            suspendCancellableCoroutine { waiting ->
                val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                    // There is no way to cancel the request, so a late start is closed.
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) =
                        waiting.resume(reservation) { _, late, _ -> late.close() }

                    override fun onStopped() = onStopped()

                    override fun onFailed(reason: Int) {
                        if (waiting.isActive) waiting.resumeWithException(IOException(failure(reason)))
                    }
                }
                try {
                    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                    wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
                } catch (e: SecurityException) {
                    waiting.resumeWithException(IOException("Android didn't allow it", e))
                } catch (e: IllegalStateException) {
                    waiting.resumeWithException(IOException("one is already starting", e))
                }
            }

        private fun failure(reason: Int) = when (reason) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no free Wi-Fi channel"
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                "turn off this phone's normal hotspot first"
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "this phone doesn't allow hotspots"
            else -> "Android couldn't start it"
        }

        @Suppress("DEPRECATION") // The replacements need API 30 and 33.
        private fun describe(reservation: WifiManager.LocalOnlyHotspotReservation): WifiHotspot {
            if (Build.VERSION.SDK_INT < 30) {
                val config = reservation.wifiConfiguration ?: throw IOException("the hotspot has no name")
                val key = config.preSharedKey.orEmpty().removeSurrounding("\"")
                val security = if (key.isEmpty()) WifiSecurity.OPEN else WifiSecurity.WPA2
                return WifiHotspot(config.SSID.orEmpty().removeSurrounding("\""), key, security)
            }
            val config = reservation.softApConfiguration
            val security = when (config.securityType) {
                SoftApConfiguration.SECURITY_TYPE_OPEN -> WifiSecurity.OPEN
                SoftApConfiguration.SECURITY_TYPE_WPA2_PSK,
                SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION,
                -> WifiSecurity.WPA2
                SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> WifiSecurity.WPA3
                else -> throw IOException("the hotspot uses security that Pairline doesn't know")
            }
            return WifiHotspot(config.ssid.orEmpty(), config.passphrase.orEmpty(), security)
        }

        /**
         * Android doesn't say which address the hotspot has. It is a private
         * IPv4 address on an interface that belongs to no network the phone
         * is itself connected to (mobile data, Wi-Fi, a VPN). Newer versions
         * list the hotspot as a network too, marked local.
         */
        private suspend fun hotspotAddresses(context: Context): List<String> = withContext(Dispatchers.IO) {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION") // Its replacement is a callback; this is one look.
            val joined = manager.allNetworks
                .filterNot { manager.getNetworkCapabilities(it)?.hasCapability(LOCAL_NETWORK) == true }
                .mapNotNull { manager.getLinkProperties(it)?.interfaceName }
                .toSet()
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.name !in joined }
                .sortedBy { nic -> WIFI_NAMES.none { nic.name.startsWith(it) } }
                .flatMap { it.inetAddresses.asSequence() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .toList()
        }

        /** Since API 35. Older versions answer that no network has it. */
        @SuppressLint("InlinedApi")
        private const val LOCAL_NETWORK = NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK

        /** What Wi-Fi interfaces are called; Bluetooth or USB sharing comes after them. */
        private val WIFI_NAMES = listOf("wlan", "ap", "swlan", "softap", "wifi")
    }
}

/**
 * The other phone's hotspot, joined for this app only: the rest of the phone
 * may keep its own network. Closing leaves it. Binds sockets to it.
 */
@TargetApi(29)
class JoinedHotspot private constructor(
    private val network: Network,
    private val manager: ConnectivityManager,
    private val callback: ConnectivityManager.NetworkCallback,
) : SocketBinder, Closeable {
    /** This phone's addresses on it now. */
    val addresses: List<String>
        get() = manager.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { it.address.hostAddress }

    override fun bind(socket: Socket, endpoint: Endpoint) = network.bindSocket(socket)

    override fun close() {
        try {
            manager.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Closed before.
        }
    }

    companion object {
        /**
         * Join [wifi]. Android asks the user first. [onLost] runs on the main
         * thread if the hotspot goes away later.
         */
        suspend fun join(context: Context, wifi: WifiHotspot, onLost: () -> Unit): JoinedHotspot =
            withTimeoutOrNull(JOIN_TIMEOUT_MS) { request(context, wifi, onLost) }
                ?: throw IOException("couldn't join the other phone's hotspot in time")

        private suspend fun request(context: Context, wifi: WifiHotspot, onLost: () -> Unit): JoinedHotspot {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val specifier = try {
                WifiNetworkSpecifier.Builder().setSsid(wifi.ssid).apply {
                    when (wifi.security) {
                        WifiSecurity.OPEN -> {}
                        WifiSecurity.WPA2 -> setWpa2Passphrase(wifi.passphrase)
                        WifiSecurity.WPA3 -> setWpa3Passphrase(wifi.passphrase)
                    }
                }.build()
            } catch (_: IllegalArgumentException) {
                // The core checks these, but Android has the last word. No
                // cause: its message could quote the password.
                throw IOException("the code's hotspot details aren't valid")
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            return suspendCancellableCoroutine { waiting ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (waiting.isActive) waiting.resume(JoinedHotspot(network, manager, this))
                    }

                    override fun onUnavailable() {
                        if (waiting.isActive) {
                            waiting.resumeWithException(IOException("this phone didn't join the other phone's hotspot"))
                        }
                    }

                    override fun onLost(network: Network) = onLost()
                }
                waiting.invokeOnCancellation { manager.unregisterNetworkCallback(callback) }
                manager.requestNetwork(request, callback, Handler(Looper.getMainLooper()))
            }
        }
    }
}
