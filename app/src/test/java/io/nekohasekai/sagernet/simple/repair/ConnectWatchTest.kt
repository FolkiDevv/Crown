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
 * The wait of «Починка» for the VPN ([ConnectWatch]) as the remote run in `:bg` counts it ([CoreConnects],
 * add-proactive-telemetry C7, late review B-S1): a fix's reload is rechecked only once the new core is connected, a
 * reload that never connects again is no fix, a start in flight is waited for and only a service that stays off is
 * `vpn_off`. Real time, short limits.
 */
class ConnectWatchTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    /** The service state of `:bg` as CoreConnects reads it. */
    private enum class State { OFF, CONNECTING, CONNECTED, STOPPING }

    /**
     * The service in `:bg` in the order of its hooks: onServiceStarted (counted) just before the state turns
     * Connected, onServiceStopped just before Stopped. A reload keeps the old core up for [oldCoreMs], then restarts
     * for [restartMs] and connects again unless [reconnects] is false.
     */
    private inner class FakeService(
        @Volatile var state: State = State.OFF,
        private val oldCoreMs: Long = 100L,
        private val restartMs: Long = 300L,
        private val reconnects: Boolean = true,
    ) {
        val core = CoreConnects { state == State.CONNECTING || state == State.CONNECTED }
        val newCores = AtomicInteger()

        fun connect() {
            state = State.CONNECTING
            core.started()
            newCores.incrementAndGet()
            state = State.CONNECTED
        }

        fun stop() {
            state = State.STOPPING
            core.stopped()
            state = State.OFF
        }

        val vpn = object : RepairVpn {
            override fun connected() = core.connected()
            override fun off() = state == State.OFF
            override fun connects() = core.watch.connects
            override suspend fun awaitConnected(after: Int, timeoutMs: Long) = core.watch.awaitConnected(after, timeoutMs)
            override fun sendReload() {
                scope.launch {
                    delay(oldCoreMs)
                    // A restart in place: the old core stops, a new one starts.
                    core.stopped()
                    state = State.CONNECTING
                    delay(restartMs)
                    if (reconnects) connect()
                }
            }
        }
    }

    @Test
    fun theRecheckWaitsForTheReconnect() = runBlocking {
        val service = FakeService().apply { connect() }
        val ok = VpnReloader(service.vpn, reconnectMs = 3_000L).reload("remote DNS changed")
        // The recheck runs after this: on the new core, connected.
        assertTrue(ok)
        assertEquals(2, service.newCores.get())
        assertEquals(2, service.core.watch.connects)
        assertTrue(service.core.connected())
    }

    /**
     * Timeout: no connect within the limit is no fix (the user's run's own rule, VpnReloader): reload is false, the
     * fix throws, the engine puts it back (`fixes_rolled_back`) and the step keeps its failure; the value put back is
     * owed a reload that runs once the service is connected.
     */
    @Test
    fun aReloadThatNeverConnectsAgainIsNoFix() = runBlocking {
        val service = FakeService(reconnects = false).apply { connect() }
        val started = System.nanoTime()
        val ok = VpnReloader(service.vpn, reconnectMs = 800L).reload("remote DNS changed")
        assertFalse(ok)
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 800L)
        assertFalse(service.core.connected())
    }

    /** A connect after which the service stopped again before the wait looked is no connect either. */
    @Test
    fun aConnectThatStoppedAgainIsNotConnected() = runBlocking {
        val service = FakeService()
        val before = service.core.watch.connects
        service.connect()
        service.stop()
        assertFalse(service.core.watch.awaitConnected(before, 300L))
    }

    /** A service still connecting when the remote run looks is waited for, not skipped as `vpn_off`. */
    @Test
    fun aServiceConnectingAtTheStartIsWaitedFor() = runBlocking {
        val service = FakeService(state = State.CONNECTING)
        // DeviceRepairChecks.ensureVpn: the count is read before the state.
        val before = service.core.watch.connects
        assertFalse(service.core.connected())
        scope.launch {
            delay(300L)
            service.connect()
        }
        assertTrue(service.core.watch.awaitConnected(before, 3_000L))
    }

    /** The connect may land between the look at the state and the wait: read first, it is still the one waited for. */
    @Test
    fun aConnectBetweenTheCheckAndTheWaitCounts() = runBlocking {
        val service = FakeService(state = State.CONNECTING)
        val before = service.core.watch.connects
        assertFalse(service.core.connected())
        service.connect()
        assertTrue(service.core.watch.awaitConnected(before, 300L))
    }

    /**
     * Review r6 S1: the count rises before the state reads Connected, never after — a reader that sees the service
     * connected already has its connect in the count, so a later wait needs a later connect.
     */
    @Test
    fun theCountNeverTrailsTheConnectedState() = runBlocking {
        val service = FakeService(state = State.CONNECTING)
        service.core.started()
        // Started, the state not yet Connected: counted and connected together.
        assertEquals(1, service.core.watch.connects)
        assertTrue(service.core.connected())
        service.state = State.CONNECTED
        // A reload's wait read now waits for the next connect, not this one.
        assertFalse(service.core.watch.awaitConnected(service.core.watch.connects, 300L))
        // Stopping (or a stop path without the hook): not connected.
        service.state = State.STOPPING
        assertFalse(service.core.connected())
    }

    /**
     * A start in flight that never connects is `vpn_off` at the wait's limit (a service that is off is `vpn_off` at
     * once: the remote run starts no VPN).
     */
    @Test
    fun aStartThatNeverConnectsIsNotConnected() = runBlocking {
        val service = FakeService(state = State.CONNECTING)
        assertFalse(service.core.watch.awaitConnected(service.core.watch.connects, 300L))
        assertEquals(0, service.core.watch.connects)
    }
}
