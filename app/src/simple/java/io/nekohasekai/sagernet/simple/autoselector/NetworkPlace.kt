package io.nekohasekai.sagernet.simple.autoselector

import java.net.Inet4Address
import java.net.InetAddress

/**
 * The name of a physical network for what «Авто» remembers (ADR 0014 of FolkiDevv/CrownDesktop): the same text each time
 * the device is back in it. The rule is the desktop's (`core/crown/netwatch`, `place`): the default gateways and the
 * prefixes, of IPv6 only without IPv4, since its prefix may come later and a provider may change it. The core keeps only
 * a hash of the name.
 *
 * Two networks with the same addresses are one network to it. So is every mobile network, whatever the operator: the
 * addresses there change with every connection, and so does Android's interface name.
 */
internal object NetworkPlace {

    const val CELLULAR = "cellular"

    /** [addresses] with their prefix lengths; [gateways] of the default routes. "" when nothing tells the network. */
    fun of(
        cellular: Boolean,
        interfaceName: String,
        gateways: List<InetAddress>,
        addresses: List<Pair<InetAddress, Int>>,
    ): String {
        if (cellular) return CELLULAR
        val routed = gateways.filterNot { it.isAnyLocalAddress }
        for (ipv4 in listOf(true, false)) {
            val hops = routed.filter { (it is Inet4Address) == ipv4 }.map(::text).distinct().sorted()
            // Without an address of its family a default route leads nowhere yet: the address is still to come.
            val prefixes = addresses.filter { (it.first is Inet4Address) == ipv4 }.mapNotNull(::prefix).distinct().sorted()
            if (hops.isNotEmpty() && prefixes.isNotEmpty()) return "network $hops $prefixes"
        }
        return if (interfaceName.isEmpty()) "" else "interface $interfaceName"
    }

    private fun prefix(address: Pair<InetAddress, Int>): String? {
        val (ip, length) = address
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isMulticastAddress) return null
        val bytes = ip.address
        // A host changes its temporary IPv6 addresses within the same /64.
        val bits = if (ip is Inet4Address) length.coerceIn(0, 32) else length.coerceIn(0, 64)
        for (i in bytes.indices) {
            val kept = (bits - i * 8).coerceIn(0, 8)
            bytes[i] = (bytes[i].toInt() and (0xFF shl (8 - kept))).toByte()
        }
        return "${text(InetAddress.getByAddress(bytes))}/$bits"
    }

    /** Without the interface a link-local gateway carries (`fe80::1%wlan0`). */
    private fun text(ip: InetAddress): String = ip.hostAddress.orEmpty().substringBefore('%')
}
