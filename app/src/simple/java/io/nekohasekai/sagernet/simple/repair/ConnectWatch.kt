package io.nekohasekai.sagernet.simple.repair

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The connects of this app's service as «Починка» counts them, and its one rule for waiting on a start or reload it
 * asked for: the next connect, then the service still connected. The user's run counts the home screen's state
 * callbacks (HomeViewModel); the remote run in `:bg` counts the service's own connects ([CoreConnects]). Pure.
 */
class ConnectWatch(private val connected: () -> Boolean) {

    private val count = MutableStateFlow(0)

    /** How many times the service has connected so far (each start and reload). */
    val connects: Int get() = count.value

    /** The service reports Connected (its state already is). */
    fun onConnected() = count.update { it + 1 }

    /** Until the service has connected more than [after] times and is connected; false after [timeoutMs]. */
    suspend fun awaitConnected(after: Int, timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        count.first { it > after }
        connected()
    } ?: false
}

/**
 * The connects of the service counted in its own process (`:bg`, ServiceConnects), from its hooks: [started] just
 * before it reports Connected, [stopped] just before it reports Stopped. The count rises together with [connected],
 * before the state reads Connected: whoever sees the state Connected sees the new count, and whoever sees the new
 * count sees the service connected — never a connect counted after a reader looked. [running]: the state is
 * Connecting or Connected (a stop path without the hook still ends it). Pure.
 */
class CoreConnects(private val running: () -> Boolean) {

    @Volatile
    private var up = false

    val watch = ConnectWatch { connected() }

    /** Started, not stopped since, and the service still connecting (only to report it) or connected. */
    fun connected(): Boolean = up && running()

    fun started() {
        up = true
        watch.onConnected()
    }

    fun stopped() {
        up = false
    }
}
