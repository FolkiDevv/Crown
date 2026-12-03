package io.nekohasekai.sagernet.simple.repair

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The wait of «Починка» for the VPN ([ConnectWatch]) as the remote run in `:bg` uses it (add-proactive-telemetry C7,
 * late review B-S1): a fix's reload is rechecked only once the new core is connected, a reload that never connects
 * again is no fix, a start in flight is waited for and only a service that stays off is `vpn_off`. Real time, short
 * limits.
 */
class ConnectWatchTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    /**
     * The service in `:bg` as ServiceConnects sees it: the state turns Connected first, the count follows. A reload
     * keeps the old core up for [oldCoreMs], then restarts for [restartMs] and connects again unless [reconnects] is
     * false.
     */
    private inner class FakeService(
        @Volatile var connected: Boolean = true,
        @Volatile var off: Boolean = false,
        private val oldCoreMs: Long = 100L,
        private val restartMs: Long = 300L,
        private val reconnects: Boolean = true,
    ) {
        val watch = ConnectWatch { connected }
        val newCores = AtomicInteger()

        fun connect() {
            connected = true
            off = false
            newCores.incrementAndGet()
            watch.onConnected()
        }

        fun vpn(wait: suspend (Int, Long) -> Boolean = { after, timeoutMs -> watch.awaitConnected(after, timeoutMs) }) = object : RepairVpn {
            override fun connected() = this@FakeService.connected
            override fun off() = this@FakeService.off
            override fun connects() = watch.connects
            override suspend fun awaitConnected(after: Int, timeoutMs: Long) = wait(after, timeoutMs)
            override fun sendReload() {
                scope.launch {
                    delay(oldCoreMs)
                    connected = false
                    delay(restartMs)
                    if (reconnects) connect()
                }
            }
        }
    }

    @Test
    fun theRecheckWaitsForTheReconnect() = runBlocking {
        val service = FakeService()
        val ok = VpnReloader(service.vpn(), reconnectMs = 3_000L).reload("remote DNS changed")
        // The recheck runs after this: on the new core, connected.
        assertTrue(ok)
        assertEquals(1, service.newCores.get())
        assertEquals(1, service.watch.connects)
        assertTrue(service.connected)
    }

    /** Before the fix the remote run answered from the state alone: the old core passed for the new one. */
    @Test
    fun theStateAloneAnswersBeforeTheNewCore() = runBlocking {
        val service = FakeService()
        val ok = VpnReloader(service.vpn { _, _ -> service.connected }, reconnectMs = 3_000L).reload("remote DNS changed")
        assertTrue(ok)
        assertEquals(0, service.newCores.get())
    }

    /**
     * Timeout: no connect within the limit is no fix (the user's run's own rule, VpnReloader): reload is false, the
     * fix throws, the engine puts it back (`fixes_rolled_back`) and the step keeps its failure; the value put back is
     * owed a reload that runs once the service is connected.
     */
    @Test
    fun aReloadThatNeverConnectsAgainIsNoFix() = runBlocking {
        val service = FakeService(reconnects = false)
        val started = System.nanoTime()
        val ok = VpnReloader(service.vpn(), reconnectMs = 800L).reload("remote DNS changed")
        assertFalse(ok)
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 800L)
        assertFalse(service.connected)
    }

    /** A connect after which the service went down again before the wait looked is no connect either. */
    @Test
    fun aConnectThatDroppedAgainIsNotConnected() = runBlocking {
        val service = FakeService(connected = false)
        val before = service.watch.connects
        service.connect()
        service.connected = false
        assertFalse(service.watch.awaitConnected(before, 300L))
    }

    /** A service still connecting when the remote run looks is waited for, not skipped as `vpn_off`. */
    @Test
    fun aServiceConnectingAtTheStartIsWaitedFor() = runBlocking {
        val service = FakeService(connected = false)
        // DeviceRepairChecks.ensureVpn: the count is read before the state.
        val before = service.watch.connects
        assertFalse(service.connected)
        scope.launch {
            delay(300L)
            service.connect()
        }
        assertTrue(service.watch.awaitConnected(before, 3_000L))
    }

    /** The connect may land between the look at the state and the wait: read first, it is still the one waited for. */
    @Test
    fun aConnectBetweenTheCheckAndTheWaitCounts() = runBlocking {
        val service = FakeService(connected = false)
        val before = service.watch.connects
        assertFalse(service.connected)
        service.connect()
        assertTrue(service.watch.awaitConnected(before, 300L))
        // Read after it (the order before the fix), the wait would miss it.
        assertFalse(service.watch.awaitConnected(service.watch.connects, 300L))
    }

    /**
     * A start in flight that never connects is `vpn_off` at the wait's limit (a service that is off is `vpn_off` at
     * once: the remote run starts no VPN).
     */
    @Test
    fun aStartThatNeverConnectsIsNotConnected() = runBlocking {
        val service = FakeService(connected = false)
        assertFalse(service.watch.awaitConnected(service.watch.connects, 300L))
        assertEquals(0, service.watch.connects)
    }
}
