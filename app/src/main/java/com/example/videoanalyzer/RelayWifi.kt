package com.example.videoanalyzer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.net.InetAddress

internal object RelayWifi {
    private val main = Handler(Looper.getMainLooper())
    private val observers = LinkedHashSet<() -> Unit>()

    fun request(): NetworkRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()

    fun changed() { main.post { observers.toList().forEach { it() } } }
    fun watch(callback: () -> Unit) { observers.add(callback) }
    fun unwatch(callback: () -> Unit) { observers.remove(callback) }

    @Suppress("DEPRECATION")
    private fun wifiLinks(context: Context): List<Pair<Network, LinkProperties>> = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        (listOfNotNull(manager.activeNetwork) + manager.allNetworks).distinct().asSequence().mapNotNull { network ->
            val cap = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return@mapNotNull null
            val link = manager.getLinkProperties(network) ?: return@mapNotNull null
            if (link.linkAddresses.none { wifiIpv4(it.address) }) return@mapNotNull null
            network to link
        }.toList()
    }.getOrDefault(emptyList())

    fun address(context: Context): String? = wifiLinks(context).firstOrNull()?.second?.linkAddresses
        ?.firstOrNull { wifiIpv4(it.address) }?.address?.hostAddress

    fun networkHandle(context: Context?, address: String, caller: Boolean = false): Long {
        if (context == null) return 0L
        val any = address == "0.0.0.0"
        val components = address.split('.').mapNotNull { it.toIntOrNull()?.takeIf { part -> part in 0..255 } }
        val target = if (address.count { it == '.' } == 3 && components.size == 4)
            InetAddress.getByAddress(components.map(Int::toByte).toByteArray()) else null
        val selected = wifiLinks(context).firstOrNull { (_, link) ->
            when {
                !caller && any -> true
                !caller -> link.linkAddresses.any { it.address == target }
                else -> target != null && wifiIpv4(target) &&
                    link.routes.any { it.destination.prefixLength > 0 && it.destination.contains(target) }
            }
        }
        return selected?.first?.networkHandle ?: 0L
    }

    fun callback(onChanged: () -> Unit) = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onChanged()
        override fun onLost(network: Network) = onChanged()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = onChanged()
    }
}
