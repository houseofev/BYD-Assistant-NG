package com.bydassistantng.phone

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * The address a phone on the same network reaches the car at: what goes into the QR code. A head unit has several network
 * interfaces at once (its Wi-Fi, often a mobile data modem, sometimes a hotspot of its own), and only some of them are
 * a network a phone can be on.
 */
internal object LanAddress {
    data class Candidate(val interfaceName: String, val address: InetAddress)

    // Mobile data and tunnels: a private address there is the operator's network, not one the phone is on.
    private val notLocal = listOf("rmnet", "ccmni", "pdp", "v4-", "clat", "dummy", "tun", "ppp", "lo")

    private fun rank(name: String): Int = when {
        name.startsWith("wlan") -> 0
        // The names a hotspot of the head unit's own goes by.
        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 1
        name.startsWith("eth") || name.startsWith("usb") || name.startsWith("rndis") -> 2
        else -> 3
    }

    /** The best of [candidates]: a private IPv4 address, on Wi-Fi before anything else; null when there is none. */
    fun pick(candidates: List<Candidate>): Candidate? = candidates
        .filter { it.address is Inet4Address && it.address.isSiteLocalAddress }
        .filter { candidate -> notLocal.none { candidate.interfaceName.startsWith(it) } }
        .minByOrNull { rank(it.interfaceName) }

    /** The car's address on the local network right now, or null when it is on none. */
    fun find(): InetAddress? = try {
        val candidates = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { nif -> nif.inetAddresses.toList().map { Candidate(nif.name.lowercase(), it) } }
        pick(candidates)?.address
    } catch (_: Exception) {
        null
    }

    /** Whether [address] is one a phone on the same network (or something on the car itself) would come from. */
    fun isLocal(address: InetAddress): Boolean = address.isSiteLocalAddress || address.isLoopbackAddress
}
