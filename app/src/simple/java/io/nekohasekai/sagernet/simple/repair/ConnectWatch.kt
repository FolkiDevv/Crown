package io.nekohasekai.sagernet.simple.repair

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The connects of this app's service as «Починка» counts them, and its one rule for waiting on a start or reload it
 * asked for: the next connect, then the service still connected. The user's run counts the home screen's state
 * callbacks (HomeViewModel); the remote run in `:bg` counts the service's own connects ([ServiceConnects]). Pure.
 */
class ConnectWatch(private val connected: () -> Boolean) {

    private val count = MutableStateFlow(0)

    /** How many times the service has connected so far (counted only after its state is Connected). */
    val connects: Int get() = count.value

    /** The service reports Connected (its state already is). */
    fun onConnected() = count.update { it + 1 }

    /** Until the service has connected more than [after] times and is connected; false after [timeoutMs]. */
    suspend fun awaitConnected(after: Int, timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        count.first { it > after }
        connected()
    } ?: false
}
