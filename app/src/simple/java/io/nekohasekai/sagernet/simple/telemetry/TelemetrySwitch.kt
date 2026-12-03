package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * The "telemetry on" flag in `telemetry.db` follows the own subscriptions (spec «Включение и Прощальная отправка»,
 * design D5). It is reconciled by an explicit call: after every `GroupRepo` write (add, save, delete: imports, URL edits
 * and deletes of both interfaces go through it), after a backup restore, at each start of UI and `:bg`, and (C6) at
 * each send. While it is off nothing is queued.
 */
object TelemetrySwitch {

    /** `GroupRepo` wrote a group or a restore replaced them: reconcile on the telemetry thread. Never throws. */
    @JvmStatic
    fun groupsChanged(reason: String) {
        if (!Telemetry.configured) return
        try {
            TelemetryQueue.executor.execute { reconcileNow(reason) }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "telemetry reconciliation not started", e)
        }
    }

    /**
     * Reconciles the flag with the stored groups now (blocking, off the main thread) and runs the hook of a change.
     * Null when it could not run: no telemetry, or `sager_net.db` or `telemetry.db` unreadable. A database that fails
     * to read never counts as "no own subscription", or a broken read would start a farewell.
     */
    @JvmStatic
    fun reconcileNow(reason: String): TelemetryTransition? {
        if (!Telemetry.configured) return null
        val state = try {
            OwnState.of(SagerDatabase.groupDao.allGroups())
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "telemetry reconciliation skipped: groups not read", e)
            return null
        }
        val transition = TelemetryQueue.withStore { it.reconcile(state.own, state.pairs) } ?: return null
        when (transition) {
            TelemetryTransition.ON -> onTelemetryOn(reason)
            TelemetryTransition.OFF -> onTelemetryOff(reason)
            TelemetryTransition.NONE -> Unit
        }
        return transition
    }

    /** Whether own subscriptions are stored, and their identity pairs as JSON (null without one). */
    class OwnState(@JvmField val own: Boolean, @JvmField val pairs: String?) {
        companion object {
            fun of(groups: List<ProxyGroup>): OwnState =
                of(groups, Telemetry.config.domains, { it.url }, Telemetry::effectiveHwid)

            /**
             * [items] are the stored groups (archived ones count), [urlOf] their subscription URL ("" for an ordinary
             * group). Own when one URL's host is in [domains], whether or not it has a shortUuid for a pair.
             */
            @JvmStatic
            fun <T> of(items: List<T>, domains: List<String>, urlOf: (T) -> String, hwidOf: (T) -> String): OwnState {
                val own = items.filter { urlOf(it).isNotEmpty() && OwnSubscriptions.isOwn(urlOf(it), domains) }
                if (own.isEmpty()) return OwnState(false, null)
                return OwnState(true, pairsJson(OwnSubscriptions.identities(own, domains, urlOf, hwidOf)))
            }
        }
    }

    /** The stored form of identity pairs: `[{"sub": …, "hwid": …}]` in the order given. */
    @JvmStatic
    fun pairsJson(identities: List<TelemetryIdentity>): String {
        val array = JSONArray()
        for (identity in identities) array.put(JSONObject().put("sub", identity.sub).put("hwid", identity.hwid))
        return array.toString()
    }

    /**
     * HOOK (C6): telemetry went on (an own subscription appeared, or came back during a farewell). C6 schedules the
     * periodic sender and a one-time "send now" here, and cancels a running farewell (its unsent `farewell` goes).
     */
    private fun onTelemetryOn(reason: String) {
        Log.i(TelemetryQueue.TAG, "telemetry on ($reason)")
    }

    /**
     * HOOK (C6): telemetry went off: the last own subscription is gone. C6 starts the farewell send here (a one-time job
     * with network and retries, using [TelemetryStore.pairs], which stay stored). Nothing is queued from now on.
     */
    private fun onTelemetryOff(reason: String) {
        Log.i(TelemetryQueue.TAG, "telemetry off ($reason): farewell starts here (C6)")
    }
}
