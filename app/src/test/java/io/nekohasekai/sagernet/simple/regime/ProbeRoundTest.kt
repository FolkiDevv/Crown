package io.nekohasekai.sagernet.simple.regime

import io.nekohasekai.sagernet.simple.regime.ProbeOutcome.NETWORK_GONE
import io.nekohasekai.sagernet.simple.regime.ProbeOutcome.REACHABLE
import io.nekohasekai.sagernet.simple.regime.ProbeOutcome.SKIPPED
import io.nekohasekai.sagernet.simple.regime.ProbeOutcome.TIMEOUT
import io.nekohasekai.sagernet.simple.regime.ProbeOutcome.UNREACHABLE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The early exit of the watcher's check (stop-network-check-at-first-answer): [ProbeRound] with gated requests. */
class ProbeRoundTest {

    private val allowed = listOf("a0", "a1", "a2", "a3")
    private val blocked = listOf("b0", "b1", "b2", "b3")

    /** Each address answers when its gate is completed; [cancelled] lists the requests that were not awaited. */
    private class Requests {
        val gates = (0..3).flatMap { listOf("a$it", "b$it") }.associateWith { CompletableDeferred<ProbeOutcome>() }
        val cancelled = mutableListOf<String>()

        suspend fun request(address: String): ProbeOutcome {
            var answered = false
            try {
                return gates.getValue(address).await().also { answered = true }
            } finally {
                if (!answered) cancelled += address
            }
        }

        fun answer(address: String, outcome: ProbeOutcome) {
            gates.getValue(address).complete(outcome)
        }
    }

    private fun CoroutineScope.round(requests: Requests, stopAtNormal: Boolean): Deferred<Pair<List<ProbeOutcome>, List<ProbeOutcome>>> =
        async { ProbeRound.run(allowed, blocked, stopAtNormal) { requests.request(it) } }

    /** Lets the event loop of [runBlocking] run everything ready. */
    private suspend fun settle() = repeat(10) { yield() }

    @Test
    fun theFirstBlockedAnswerEndsTheCheckAsNormal() = runBlocking {
        val requests = Requests()
        val round = round(requests, stopAtNormal = true)
        settle()
        requests.answer("b1", REACHABLE)
        val (a, b) = round.await()
        assertEquals(List(4) { SKIPPED }, a)
        assertEquals(listOf(SKIPPED, REACHABLE, SKIPPED, SKIPPED), b)
        assertEquals((allowed + blocked - "b1").sorted(), requests.cancelled.sorted())
        assertEquals(Regime.NORMAL, RegimeClassifier.classify(a, b))
        assertFalse(RegimeClassifier.inconclusive(a, b))
        assertEquals(
            "allowed 0/4, blocked 1/4 reachable, 7 not awaited",
            NetworkProber.Result(a, b, elapsedMs = 0).summary(),
        )
    }

    @Test
    fun aSlowAllowedAddressDoesNotHoldTheCheck() = runBlocking {
        // Three allowed and one blocked address answer; the fourth allowed one would take its whole timeout.
        val requests = Requests()
        val round = round(requests, stopAtNormal = true)
        settle()
        (allowed - "a3").forEach { requests.answer(it, REACHABLE) }
        settle()
        assertFalse(round.isCompleted)
        requests.answer("b0", REACHABLE)
        val (a, b) = round.await()
        assertEquals(listOf(REACHABLE, REACHABLE, REACHABLE, SKIPPED), a)
        assertEquals(listOf(REACHABLE, SKIPPED, SKIPPED, SKIPPED), b)
        assertTrue(requests.cancelled.containsAll(listOf("a3", "b1", "b2", "b3")))
        val result = NetworkProber.Result(a, b, elapsedMs = 0)
        assertEquals(Regime.NORMAL, result.regime)
        assertFalse(result.inconclusive || result.partial)
        assertEquals("allowed 3/4, blocked 1/4 reachable, 4 not awaited", result.summary())
    }

    @Test
    fun threeSlowBlockedAddressesDoNotHoldTheCheck() = runBlocking {
        // Every allowed address answers, one blocked address answers fast and the other three would time out.
        val requests = Requests()
        val round = round(requests, stopAtNormal = true)
        settle()
        allowed.forEach { requests.answer(it, REACHABLE) }
        requests.answer("b3", REACHABLE)
        val (a, b) = round.await()
        assertEquals(List(4) { REACHABLE }, a)
        assertEquals(listOf(SKIPPED, SKIPPED, SKIPPED, REACHABLE), b)
        assertEquals(listOf("b0", "b1", "b2"), requests.cancelled.sorted())
        val result = NetworkProber.Result(a, b, elapsedMs = 0)
        assertEquals(Regime.NORMAL, result.regime)
        assertFalse(result.inconclusive || result.partial)
        assertEquals("allowed 4/4, blocked 1/4 reachable, 3 not awaited", result.summary())
    }

    @Test
    fun answersBeforeTheExitStayAndANetworkLostBeforeItStillMakesTheCheckInconclusive() = runBlocking {
        val requests = Requests()
        val round = round(requests, stopAtNormal = true)
        settle()
        requests.answer("a0", REACHABLE)
        requests.answer("b2", UNREACHABLE)
        requests.answer("a1", NETWORK_GONE)
        settle()
        assertFalse(round.isCompleted)
        requests.answer("b3", REACHABLE)
        val (a, b) = round.await()
        assertEquals(listOf(REACHABLE, NETWORK_GONE, SKIPPED, SKIPPED), a)
        assertEquals(listOf(SKIPPED, SKIPPED, UNREACHABLE, REACHABLE), b)
        assertEquals(Regime.NORMAL, RegimeClassifier.classify(a, b))
        assertTrue(RegimeClassifier.inconclusive(a, b))
    }

    @Test
    fun anAllowedAnswerDoesNotEndTheCheck() = runBlocking {
        val requests = Requests()
        val round = round(requests, stopAtNormal = true)
        settle()
        allowed.forEach { requests.answer(it, REACHABLE) }
        settle()
        assertFalse(round.isCompleted)
        blocked.forEach { requests.answer(it, TIMEOUT) }
        val (a, b) = round.await()
        assertEquals(List(4) { REACHABLE }, a)
        assertEquals(List(4) { TIMEOUT }, b)
        assertTrue(requests.cancelled.isEmpty())
    }

    @Test
    fun withoutABlockedAnswerTheWaitIsFullAndTheVerdictsDoNotChange() = runBlocking {
        // Whitelists with an allowed address missing (partial), and no internet: every request is awaited.
        for ((first, last) in listOf(REACHABLE to TIMEOUT, UNREACHABLE to UNREACHABLE)) {
            val requests = Requests()
            val round = round(requests, stopAtNormal = true)
            settle()
            (allowed - "a3").forEach { requests.answer(it, first) }
            blocked.forEach { requests.answer(it, UNREACHABLE) }
            settle()
            assertFalse(round.isCompleted)
            requests.answer("a3", last)
            val (a, b) = round.await()
            assertFalse(a.contains(SKIPPED) || b.contains(SKIPPED))
            val result = NetworkProber.Result(a, b, elapsedMs = 0)
            if (first == REACHABLE) {
                assertEquals(Regime.WHITELIST, result.regime)
                assertTrue(result.partial)
            } else {
                assertEquals(Regime.NO_INTERNET, result.regime)
            }
            assertFalse(result.inconclusive)
            assertEquals(false, result.summary().contains("not awaited"))
        }
    }

    @Test
    fun withoutTheEarlyExitEveryRequestIsAwaited() = runBlocking {
        // «Починка» counts the answers of all the addresses.
        val requests = Requests()
        val round = round(requests, stopAtNormal = false)
        settle()
        requests.answer("b0", REACHABLE)
        settle()
        assertFalse(round.isCompleted)
        (allowed + blocked - "b0").forEach { requests.answer(it, TIMEOUT) }
        val (a, b) = round.await()
        assertEquals(List(4) { TIMEOUT }, a)
        assertEquals(listOf(REACHABLE, TIMEOUT, TIMEOUT, TIMEOUT), b)
        assertTrue(requests.cancelled.isEmpty())
    }

    @Test
    fun aSkippedRequestIsNeitherReachableNorALostNetwork() {
        assertFalse(SKIPPED.reachable)
        assertEquals(Regime.NO_INTERNET, RegimeClassifier.classify(List(4) { SKIPPED }, List(4) { SKIPPED }))
        assertEquals(Regime.WHITELIST, RegimeClassifier.classify(listOf(REACHABLE, SKIPPED), List(4) { SKIPPED }))
        assertFalse(RegimeClassifier.inconclusive(List(4) { SKIPPED }, List(4) { SKIPPED }))
    }
}
