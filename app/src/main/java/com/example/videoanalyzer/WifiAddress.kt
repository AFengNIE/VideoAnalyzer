package com.example.videoanalyzer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import java.net.Inet4Address
import java.net.InetAddress

internal fun wifiIpv4(address: InetAddress): Boolean = address is Inet4Address &&
    !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress &&
    !address.isLinkLocalAddress && (address.address[0].toInt() and 255) in 1..223

internal fun srtUrl(ip: String?, port: Int?): String? {
    if (ip.isNullOrBlank() || ip == "0.0.0.0" || port == null || port !in 1..65535) return null
    return "srt://$ip:$port"
}

internal class WifiAddress(private val root: View, port: TextView, bind: TextView) {
    private val context = root.context
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val details = root.findViewById<TextView>(R.id.wifi_address_details)
    private val hint = root.findViewById<TextView>(R.id.wifi_hint)
    private val copyIp = root.findViewById<Button>(R.id.copy_wifi_ip)
    private val copyTarget = root.findViewById<Button>(R.id.copy_wifi_target)
    private var address: String? = null
    private var registered = false
    private val portText = port
    private val binding = bind
    private val refresh = Runnable { if (registered) refreshAddress() }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = requestRefresh()
        override fun onLost(network: Network) = requestRefresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = requestRefresh()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = requestRefresh()
    }

    init {
        portText.doAfterTextChanged { render() }
        binding.doAfterTextChanged { render() }
        copyIp.setOnClickListener { address?.let { clipboard?.setPrimaryClip(ClipData.newPlainText("Wi-Fi IPv4", it)) } }
        copyTarget.setOnClickListener { target()?.let { clipboard?.setPrimaryClip(ClipData.newPlainText("SRT", it)) } }
        render()
    }

    fun start() {
        if (!registered && manager != null) {
            val request = RelayWifi.request()
            registered = runCatching { manager.registerNetworkCallback(request, callback) }.isSuccess
        }
        refreshAddress()
    }

    fun stop() {
        if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
        registered = false
        main.removeCallbacks(refresh)
        address = null
        render()
    }

    private fun requestRefresh() {
        main.removeCallbacks(refresh)
        main.post(refresh)
    }

    private fun refreshAddress() {
        address = RelayWifi.address(context)
        render()
    }

    private fun port() = portText.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
    private fun target() = srtUrl(address, port())
    private fun render() {
        val port = port()?.toString() ?: "N/A"
        details.text = context.getString(R.string.wifi_details,
            address ?: context.getString(R.string.wifi_unavailable), port, target() ?: "N/A")
        val bind = binding.text.toString().trim()
        val mismatch = address != null && bind.isNotEmpty() && bind != "0.0.0.0" && bind != address
        hint.text = context.getString(R.string.wifi_hint, port) + if (mismatch) {
            "\n" + context.getString(R.string.wifi_other_binding)
        } else ""
        copyIp.isEnabled = address != null
        copyTarget.isEnabled = !mismatch && target() != null
    }
}
