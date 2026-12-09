package io.nekohasekai.sagernet.simple.regime

import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore

/**
 * The network check's result in DataStore (`simple_regime`, design.md D6), which both processes read the same way. The
 * physical network is `SagerNet.underlyingNetwork`, which both processes keep from DefaultNetworkListener (a request
 * without the VPN, so never the VPN network itself).
 */
object RegimeStore {

    const val KEY_REGIME = "simple_regime"

    fun read(): RegimeRecord? = RegimeRecord.parse(DataStore.configurationStore.getString(KEY_REGIME))

    /**
     * Stores [record] as the result in force. A verdict ([RegimeRecord.regime] set) is also remembered for its network
     * in [KEY_RECENT], unless [remember] is false (a verdict taken from there: its age stays). Only `:bg` writes, inside
     * TrafficModeApplier.applyRegime's transaction.
     */
    fun write(record: RegimeRecord, remember: Boolean = true) {
        DataStore.configurationStore.putString(KEY_REGIME, record.encode())
        val regime = record.regime ?: return
        if (!remember) return
        val recent = DataStore.configurationStore.getString(KEY_RECENT)
        DataStore.configurationStore.putString(
            KEY_RECENT,
            RecentRegimes.add(recent, regime, record.network, System.currentTimeMillis()),
        )
    }

    /** The verdicts of the last few networks ([RecentRegimes]); a new key, so a UI of an older version ignores it. */
    const val KEY_RECENT = "simple_regime_recent"

    /** The verdict remembered for [network] in this boot and not too old ([RecentRegimes.find]); null when none. */
    fun recent(network: Long): RecentRegimes.Entry? {
        val now = System.currentTimeMillis()
        val boot = now - SystemClock.elapsedRealtime()
        return RecentRegimes.find(DataStore.configurationStore.getString(KEY_RECENT), network, now, boot)
    }

    /** The handle of the physical network now, null when there is none. */
    fun currentNetwork(): Long? = SagerNet.underlyingNetwork?.networkHandle

    /** Whether «Авто» routes with the whitelist rules now: whitelists were found in this very physical network. */
    fun whitelistsDetected(): Boolean = read()?.whitelistsIn(currentNetwork()) == true

    /**
     * The running core routes by the whitelist rules of «Авто» (its clash mode, AutoRegime), written by `:bg` whenever
     * it sets the mode and cleared when the VPN stops; the home screen's mode card reads it.
     */
    const val KEY_WHITELIST_RULES = "simple_regime_rules_whitelist"

    fun whitelistRulesRunning(): Boolean = DataStore.configurationStore.getBoolean(KEY_WHITELIST_RULES) ?: false

    fun setWhitelistRulesRunning(value: Boolean) {
        if (whitelistRulesRunning() == value) return
        if (value) DataStore.configurationStore.putBoolean(KEY_WHITELIST_RULES, true)
        else DataStore.configurationStore.remove(KEY_WHITELIST_RULES)
    }

    /**
     * When the running VPN session first saw the physical network it is in (`handle@unix ms`), written by
     * NetworkRegimeWatcher: health older than this (another network, an earlier session, health the auto-selector
     * restored from storage) says nothing about which servers work here.
     */
    const val KEY_NETWORK_SINCE = "simple_network_since"

    /** Stores that the session saw [network] at [at] (unix ms); an older observation never replaces a newer one. */
    fun writeNetworkSince(network: Long, at: Long) = synchronized(sinceLock) {
        // Only `:bg` (NetworkRegimeWatcher) writes it; the lock keeps two overlapping writes from reading the same old
        // value, so an older observation can never land after a newer one.
        val stored = networkSince()
        if (stored != null && stored.second > at) return@synchronized
        DataStore.configurationStore.putString(KEY_NETWORK_SINCE, "$network@$at")
    }

    private val sinceLock = Any()

    /** The network and the time of [KEY_NETWORK_SINCE], null when missing or damaged. */
    fun networkSince(): Pair<Long, Long>? {
        val text = DataStore.configurationStore.getString(KEY_NETWORK_SINCE) ?: return null
        val network = text.substringBefore('@', "").toLongOrNull() ?: return null
        val at = text.substringAfter('@', "").toLongOrNull() ?: return null
        return network to at
    }

    /** Since when the physical network the device is in now has been seen by the running session; null when unknown. */
    fun currentNetworkSince(): Long? {
        val (network, at) = networkSince() ?: return null
        return at.takeIf { network == currentNetwork() }
    }
}
