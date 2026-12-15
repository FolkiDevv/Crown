package io.nekohasekai.sagernet.simple.autoselector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Crown#153: what the core's own auto-select hears from Android about the network and sleep. */
class NetworkSignalTest {

    private val calls = ArrayList<String>()
    private val minute = 60_000L
    private val signal = NetworkSignal(
        object : NetworkSignal.Core {
            override fun setDefaultNetwork(handle: Long) {
                calls += "network $handle"
            }

            override fun deviceWoke() {
                calls += "woke"
            }
        },
        wokeAfterSleepMs = 5 * minute,
        sleptMs = 0L,
    )

    @Test
    fun everyChangeOfTheNetworkReachesTheCoreOnce() {
        signal.network(100L)
        signal.network(100L) // capabilities changed: the same network
        signal.network(0L)
        signal.network(100L)
        signal.network(101L)
        assertEquals(listOf("network 100", "network 0", "network 100", "network 101"), calls)
    }

    /** No network at all is a report too: it installs the source with the network lost. */
    @Test
    fun aFirstReportOfNoNetworkReachesTheCore() {
        signal.network(0L)
        assertEquals(listOf("network 0"), calls)
    }

    @Test
    fun aLongSleepTellsTheCoreTheDeviceWoke() {
        signal.network(100L)
        signal.asleep(2 * minute)
        assertEquals(6 * minute, signal.awake(8 * minute))
        assertEquals(listOf("network 100", "woke"), calls)
    }

    @Test
    fun aShortNapKeepsTheResults() {
        signal.network(100L)
        signal.asleep(0L)
        assertNull(signal.awake(5 * minute - 1))
        assertEquals(listOf("network 100"), calls)
    }

    /** Doze ended in a long sleep: the screen coming on soon after is no second wake. */
    @Test
    fun oneSleepWakesOnce() {
        signal.network(100L)
        signal.asleep(0L)
        assertEquals(30 * minute, signal.awake(30 * minute))
        assertNull(signal.awake(31 * minute))
        assertEquals(listOf("network 100", "woke"), calls)
    }

    /** Sleep is counted from the last mark even without a screen-off before it (the process started with it off). */
    @Test
    fun sleepCountsFromTheStartWithoutAScreenOff() {
        signal.network(100L)
        assertEquals(10 * minute, signal.awake(10 * minute))
    }

    /** Before the first report the core has no network source to tell. */
    @Test
    fun noWakeBeforeTheFirstNetworkReport() {
        signal.asleep(0L)
        assertNull(signal.awake(60 * minute))
        assertEquals(emptyList<String>(), calls)
    }
}
