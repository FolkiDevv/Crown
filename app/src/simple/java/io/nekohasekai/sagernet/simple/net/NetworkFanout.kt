package io.nekohasekai.sagernet.simple.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The default-network events behind `DefaultNetworkListener` (upstream touch point 35, Crown #131).
 *
 * Upstream ran every listener in turn on one actor (`Dispatchers.Unconfined`): a box listener waiting up to a second for
 * LinkProperties held every other listener and every `start`/`stop` behind it, and `Unconfined` could run all of them on
 * the thread that sent a message (the service's main thread). Here:
 * - events ([put], [update], [lost]) and the listener table ([start], [stop]) change state under one lock and return at
 *   once: no caller waits for a listener, and no listener runs on a caller's thread;
 * - each listener has its own coroutine in [scope] that takes its events in the order they happened, so one listener
 *   never sees a network after the loss that followed it, and a slow listener delays only itself;
 * - [start] returns the listener's first callback (with the known network), the only wait its caller may want;
 * - a listener that only stores the network ([startInline]) runs at once, under the lock, ahead of every listener
 *   coroutine: a listener coroutine that reads that store after its own write never finds an older network there.
 *
 * Generic over the network type so the JVM tests need no `android.net.Network`.
 */
class NetworkFanout<N : Any>(
    private val scope: CoroutineScope,
    private val register: () -> Unit,
    private val unregister: () -> Unit,
    private val label: (Any) -> String,
    private val clock: () -> Long,
    private val log: Log,
) {
    interface Log {
        fun info(message: String)
        fun debug(message: String)
        fun warn(message: String, error: Throwable?)
    }

    enum class Kind(val text: String) { START("Start"), PUT("Put"), UPDATE("Update"), LOST("Lost") }

    private class Item<N>(
        val kind: Kind,
        val network: N?,
        val queuedAt: Long,
        val listeners: Int,
        val firstCallback: CompletableDeferred<Unit>?,
    )

    private inner class Slot(val key: Any, val listener: suspend (N?) -> Unit) {
        val queue = ArrayDeque<Item<N>>() // guarded by lock
        val wake = Channel<Unit>(Channel.CONFLATED)
        lateinit var job: Job

        /** Under the lock. The same network right after a queued one is dropped: the listener gets it anyway. */
        fun offer(item: Item<N>) {
            val last = queue.lastOrNull()
            if (item.firstCallback == null && last != null && last.network == item.network) return
            queue.addLast(item)
            wake.trySend(Unit)
        }

        fun close() {
            job.cancel()
            queue.forEach { it.firstCallback?.complete(Unit) }
            queue.clear()
        }
    }

    private val lock = Any()
    private val slots = LinkedHashMap<Any, Slot>()
    private val inline = LinkedHashMap<Any, (N?) -> Unit>()
    private val empty get() = slots.isEmpty() && inline.isEmpty()
    private var network: N? = null
    private val pendingRequests = ArrayList<CompletableDeferred<N>>()

    /**
     * Adds (or replaces) the listener under [key]; the first listener registers the system callback. The result completes
     * once the listener has had the known network (at once when none is known yet), and fails with the listener's error
     * (the listener is then removed). Never waits for other listeners.
     */
    fun start(key: Any, listener: suspend (N?) -> Unit): Deferred<Unit> = synchronized(lock) {
        val replaced = slots.remove(key)
        replaced?.close()
        val replacedInline = inline.remove(key)
        if (empty && replaced == null && replacedInline == null) register()
        val slot = Slot(key, listener)
        slots[key] = slot
        val first = CompletableDeferred<Unit>()
        val known = network
        if (known != null) {
            slot.offer(Item(Kind.START, known, clock(), slots.size + inline.size, first))
        } else {
            first.complete(Unit)
        }
        slot.job = scope.launch { work(slot) }
        first
    }

    /**
     * As [start] for a listener that only stores the network (no IPC, no waiting): it runs at once on the caller's or the
     * event's thread, under the lock, before any listener coroutine gets the event.
     */
    fun startInline(key: Any, listener: (N?) -> Unit) = synchronized(lock) {
        val replaced = slots.remove(key)
        replaced?.close()
        val replacedInline = inline.remove(key)
        if (empty && replaced == null && replacedInline == null) register()
        inline[key] = listener
        network?.let { listener(it) }
    }

    /** Removes the listener: it gets no more events, and a callback in progress is cancelled at its next suspension. */
    fun stop(key: Any) {
        synchronized(lock) {
            val slot = slots.remove(key)
            val removedInline = inline.remove(key)
            if (slot == null && removedInline == null) return
            slot?.close()
            if (empty) {
                network = null
                runCatching { unregister() }.onFailure { log.warn("DefaultNetworkListener unregister failed", it) }
            }
        }
    }

    /** The current network, or a wait for the next one. Needs a listener, as upstream did. */
    fun awaitNetwork(): Deferred<N> = synchronized(lock) {
        check(!empty) { "Getting network without any listeners is not supported" }
        network?.let { CompletableDeferred(it) } ?: CompletableDeferred<N>().also { pendingRequests += it }
    }

    fun put(network: N) = publish(Kind.PUT, network)

    fun update(network: N) = publish(Kind.UPDATE, network)

    fun lost(network: N) = publish(Kind.LOST, network)

    private fun publish(kind: Kind, event: N) {
        val begin = clock()
        val listeners = synchronized(lock) {
            when (kind) {
                Kind.PUT -> {
                    network = event
                    pendingRequests.forEach { it.complete(event) }
                    pendingRequests.clear()
                }
                Kind.UPDATE -> if (network != event) return
                Kind.LOST -> if (network != event) return else network = null
                Kind.START -> error("not an event")
            }
            val value = network
            val count = slots.size + inline.size
            inline.forEach { (key, listener) ->
                try {
                    listener(value)
                } catch (e: Exception) {
                    log.warn("DefaultNetworkListener ${kind.text} listener=${label(key)} failed", e)
                }
            }
            slots.values.forEach { it.offer(Item(kind, value, begin, count, null)) }
            count
        }
        // Diagnostics (night / airplane mode, #131): elapsed is the hand-off only; each listener logs its own time.
        val line = "DefaultNetworkListener ${kind.text} network=$event listeners=$listeners " +
            "elapsed=${clock() - begin}ms thread=${Thread.currentThread().name}"
        if (kind == Kind.UPDATE) log.debug(line) else log.info(line)
    }

    private suspend fun work(slot: Slot) {
        while (true) {
            val item = synchronized(lock) { slot.queue.removeFirstOrNull() }
            if (item == null) {
                slot.wake.receive()
                continue
            }
            run(slot, item)
        }
    }

    private suspend fun run(slot: Slot, item: Item<N>) {
        val begin = clock()
        try {
            slot.listener(item.network)
            item.firstCallback?.complete(Unit)
        } catch (e: CancellationException) {
            item.firstCallback?.complete(Unit)
            throw e
        } catch (e: Throwable) {
            log.warn("DefaultNetworkListener ${item.kind.text} listener=${label(slot.key)} failed", e)
            val first = item.firstCallback
            if (first != null) {
                // As upstream: a listener whose first callback fails is not kept.
                synchronized(lock) { if (slots[slot.key] === slot) stop(slot.key) }
                first.completeExceptionally(e)
                return
            }
        }
        // Per listener: elapsed is its own callback, wait the time its event queued behind its earlier ones.
        val line = "DefaultNetworkListener ${item.kind.text} network=${item.network} listener=${label(slot.key)} " +
            "listeners=${item.listeners} elapsed=${clock() - begin}ms wait=${begin - item.queuedAt}ms " +
            "thread=${Thread.currentThread().name}"
        if (item.kind == Kind.PUT || item.kind == Kind.LOST) log.info(line) else log.debug(line)
    }
}
