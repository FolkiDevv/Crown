package io.nekohasekai.sagernet.bg.test

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The engine lock a ranking before a start waits on: busy for too long, the start is told and the wait goes on. */
class TestEngineLockTest {

    @Test
    fun aFreeEngineIsTakenAtOnceWithoutBusy() = runBlocking {
        val mutex = Mutex()
        val busy = AtomicInteger()
        mutex.lockWithin(10_000) { busy.incrementAndGet() }
        assertTrue(mutex.isLocked)
        assertEquals(0, busy.get())
    }

    @Test
    fun aSessionHoldingTheEngineTooLongReportsBusyOnceThenTheWaitGoesOn() = runBlocking {
        val mutex = Mutex()
        val owner = Any()
        mutex.lock(owner)
        val busy = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        val waiter = async {
            mutex.lockWithin(50) {
                count.incrementAndGet()
                busy.complete(Unit)
            }
        }
        // Returns well before the other session ends, without the lock.
        withTimeout(5_000) { busy.await() }
        assertFalse(waiter.isCompleted)
        assertTrue(mutex.holdsLock(owner))
        mutex.unlock(owner)
        withTimeout(5_000) { waiter.await() }
        assertTrue(mutex.isLocked)
        assertFalse(mutex.holdsLock(owner))
        assertEquals(1, count.get())
    }

    @Test
    fun anEngineFreedInTimeIsNotReportedBusy() = runBlocking {
        val mutex = Mutex()
        mutex.lock()
        val count = AtomicInteger()
        // Undispatched: the waiter is already waiting in lockWithin when the engine is freed.
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { mutex.lockWithin(10_000) { count.incrementAndGet() } }
        assertFalse(waiter.isCompleted)
        mutex.unlock()
        withTimeout(5_000) { waiter.await() }
        assertTrue(mutex.isLocked)
        assertEquals(0, count.get())
    }
}
