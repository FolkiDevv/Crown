package io.nekohasekai.sagernet.bg.autoselector

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A sweep that waited for the test engine skips what another session measured meanwhile. */
class MeasuredSinceTest {

    private val listedAt = 1_000L

    @Test
    fun aResultStoredAfterTheListCountsAsMeasured() {
        assertTrue(measuredSince(120, listedAt + 30, listedAt))
        assertTrue(measuredSince(-1, listedAt + 30, listedAt)) // a failure is a result too
        assertTrue(measuredSince(120, listedAt, listedAt))
    }

    @Test
    fun anOlderResultIsStillToMeasure() {
        assertFalse(measuredSince(120, listedAt - 1, listedAt))
    }

    @Test
    fun untestedAndNoNetworkResultsAreStillToMeasure() {
        assertFalse(measuredSince(0, listedAt + 30, listedAt))
        assertFalse(measuredSince(-3, listedAt + 30, listedAt)) // ProxyEntity.LATENCY_INCONCLUSIVE
    }
}
