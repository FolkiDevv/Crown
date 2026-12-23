package io.nekohasekai.sagernet.simple.autoselector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Crown#153: what the core's own auto-select hears from Android about the network and sleep. */
class NetworkSignalTest {

    private val calls = ArrayList<String>()
    private val minute = 60_000L
    private val signal = NetworkSignal(
        object : NetworkSignal.Core {
            override fun setDefaultNetwork(handle: Long, place: String) {
                calls += if (place.isEmpty()) "network $handle" else "network $handle $place"
            }

            override fun deviceWoke() {
                calls += "woke"
            }
        },
        wokeAfterSleepMs = 5 * minute,
        sleptMs = 0L,
    )

    /** Android names it, a box's sing-box takes it: only then may the core check servers through it. */
    private fun connect(handle: Long) {
        signal.default(handle)
        signal.interfaceReady(handle)
    }

    @Test
    fun aNetworkReachesTheCoreOnceABoxHasItsInterface() {
        signal.default(100L)
        assertEquals(emptyList<String>(), calls)
        signal.interfaceReady(100L)
        signal.interfaceReady(100L) // a second box, or a metering change
        assertEquals(listOf("network 100"), calls)
    }

    /** The false failures after a return: checks that start before sing-box has the interface fail at once. */
    @Test
    fun aLossGoesAtOnceAndTheReturnWaitsForTheInterface() {
        connect(100L)
        signal.default(0L)
        signal.default(101L)
        assertEquals(listOf("network 100", "network 0"), calls)
        signal.interfaceReady(101L)
        assertEquals(listOf("network 100", "network 0", "network 101"), calls)
    }

    /** A box still working through its queue reports a network Android has already lost or replaced. */
    @Test
    fun aBoxReportingAnOldNetworkIsNotHeard() {
        connect(100L)
        signal.default(0L)
        signal.interfaceReady(100L)
        signal.default(101L)
        signal.interfaceReady(100L)
        assertEquals(listOf("network 100", "network 0"), calls)
    }

    /** No box took the network (none runs, or its monitor gave up): it goes after the wait. */
    @Test
    fun withoutABoxTheNetworkGoesAfterTheWait() {
        val first = signal.default(100L)!!
        signal.readyWaitOver(100L, first)
        val second = signal.default(101L)!!
        signal.readyWaitOver(100L, first) // the wait of the network before
        assertEquals(listOf("network 100"), calls)
        signal.readyWaitOver(101L, second)
        assertEquals(listOf("network 100", "network 101"), calls)
    }

    /** Android names the same network again on each capability change: that starts no new wait. */
    @Test
    fun theSameNetworkNamedAgainStartsNoWait() {
        assertEquals(1L, signal.default(100L))
        assertNull(signal.default(100L))
    }

    /**
     * The default went to another network and back within the wait (the Wi-Fi keeps its handle): the wait and the
     * interface switch from before it are over, the network goes once a box switches to it again.
     */
    @Test
    fun aWaitFromBeforeTheNetworkCameBackIsOver() {
        val first = signal.default(100L)!!
        val switched = signal.generationOf(100L)
        signal.default(101L)
        signal.default(100L)
        signal.readyWaitOver(100L, first)
        signal.interfaceReady(100L, switched)
        assertEquals(emptyList<String>(), calls)
        signal.interfaceReady(100L, signal.generationOf(100L))
        assertEquals(listOf("network 100"), calls)
    }

    /** A box may switch before Android names the network: it counts once Android does. */
    @Test
    fun aBoxAheadOfAndroidIsHeard() {
        connect(100L)
        val switched = signal.generationOf(101L)
        signal.default(101L)
        signal.interfaceReady(101L, switched)
        assertEquals(listOf("network 100", "network 101"), calls)
    }

    /** No network at all is a report too: it installs the source with the network lost. */
    @Test
    fun aFirstReportOfNoNetworkReachesTheCore() {
        signal.default(0L)
        assertEquals(listOf("network 0"), calls)
    }

    /**
     * A selector that starts before the first report runs without the signal: the first network goes at once, the next
     * ones wait for a box.
     */
    @Test
    fun onlyTheFirstNetworkGoesWithoutAWait() {
        val first = signal.default(100L)!!
        assertEquals(0L, signal.waitMs())
        signal.readyWaitOver(100L, first, "home")
        assertEquals(listOf("network 100 home"), calls)
        signal.default(101L)
        assertEquals(NetworkSignal.READY_WAIT_MS, signal.waitMs())
    }

    /** A start with no network at all (a boot before the Wi-Fi is up): the network that comes later is heard. */
    @Test
    fun aStartWithoutANetworkIsAReport() {
        signal.none()
        assertEquals(listOf("network 0"), calls)
        connect(100L)
        assertEquals(listOf("network 0", "network 100"), calls)
    }

    @Test
    fun aNetworkAndroidHasNamedIsNotTakenForNone() {
        signal.default(100L)
        signal.none()
        assertEquals(emptyList<String>(), calls)
        signal.interfaceReady(100L)
        signal.none()
        assertEquals(listOf("network 100"), calls)
    }

    @Test
    fun theSameNetworkBackIsReportedAgain() {
        connect(100L)
        signal.default(0L)
        connect(100L)
        assertEquals(listOf("network 100", "network 0", "network 100"), calls)
    }

    /** The address a network is told by comes after the network: the core hears the name, not of another network. */
    @Test
    fun aNameGoesToTheCoreWhenItIsKnown() {
        signal.default(100L)
        assertTrue(signal.interfaceReady(100L, place = ""))
        assertFalse(signal.interfaceReady(100L, place = "home"))
        assertFalse(signal.interfaceReady(100L, place = "home"))
        assertFalse(signal.interfaceReady(100L, place = "")) // Android did not say this time
        assertFalse(signal.interfaceReady(100L, place = "home and IPv4"))
        assertEquals(listOf("network 100", "network 100 home", "network 100 home and IPv4"), calls)
    }

    @Test
    fun aNameOfAnOldNetworkIsNotHeard() {
        val first = signal.default(100L)!!
        signal.interfaceReady(100L, first, "home")
        signal.default(101L)
        signal.interfaceReady(100L, first, "home, late")
        signal.default(100L)
        signal.interfaceReady(100L, first, "home, later still")
        assertEquals(listOf("network 100 home"), calls)
    }

    /** The name is of the network that is lost: it comes back with it. */
    @Test
    fun aReturnBringsTheNameAgain() {
        signal.default(100L)
        signal.interfaceReady(100L, place = "home")
        signal.default(0L)
        val back = signal.default(100L)!!
        signal.readyWaitOver(100L, back, "home")
        assertEquals(listOf("network 100 home", "network 0", "network 100 home"), calls)
    }

    @Test
    fun aLongSleepTellsTheCoreTheDeviceWoke() {
        connect(100L)
        signal.asleep(2 * minute)
        assertEquals(6 * minute, signal.awake(8 * minute))
        assertEquals(listOf("network 100", "woke"), calls)
    }

    @Test
    fun aShortNapKeepsTheResults() {
        connect(100L)
        signal.asleep(0L)
        assertNull(signal.awake(5 * minute - 1))
        assertEquals(listOf("network 100"), calls)
    }

    /** Doze ended in a long sleep: the screen coming on soon after is no second wake. */
    @Test
    fun oneSleepWakesOnce() {
        connect(100L)
        signal.asleep(0L)
        assertEquals(30 * minute, signal.awake(30 * minute))
        assertNull(signal.awake(31 * minute))
        assertEquals(listOf("network 100", "woke"), calls)
    }

    /** Doze windows with the screen off: their short naps add up to a long sleep. */
    @Test
    fun shortDozeNapsAddUp() {
        connect(100L)
        signal.asleep(0L)
        assertNull(signal.awake(3 * minute))
        assertEquals(6 * minute, signal.awake(6 * minute))
        assertEquals(listOf("network 100", "woke"), calls)
    }

    /** Sleep is counted from the start even without a screen-off before it (the process started with it off). */
    @Test
    fun sleepCountsFromTheStartWithoutAScreenOff() {
        connect(100L)
        assertEquals(10 * minute, signal.awake(10 * minute))
    }

    /** Before the first report the core has no network source to tell. */
    @Test
    fun noWakeBeforeTheFirstNetworkReport() {
        signal.default(100L)
        signal.asleep(0L)
        assertNull(signal.awake(60 * minute))
        assertEquals(emptyList<String>(), calls)
    }
}
