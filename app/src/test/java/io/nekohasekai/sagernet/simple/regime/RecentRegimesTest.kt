package io.nekohasekai.sagernet.simple.regime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentRegimesTest {

    private val boot = 1_000_000L
    private val now = boot + 60 * 60_000L

    @Test
    fun aNetworkComingBackFindsItsVerdict() {
        var text: String? = null
        text = RecentRegimes.add(text, Regime.WHITELIST, 10L, now - 20_000L)
        text = RecentRegimes.add(text, Regime.NORMAL, 11L, now - 10_000L)
        assertEquals(Regime.WHITELIST, RecentRegimes.find(text, 10L, now, boot)?.regime)
        assertEquals(Regime.NORMAL, RecentRegimes.find(text, 11L, now, boot)?.regime)
        assertNull(RecentRegimes.find(text, 12L, now, boot))
    }

    @Test
    fun aNewerVerdictReplacesTheOlderOneOfTheSameNetwork() {
        var text = RecentRegimes.add(null, Regime.WHITELIST, 10L, now - 20_000L)
        text = RecentRegimes.add(text, Regime.NORMAL, 10L, now - 5_000L)
        assertEquals(1, RecentRegimes.parse(text).size)
        assertEquals(Regime.NORMAL, RecentRegimes.find(text, 10L, now, boot)?.regime)
    }

    @Test
    fun onlyTheLastFewNetworksAreKept() {
        var text: String? = null
        for (network in 1L..(RecentRegimes.SIZE + 1)) text = RecentRegimes.add(text, Regime.NORMAL, network, now - 1_000L)
        assertNull(RecentRegimes.find(text, 1L, now, boot))
        assertEquals(Regime.NORMAL, RecentRegimes.find(text, RecentRegimes.SIZE + 1L, now, boot)?.regime)
        assertEquals(RecentRegimes.SIZE, RecentRegimes.parse(text).size)
    }

    @Test
    fun anOldVerdictDoesNotCount() {
        val text = RecentRegimes.add(null, Regime.WHITELIST, 10L, now - RecentRegimes.MAX_AGE_MS - 1)
        assertNull(RecentRegimes.find(text, 10L, now, boot))
        val fresh = RecentRegimes.add(null, Regime.WHITELIST, 10L, now - RecentRegimes.MAX_AGE_MS)
        assertEquals(Regime.WHITELIST, RecentRegimes.find(fresh, 10L, now, boot)?.regime)
    }

    @Test
    fun aVerdictFromBeforeTheBootOrFromTheFutureDoesNotCount() {
        val before = RecentRegimes.add(null, Regime.WHITELIST, 10L, boot - 1)
        assertNull(RecentRegimes.find(before, 10L, now, boot))
        val future = RecentRegimes.add(null, Regime.WHITELIST, 10L, now + 1)
        assertNull(RecentRegimes.find(future, 10L, now, boot))
    }

    @Test
    fun damagedEntriesAndNoInternetAreLeftOut() {
        val text = "whitelist@10@${now - 1}; junk;no_internet@11@${now - 1};normal@x@1;normal@12@${now - 1}"
        assertEquals(listOf(10L, 12L), RecentRegimes.parse(text).map { it.network })
        assertEquals(emptyList<RecentRegimes.Entry>(), RecentRegimes.parse(null))
    }
}
