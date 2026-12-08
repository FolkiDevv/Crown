package io.nekohasekai.sagernet.simple.servers

import io.nekohasekai.sagernet.database.ProxyEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Which stored delays «Серверы» shows: none older than ten minutes, none of another network. */
class LatencyFreshnessTest {

    private val now = 1_000_000L

    @Test
    fun `a delay of the last ten minutes in this network is shown`() {
        val cutoff = LatencyFreshness.cutoff(now, networkSince = now - 3600)
        assertEquals(80, LatencyFreshness.shown(80, testedAt = now - 60, cutoff = cutoff))
        assertEquals(80, LatencyFreshness.shown(80, testedAt = now - LatencyFreshness.MAX_AGE_S, cutoff = cutoff))
        assertEquals(-1, LatencyFreshness.shown(-1, testedAt = now - 60, cutoff = cutoff))
        // A failure while the local network was down says nothing about the server: not tested.
        assertEquals(0, LatencyFreshness.shown(ProxyEntity.LATENCY_INCONCLUSIVE, testedAt = now - 60, cutoff = cutoff))
        assertEquals(
            ProxyEntity.LATENCY_CONNECT_ONLY,
            LatencyFreshness.shown(ProxyEntity.LATENCY_CONNECT_ONLY, testedAt = now - 60, cutoff = cutoff),
        )
    }

    @Test
    fun `an older delay reads as not tested, a failure too`() {
        val cutoff = LatencyFreshness.cutoff(now, networkSince = 0L)
        assertEquals(0, LatencyFreshness.shown(80, testedAt = now - LatencyFreshness.MAX_AGE_S - 1, cutoff = cutoff))
        assertEquals(0, LatencyFreshness.shown(-1, testedAt = now - 3600, cutoff = cutoff))
    }

    @Test
    fun `a delay measured before the network changed is not shown, however recent`() {
        val cutoff = LatencyFreshness.cutoff(now, networkSince = now - 30)
        assertEquals(0, LatencyFreshness.shown(80, testedAt = now - 31, cutoff = cutoff))
        assertEquals(80, LatencyFreshness.shown(80, testedAt = now - 30, cutoff = cutoff))
    }

    @Test
    fun `a delay without its time is not shown`() {
        assertEquals(0, LatencyFreshness.shown(80, testedAt = 0L, cutoff = 0L))
    }

    @Test
    fun `the same network keeps its mark, another one starts a new mark, none changes nothing`() {
        val stored = NetworkMark(handle = 7L, since = now - 500)
        assertSame(stored, NetworkMark.next(stored, current = 7L, now = now))
        assertEquals(NetworkMark(8L, now), NetworkMark.next(stored, current = 8L, now = now))
        assertSame(stored, NetworkMark.next(stored, current = null, now = now))
        assertEquals(NetworkMark(7L, now), NetworkMark.next(null, current = 7L, now = now))
        assertNull(NetworkMark.next(null, current = null, now = now))
    }

    @Test
    fun `a mark from the future starts again now, so new results are not hidden for good`() {
        val ahead = NetworkMark(handle = 7L, since = now + 3600)
        assertEquals(NetworkMark(7L, now), NetworkMark.next(ahead, current = 7L, now = now))
        assertEquals(NetworkMark(7L, now), NetworkMark.next(ahead, current = null, now = now))
        assertEquals(NetworkMark(8L, now), NetworkMark.next(ahead, current = 8L, now = now))
    }

    @Test
    fun `a mark survives its text, damaged text reads as none`() {
        val mark = NetworkMark(handle = 433791697006L, since = now)
        assertEquals(mark, NetworkMark.decode(mark.encode()))
        assertNull(NetworkMark.decode(null))
        assertNull(NetworkMark.decode(""))
        assertNull(NetworkMark.decode("12"))
        assertNull(NetworkMark.decode("x@5"))
        assertNull(NetworkMark.decode("5@-1"))
    }
}
