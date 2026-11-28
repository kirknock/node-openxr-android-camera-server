package com.nodexr.xrcam

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

object Net {
    /** The IPv4 address of the active network (the Wi-Fi one while on Wi-Fi), to show the user. */
    fun localAddress(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return props.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    /**
     * A place the server can listen: one interface's IPv4 or IPv6 address. [id] ("wlan0/ipv4") is what the
     * settings keep, not the address, so a new address from DHCP on the same interface is still the same choice.
     */
    data class Listen(val id: String, val address: InetAddress) {
        val name get() = id.substringBefore('/')
        override fun toString() = "$name · ${address.hostAddress}"
    }

    /**
     * The interfaces that are up, each with its first IPv4 and first IPv6 address (not link-local: those need a
     * scope a client would have to type). Loopback is included: with `adb forward` the client comes in on it.
     */
    fun listenChoices(): List<Listen> {
        val ifaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return ifaces.filter { runCatching { it.isUp }.getOrDefault(false) }.flatMap { iface ->
            val addresses = iface.inetAddresses.toList().filter { !it.isLinkLocalAddress }
            listOfNotNull(
                addresses.firstOrNull { it is Inet4Address }?.let { Listen("${iface.name}/ipv4", it) },
                addresses.firstOrNull { it is Inet6Address }?.let { Listen("${iface.name}/ipv6", it) },
            )
        }.sortedWith(compareBy<Listen> { it.address.isLoopbackAddress }.thenBy { it.name }.thenBy { it.address is Inet6Address })
    }

    /** The current address for a choice's [id] ("wlan0/ipv4"), or null when that interface has none now. */
    fun resolve(id: String): InetAddress? = listenChoices().firstOrNull { it.id == id }?.address

    /** An address as it goes in a ws:// URL. */
    fun urlHost(address: String): String = if (address.contains(':')) "[$address]" else address
}
