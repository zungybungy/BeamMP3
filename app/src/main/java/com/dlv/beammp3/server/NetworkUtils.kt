package com.dlv.beammp3.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object NetworkUtils {

    private val EXCLUDED_IFACE_PREFIXES = listOf(
        "tun", "tap", "ppp", "rmnet", "ccmni", "p2p", "dummy", "v4-", "clat"
    )

    private val PREFERRED_LAN_PREFIXES = listOf("wlan", "eth", "swlan", "wifi")

    /**
     * Returns the phone's local Wi-Fi/LAN IPv4 address reachable by a Chromecast on the same LAN,
     * ignoring VPN tunnels and cellular interfaces.
     */
    fun getLocalWifiIpv4Address(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            // Prefer the active network if it is directly Wi-Fi/Ethernet and not a VPN.
            cm.activeNetwork?.let { active ->
                extractLanIpv4(cm, active)?.let { return it }
            }

            // If a VPN is active, activeNetwork points to the tunnel; inspect all networks for Wi-Fi/LAN.
            @Suppress("DEPRECATION")
            val allNetworks = cm.allNetworks
            for (network in allNetworks) {
                extractLanIpv4(cm, network)?.let { return it }
            }
        }

        // Fallback: inspect network interfaces directly (prefer wlan*/eth*, exclude VPN/cellular).
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { iface ->
                    val name = iface.name.lowercase(Locale.US)
                    iface.isUp &&
                        !iface.isLoopback &&
                        !iface.isVirtual &&
                        EXCLUDED_IFACE_PREFIXES.none { name.startsWith(it) }
                }

            val preferredIp = interfaces
                .filter { iface ->
                    val name = iface.name.lowercase(Locale.US)
                    PREFERRED_LAN_PREFIXES.any { name.startsWith(it) }
                }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
            if (preferredIp != null) return preferredIp.hostAddress

            interfaces
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private fun extractLanIpv4(cm: ConnectivityManager, network: Network): String? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val isLan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLan) return null

        val addresses = cm.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.filter { !it.isLoopbackAddress }
            .orEmpty()

        return (addresses.firstOrNull { it.isSiteLocalAddress } ?: addresses.firstOrNull())?.hostAddress
    }
}
