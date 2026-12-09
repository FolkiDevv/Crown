package io.nekohasekai.sagernet.simple.autoselector

/**
 * Crown (touch point 37, #126): which stored server results the managed «Авто» may start from. A result says nothing
 * about which servers work in another physical network, so only results taken in the network the device is in now
 * count: for the core's warm health (ConfigGenerator) and for the order of the build (AutoSelectorPlanner).
 */
object WarmCutoff {

    /**
     * Unix seconds before which a result was taken in another network, at [nowSec]. [since] is
     * `RegimeStore.networkSince()`: the network the running (or the last) VPN session saw and when it first saw it
     * (unix ms). It counts only for [network], the physical network now, and only from this boot ([bootMs], unix ms):
     * handles start over at boot. Otherwise the network is new or unknown, and no stored result counts ([nowSec]).
     */
    fun of(since: Pair<Long, Long>?, network: Long?, nowSec: Long, bootMs: Long): Long {
        if (since == null || network == null) return nowSec
        val (handle, atMs) = since
        if (handle != network || atMs < bootMs) return nowSec
        return minOf(atMs / 1000, nowSec)
    }
}
