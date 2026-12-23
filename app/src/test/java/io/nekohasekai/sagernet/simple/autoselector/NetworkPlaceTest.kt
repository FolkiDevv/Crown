package io.nekohasekai.sagernet.simple.autoselector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.InetAddress

/** The name of a network for what «Авто» remembers: the same one whenever the device is back. */
class NetworkPlaceTest {

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    private fun wifi(gateways: List<String>, vararg addresses: Pair<String, Int>, name: String = "wlan0") =
        NetworkPlace.of(false, name, gateways.map(::ip), addresses.map { (address, length) -> ip(address) to length })

    private val home = wifi(listOf("192.168.1.1"), "192.168.1.23" to 24)

    @Test
    fun aNetworkIsToldByItsGatewayAndPrefix() {
        assertEquals("network [192.168.1.1] [192.168.1.0/24]", home)
        // Another lease, and another name of the interface.
        assertEquals(home, wifi(listOf("192.168.1.1"), "192.168.1.77" to 24, name = "wlan1"))
        assertNotEquals(home, wifi(listOf("192.168.0.1"), "192.168.0.23" to 24))
        assertNotEquals(home, wifi(listOf("192.168.1.1"), "192.168.1.23" to 25))
        assertNotEquals(home, wifi(listOf("192.168.1.254"), "192.168.1.23" to 24))
    }

    @Test
    fun ipv6CountsOnlyWithoutIpv4() {
        assertEquals(
            home,
            wifi(listOf("fe80::1", "192.168.1.1"), "2001:db8:1:2:aaaa::1" to 64, "fe80::5" to 64, "192.168.1.23" to 24),
        )
        val six = wifi(listOf("fe80::1"), "2001:db8:1:2:aaaa::1" to 64, "fe80::5" to 64)
        assertEquals("network [fe80:0:0:0:0:0:0:1] [2001:db8:1:2:0:0:0:0/64]", six)
        // A temporary address of the same network, as wide or as a single host.
        assertEquals(six, wifi(listOf("fe80::1"), "2001:db8:1:2:bbbb::9" to 128, "2001:db8:1:2:aaaa::1" to 64))
    }

    /** The IPv4 gateway may be known a moment before the address: until then the other family tells the network. */
    @Test
    fun aGatewayWithoutAnAddressTellsNothing() {
        assertEquals("interface wlan0", wifi(listOf("192.168.1.1")))
        assertEquals("interface wlan0", wifi(listOf("192.168.1.1"), "fe80::5" to 64, "169.254.3.4" to 16))
    }

    @Test
    fun theOrderAndroidListsThemInDoesNotMatter() {
        assertEquals(
            wifi(listOf("10.0.0.1", "10.0.0.2"), "10.0.0.5" to 24, "10.1.0.5" to 16),
            wifi(listOf("10.0.0.2", "10.0.0.1", "10.0.0.2"), "10.1.0.5" to 16, "10.0.0.5" to 24),
        )
    }

    @Test
    fun aNetworkWithoutAGatewayIsItsInterface() {
        assertEquals("interface eth0", wifi(emptyList(), "10.0.0.5" to 24, name = "eth0"))
        assertEquals("interface eth0", wifi(listOf("0.0.0.0", "::"), "10.0.0.5" to 24, name = "eth0"))
        assertEquals("", wifi(emptyList(), name = ""))
    }

    /** The addresses and the interface of a mobile network change with every connection. */
    @Test
    fun everyMobileNetworkIsOne() {
        val first = NetworkPlace.of(true, "rmnet_data0", listOf(ip("10.64.3.1")), listOf(ip("10.64.3.2") to 30))
        val second = NetworkPlace.of(true, "rmnet_data2", listOf(ip("fe80::1")), listOf(ip("2001:db8::2") to 64))
        assertEquals(NetworkPlace.CELLULAR, first)
        assertEquals(first, second)
    }
}
