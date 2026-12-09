package io.nekohasekai.sagernet.simple.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class NetworkFanoutTest {

    private val executor = Executors.newCachedThreadPool { Thread(it, "fanout-worker") }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private val registered = AtomicInteger()
    private val unregistered = AtomicInteger()
    private val warnings = Collections.synchronizedList(mutableListOf<String>())
    private val fanout = NetworkFanout<Int>(
        scope = scope,
        register = { registered.incrementAndGet() },
        unregister = { unregistered.incrementAndGet() },
        label = { it.toString() },
        clock = System::currentTimeMillis,
        log = object : NetworkFanout.Log {
            override fun info(message: String) = Unit
            override fun debug(message: String) = Unit
            override fun warn(message: String, error: Throwable?) {
                warnings += message
            }
        },
    )

    @After
    fun tearDown() {
        scope.cancel()
        executor.shutdownNow()
    }

    /** Records what a listener got, in order, and the threads it ran on. */
    private class Recorder(val gate: (Int?) -> CompletableDeferred<Unit>? = { null }) {
        val seen: MutableList<Int?> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val listener: suspend (Int?) -> Unit = { network ->
            threads += Thread.currentThread().name
            gate(network)?.await()
            seen += network
        }

        fun awaitSeen(vararg expected: Int?) {
            val deadline = System.currentTimeMillis() + 5_000
            while (seen.toList() != expected.toList()) {
                if (System.currentTimeMillis() > deadline) fail("expected ${expected.toList()}, got ${seen.toList()}")
                Thread.sleep(5)
            }
        }
    }

    /** Runs [block] on another thread and fails if it does not return within a second. */
    private fun returnsPromptly(name: String = "caller", block: () -> Unit) {
        val done = CountDownLatch(1)
        thread(name = name) {
            block()
            done.countDown()
        }
        assertTrue("the call waited for a listener", done.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun startDoesNotWaitForASlowListener() {
        val hold = CompletableDeferred<Unit>()
        val slow = Recorder { if (it == 1) hold else null }
        fanout.start("slow", slow.listener)
        fanout.put(1)
        val fast = Recorder()
        returnsPromptly { runBlocking { withTimeout(1_000) { fanout.start("fast", fast.listener).await() } } }
        assertEquals(listOf<Int?>(1), fast.seen.toList())
        assertTrue(slow.seen.isEmpty())
        hold.complete(Unit)
        slow.awaitSeen(1)
    }

    @Test
    fun stopDoesNotWaitForAnyListenerAndEndsTheStoppedOne() {
        val hold = CompletableDeferred<Unit>()
        val slow = Recorder { if (it == 1) hold else null }
        val other = Recorder()
        fanout.start("slow", slow.listener)
        fanout.start("other", other.listener)
        fanout.put(1)
        other.awaitSeen(1)
        // Its own callback is in progress: the stop still returns, and the callback is cancelled.
        returnsPromptly { fanout.stop("slow") }
        returnsPromptly { fanout.stop("other") }
        hold.complete(Unit)
        fanout.start("again", Recorder().listener)
        fanout.put(2)
        Thread.sleep(100)
        assertTrue(slow.seen.isEmpty())
        assertEquals(listOf<Int?>(1), other.seen.toList())
    }

    @Test
    fun aSlowListenerDoesNotHoldAnother() {
        val hold = CompletableDeferred<Unit>()
        val slow = Recorder { if (it == 1) hold else null }
        val fast = Recorder()
        fanout.start("slow", slow.listener)
        fanout.start("fast", fast.listener)
        fanout.put(1)
        fanout.lost(1)
        fanout.put(2)
        fast.awaitSeen(1, null, 2)
        assertTrue(slow.seen.isEmpty())
        hold.complete(Unit)
        slow.awaitSeen(1, null, 2)
    }

    @Test
    fun eachListenerGetsTheEventsInOrder() {
        // Different speeds per listener; each must still see Lost after the Put it follows, and the new network last.
        val recorders = (0 until 4).map { index ->
            Recorder().also { recorder ->
                fanout.start("listener$index") { network ->
                    delay((index * 7L + (network ?: 0) * 3L) % 20)
                    recorder.listener(network)
                }
            }
        }
        fanout.put(1)
        fanout.lost(1)
        fanout.put(2)
        fanout.put(3)
        fanout.lost(3)
        fanout.put(4)
        recorders.forEach { it.awaitSeen(1, null, 2, 3, null, 4) }
    }

    @Test
    fun noListenerRunsOnTheCallersThread() {
        val recorder = Recorder()
        returnsPromptly(name = "main") {
            runBlocking { fanout.start("service", recorder.listener).await() }
            fanout.put(1)
            fanout.lost(1)
            fanout.put(2)
        }
        recorder.awaitSeen(1, null, 2)
        val late = Recorder()
        returnsPromptly(name = "main") { runBlocking { fanout.start("late", late.listener).await() } }
        assertEquals(listOf<Int?>(2), late.seen.toList())
        val threads = recorder.threads + late.threads
        // With assertions on, kotlinx.coroutines appends " @coroutine#N" to the thread name.
        assertTrue(threads.toString(), threads.isNotEmpty() && threads.all { it.startsWith("fanout-worker") })
    }

    @Test
    fun startDeliversTheKnownNetworkBeforeLaterEvents() {
        fanout.start("first", Recorder().listener)
        fanout.put(1)
        val hold = CompletableDeferred<Unit>()
        val late = Recorder { if (it == 1) hold else null }
        val first = fanout.start("late", late.listener)
        fanout.lost(1)
        fanout.put(2)
        assertFalse(first.isCompleted)
        hold.complete(Unit)
        runBlocking { withTimeout(1_000) { first.await() } }
        late.awaitSeen(1, null, 2)
    }

    @Test
    fun updatesAndLossesOfAnotherNetworkAreIgnored() {
        val recorder = Recorder()
        fanout.start("one", recorder.listener)
        fanout.put(1)
        fanout.update(9)
        fanout.lost(9)
        fanout.put(2)
        fanout.lost(1)
        recorder.awaitSeen(1, 2)
        Thread.sleep(50)
        assertEquals(listOf<Int?>(1, 2), recorder.seen.toList())
        // An update of the current network reaches the listener again (capabilities may have changed).
        fanout.update(2)
        recorder.awaitSeen(1, 2, 2)
    }

    @Test
    fun registersOnceAndUnregistersWithTheLastListener() {
        fanout.start("a", Recorder().listener)
        fanout.start("b", Recorder().listener)
        fanout.start("a", Recorder().listener) // replaced, not a second registration
        assertEquals(1, registered.get())
        fanout.put(1)
        fanout.stop("a")
        fanout.stop("missing")
        assertEquals(0, unregistered.get())
        fanout.stop("b")
        assertEquals(1, unregistered.get())
        // The network is forgotten with the registration: a new first listener waits for the next one.
        val next = Recorder()
        val started = fanout.start("c", next.listener)
        assertTrue(started.isCompleted)
        assertEquals(2, registered.get())
        val pending = fanout.awaitNetwork()
        assertFalse(pending.isCompleted)
        fanout.put(5)
        assertEquals(5, runBlocking { withTimeout(1_000) { pending.await() } })
        next.awaitSeen(5)
    }

    @Test
    fun anInlineListenerHasEachEventBeforeAnyListenerCoroutine() {
        // The service's listener writes the shared underlying network and reads it back for setUnderlyingNetworks; the
        // app's inline listener writes the same field and must never put an older network there after it.
        val stored = AtomicReference<Int?>()
        fanout.startInline("app") { stored.set(it) }
        val readBack = Collections.synchronizedList(mutableListOf<Pair<Int?, Int?>>())
        fanout.start("service") { network ->
            delay(5)
            stored.set(network)
            delay(5)
            readBack += network to stored.get()
        }
        fanout.put(1)
        assertEquals(1, stored.get()) // at once, on the publishing thread
        fanout.lost(1)
        assertEquals(null, stored.get())
        fanout.put(2)
        val deadline = System.currentTimeMillis() + 5_000
        while (readBack.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        // Each read-back finds the listener's own network or a newer one, never an older one.
        val order = listOf(1, null, 2)
        readBack.toList().forEach { (own, seen) ->
            assertTrue("$own then $seen", order.indexOf(seen) >= order.indexOf(own))
        }
        assertEquals(3, readBack.size)
        fanout.stop("service")
        assertEquals(0, unregistered.get())
        fanout.stop("app")
        assertEquals(1, unregistered.get())
        assertEquals(1, registered.get())
    }

    @Test(expected = IllegalStateException::class)
    fun gettingTheNetworkNeedsAListener() {
        fanout.awaitNetwork()
    }

    @Test
    fun aFailingFirstCallbackRemovesItsListener() {
        fanout.start("ok", Recorder().listener)
        fanout.put(1)
        val failed = fanout.start("bad") { error("boom") }
        val error = runCatching { runBlocking { withTimeout(1_000) { failed.await() } } }.exceptionOrNull()
        assertEquals("boom", error?.message)
        fanout.stop("ok")
        assertEquals(1, unregistered.get()) // "bad" was gone already
    }

    @Test
    fun aFailingCallbackDoesNotEndTheListener() {
        val recorder = Recorder()
        fanout.start("flaky") { network ->
            if (network == 1) error("boom")
            recorder.listener(network)
        }
        fanout.put(1)
        fanout.put(2)
        recorder.awaitSeen(2)
        assertTrue(warnings.toString(), warnings.any { "failed" in it })
    }
}
