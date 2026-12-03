package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RuleSets
import io.nekohasekai.sagernet.simple.SimpleUi
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import java.io.File

/**
 * The Снимок настроек on the device: gathers the stored settings, own groups, routing profile and selected server
 * (both processes read the same rows, so both build the same snapshot), builds it ([SettingsSnapshot]) and queues it
 * when it changed or a day passed ([SnapshotQueue]). Nothing intercepts settings writes (spec): the check runs at each
 * send (C6), after a remote change (C7), after a backup restore and when telemetry goes on.
 */
object TelemetrySnapshot {

    /**
     * Queues a snapshot if it changed or a day passed since the last one. Blocking (reads `sager_net.db` and
     * `telemetry.db`): call it off the main thread. Callable from UI and `:bg`. Never throws; null when it could not run
     * (no telemetry in the build, a database unreadable).
     */
    @JvmStatic
    fun checkNow(reason: String): SnapshotQueue.Outcome? {
        if (!Telemetry.configured) return null
        return try {
            // Telemetry off: do not read the settings for nothing.
            val enabled = TelemetryQueue.withStore { it.enabled() } ?: return null
            if (!enabled) return SnapshotQueue.Outcome.OFF
            val built = SettingsSnapshot.build(gather())
            if (built == null) {
                Log.w(TelemetryQueue.TAG, "settings snapshot over the size limit ($reason)")
                return SnapshotQueue.Outcome.TOO_BIG
            }
            val now = TelemetryQueue.now()
            val outcome = TelemetryQueue.withStore { store ->
                SnapshotQueue.offer(store, built.hash, now) {
                    TelemetryQueue.event(TYPE, built.fields()).queued()
                }
            }
            Log.i(TelemetryQueue.TAG, "settings snapshot ($reason): $outcome ${built.hash.take(12)}")
            outcome
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "settings snapshot failed ($reason)", e)
            null
        }
    }

    /** [checkNow] on the telemetry thread; returns at once. Never throws. */
    @JvmStatic
    fun check(reason: String) {
        if (!Telemetry.configured) return
        try {
            TelemetryQueue.executor.execute { checkNow(reason) }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "settings snapshot not started", e)
        }
    }

    /**
     * Telemetry went on (TelemetrySwitch): the backend may know nothing of this device, so the last snapshot is
     * forgotten and the next check queues one; the check is started here. Runs inside the reconciliation, so it only
     * clears two state rows there; the snapshot itself is built on the telemetry thread.
     */
    @JvmStatic
    fun onTelemetryOn() {
        TelemetryQueue.withStore { SnapshotQueue.forget(it) }
        check("telemetry on")
    }

    const val TYPE = "settings_snapshot"

    // ------------------------------------------------------------------------------------------------ gathering

    private fun gather(): SettingsSnapshot.Input {
        val rows = DataStore.configurationStore.all()
        val groups = SagerDatabase.groupDao.allGroups()
        val byId = groups.associateBy { it.id }
        val domains = Telemetry.config.domains
        fun own(group: ProxyGroup?) = group != null && group.isSubscription && OwnSubscriptions.isOwn(group.url, domains)
        fun long(key: String) = rows[key]?.trim()?.toLongOrNull() ?: 0L

        val ownGroups = SettingsSnapshot.ownGroups(groups, domains, { it.url }) { group, sub ->
            SettingsSnapshot.Group(
                sub = sub,
                archive = group.archive,
                skipAutoUpdate = group.skipAutoUpdate,
                autoClearUnavailable = group.autoClearUnavailable,
                frontProxy = group.frontProxyId > 0,
                landingProxy = group.landingProxyId > 0,
                ownRoute = group.routeId > 0,
                importSubRoute = group.importSubRoute,
                optionsJson = group.subOptions.toJsonString(),
            )
        }

        val selectedId = long(Key.PROFILE_ID)
        val autos = setOf(TrafficModes.KEY_MANAGED_AUTO, TrafficModes.KEY_MANAGED_AUTO_WHITELIST, TrafficModes.KEY_MANAGED_COUNTRY)
            .map(::long).filter { it > 0 }.toSet()
        val profile = ProfileManager.getProfile(selectedId)
        val selected = when {
            profile == null -> null
            profile.id in autos -> SettingsSnapshot.Selected.Auto
            // Its name, never displayName(): an unnamed server would show its address and port.
            own(byId[profile.groupId]) -> SettingsSnapshot.Selected.Own(profile.outbound.name.ifBlank { profile.displayType() })
            else -> SettingsSnapshot.Selected.Foreign
        }

        // RouteManager.routeIdFor without its fallback that writes: the group's profile, else the global one.
        val groupRoute = profile?.let { byId[it.groupId]?.routeId } ?: -1L
        val globalRoute = rows[SETTING_ROUTE.key]?.let(SETTING_ROUTE::decode) ?: SETTING_ROUTE.default
        val routeId = listOf(groupRoute, globalRoute).firstOrNull { RouteManager.isUsable(it) }
        val route = routeId?.let { RouteManager.get(it) }
        val source = route?.let {
            routeSource(it, long(TrafficModes.KEY_MANAGED_SMART_ROUTE), long(TrafficModes.KEY_MANAGED_WHITELIST_ROUTE), byId)
        }
        val catalog by lazy { RouteManager.catalog() }

        return SettingsSnapshot.Input(
            rows = rows,
            groups = ownGroups,
            route = route,
            routeSource = source?.first,
            builtinRuleSet = { name -> !RuleSets.isUrl(name) && catalog.urlOf(name) != null },
            selected = selected,
            advanced = advancedMode(),
            routeName = source?.second,
        )
    }

    private val SETTING_ROUTE = io.nekohasekai.sagernet.database.SettingsRegistry.CURRENT_ROUTE_ID

    /**
     * The source of [profile] and the name sent for it. A built-in route sends a fixed token, never its stored name: a
     * managed id restored from a crafted backup can point at a user's route, which then shows only the token.
     */
    private fun routeSource(profile: RouteProfile, smartId: Long, whitelistId: Long, groups: Map<Long, ProxyGroup>): Pair<String, String?> {
        val domains = Telemetry.config.domains
        return when {
            // «Умный» is the remote «Bypass Russia» profile (TrafficModes.ensureSmartRoute).
            profile.id == smartId && !profile.is_raw && profile.is_remote && profile.remote_url == TrafficModes.SMART_ROUTE_URL ->
                "builtin" to "smart"
            // «Белые списки» is a local profile (TrafficModes.ensureWhitelistRoute).
            profile.id == whitelistId && !profile.is_raw && !profile.is_remote && profile.source_gid <= 0 -> "builtin" to "whitelist"
            profile.is_raw -> "raw" to null
            profile.source_gid > 0 -> {
                val group = groups[profile.source_gid]
                if (group != null && group.isSubscription && OwnSubscriptions.isOwn(group.url, domains)) "own" to profile.name
                else "foreign" to null
            }
            profile.is_remote -> if (OwnSubscriptions.isOwn(profile.remote_url, domains)) "own" to profile.name else "remote" to null
            else -> "user" to null
        }
    }

    private val EMPTY_MAP = Regex("<map\\s*/>")
    private val ADVANCED = Regex("<boolean\\s+name=\"${SimpleUi.KEY_ADVANCED}\"\\s+value=\"(true|false)\"")

    /**
     * The advanced mode (SharedPreferences [SimpleUi.PREFS], written by the UI only) read from its file, so `:bg`, which
     * has no fresh copy in memory, sees what the UI sees: false without a file, null when it cannot be read. While
     * SharedPreferences rewrites the file, the last whole copy is its `.bak` (read first, as SharedPreferencesImpl does).
     */
    private fun advancedMode(): Boolean? = try {
        val file = File(SagerNet.application.applicationInfo.dataDir, "shared_prefs/${SimpleUi.PREFS}.xml")
        val backup = File(file.path + ".bak")
        val source = if (backup.isFile) backup else file
        if (!source.isFile) {
            false
        } else {
            val text = source.readText()
            // Half written: unknown, not "off".
            if ("</map>" !in text && !EMPTY_MAP.containsMatchIn(text)) null else ADVANCED.find(text)?.groupValues?.get(1)?.toBoolean() ?: false
        }
    } catch (e: Exception) {
        null
    }
}
