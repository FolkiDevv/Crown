package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject

/**
 * The pure part of applying an Удалённое изменение: how `split_tunnel` and `traffic_mode` land on the two app lists
 * of the simple interface, what the history shows as before → after, the outcome, and the remote list. No Android.
 */
object RemoteChangePlan {

    /** The simple interface's stored traffic state: the mode key and its two app lists (TrafficModes). */
    data class Lists(val mode: String, val selected: List<String>, val bypass: List<String>)

    /**
     * The split tunnel in effect for [lists] in the remote form: «Только выбранные приложения» is `bypass = false`
     * with the selected apps; any other mode is `bypass = true` with the bypass list, on when the list has apps.
     */
    @JvmStatic
    fun split(lists: Lists): RemoteSplit = if (lists.mode == MODE_APPS) {
        RemoteSplit(enabled = true, bypass = false, packages = lists.selected)
    } else {
        RemoteSplit(enabled = lists.bypass.isNotEmpty(), bypass = true, packages = lists.bypass)
    }

    /**
     * The lists after [change]'s `split_tunnel` (first) and `traffic_mode`, the packages dropped as not installed, and
     * the parts not applied ([unapplied], `key:reason`, e.g. `traffic_mode:no_apps`).
     */
    class Applied(val lists: Lists, val dropped: List<String>, val unapplied: List<String> = emptyList())

    /**
     * spec «Применение тем же путём, что локальная правка»: the split tunnel's scope is written before the mode. Fields
     * missing from the change keep their value in effect. Off: the bypass list is emptied and «Только выбранные» falls
     * back to «Авто» (the selected list stays for a later choice). Through the VPN only: the packages become the
     * selected list and the mode «Только выбранные приложения». Bypass: the packages become the bypass list, and
     * «Только выбранные» falls back to «Авто». A `traffic_mode` of the same change is applied after that.
     *
     * «Только выбранные приложения» with no app left is never applied (by hand the app refuses it, ModesViewModel; the
     * applier would fall back to «Авто» while the result said `applied`): the part that asked for it keeps what was in
     * effect and is reported as `<key>:no_apps` — a `split_tunnel` that empties the list keeps the lists in effect, a
     * `traffic_mode: apps` keeps the mode. The value is valid by the contract (the backend cannot know the device's
     * apps), so this is `partially_skipped`, not a rejection.
     */
    @JvmStatic
    fun apply(current: Lists, settings: RemoteSettings, installed: (String) -> Boolean): Applied {
        var lists = current
        val dropped = ArrayList<String>()
        settings.split?.let { change ->
            val now = split(current)
            val enabled = change.enabled ?: (now.enabled == true)
            val bypass = change.bypass ?: (now.bypass != false)
            val packages = (change.packages ?: now.packages.orEmpty()).let { list ->
                if (change.packages == null) list else list.filter { p -> installed(p).also { if (!it) dropped.add(p) } }
            }
            lists = when {
                !enabled -> lists.copy(mode = if (lists.mode == MODE_APPS) MODE_AUTO else lists.mode, bypass = emptyList())
                !bypass -> lists.copy(mode = MODE_APPS, selected = packages)
                else -> lists.copy(mode = if (lists.mode == MODE_APPS) MODE_AUTO else lists.mode, bypass = packages)
            }
        }
        val afterSplit = lists
        settings.trafficMode?.let { lists = lists.copy(mode = it) }
        val unapplied = ArrayList<String>()
        if (lists.mode == MODE_APPS && lists.selected.isEmpty()) {
            if (settings.split != null && afterSplit.mode == MODE_APPS && afterSplit.selected.isEmpty()) {
                lists = current
                unapplied.add("split_tunnel:$NO_APPS")
            } else {
                lists = afterSplit
            }
            // Only when the mode in effect is not «Только выбранные» (with its apps) already.
            if (settings.trafficMode == MODE_APPS && lists.mode != MODE_APPS) unapplied.add("traffic_mode:$NO_APPS")
        }
        return Applied(lists, dropped, unapplied)
    }

    /**
     * What a claimed change still has to do, read from its history record (each step is recorded when it ends): the
     * effects ([effects]: the settings into effect, the own subscriptions' interval cleared when [ownIntervals]) run
     * until the record says `effects`; the actions without a stored result run, in order. A change resumed after its
     * process died between the claim and the end runs exactly this, nothing twice.
     */
    class Remaining(val effects: Boolean, val ownIntervals: Boolean, val actions: List<String>)

    @JvmStatic
    fun settingKeys(record: JSONObject): Set<String> {
        val settings = record.optJSONArray("settings") ?: return emptySet()
        return (0 until settings.length()).mapNotNull { settings.optJSONObject(it)?.optString("key") }.toSet()
    }

    @JvmStatic
    fun remaining(record: JSONObject): Remaining {
        val effects = !record.optBoolean("effects")
        val results = record.optJSONObject("results")
        return Remaining(
            effects = effects,
            ownIntervals = effects && "sub_auto_update" in settingKeys(record),
            actions = actionsOf(record.optJSONArray("actions")).map { it.action }.filter { results?.has(it) != true },
        )
    }

    /** A split tunnel as the history keeps it: `{enabled, bypass, count}` (never the package names). */
    @JvmStatic
    fun splitJson(split: RemoteSplit): JSONObject = JSONObject()
        .put("enabled", split.enabled == true)
        .put("bypass", split.bypass != false)
        .put("count", split.packages?.size ?: 0)

    /**
     * The history row of a split tunnel change: [splitJson] of both sides; when only the apps changed and their number
     * stayed the same, the after side is marked `replaced` so the row does not read as no change.
     */
    @JvmStatic
    fun splitRow(before: RemoteSplit, after: RemoteSplit): Pair<JSONObject, JSONObject> {
        val b = splitJson(before)
        val a = splitJson(after)
        if (b.toString() == a.toString() && before.packages.orEmpty().toSet() != after.packages.orEmpty().toSet()) {
            a.put("replaced", true)
        }
        return b to a
    }

    /** The change's own form (wire field names), kept with the history so a resumed change knows its actions. */
    @JvmStatic
    fun actionsJson(actions: List<RemoteAction>): JSONArray = JSONArray().apply {
        for (a in actions) {
            val item = JSONObject().put("action", a.action)
            a.server?.let { s -> item.put("server", if (s.auto) JSONObject().put("auto", true) else JSONObject().put("name", s.name)) }
            put(item)
        }
    }

    @JvmStatic
    fun actionsOf(json: JSONArray?): List<RemoteAction> {
        if (json == null) return emptyList()
        return (0 until json.length()).mapNotNull { i ->
            val item = json.optJSONObject(i) ?: return@mapNotNull null
            val name = item.optString("action").takeIf { it in RemoteChangeCheck.ACTIONS } ?: return@mapNotNull null
            val server = item.optJSONObject("server")?.let { s ->
                if (s.optBoolean("auto")) RemoteServer(null) else s.optString("name").takeIf { it.isNotEmpty() }?.let(::RemoteServer)
            }
            RemoteAction(name, server)
        }
    }

    // ------------------------------------------------------------------------------------------------ outcome

    const val APPLIED = "applied"
    const val PARTIALLY_SKIPPED = "partially_skipped"
    const val REJECTED = "rejected"

    /** Action results. */
    const val DONE = "done"
    const val STARTED = "started"
    const val SERVICE_OFF = "service_off"
    const val UNAVAILABLE = "unavailable"

    /**
     * The status of a claimed change: `partially_skipped` when a package was dropped or an action could not run
     * ([UNAVAILABLE]); an action skipped because the service is off ([SERVICE_OFF]) is the rule, not a skip of the
     * change (spec: «записывают выбор и дают skipped: service_off»), so it stays `applied`.
     */
    @JvmStatic
    fun status(dropped: List<String>, results: Map<String, String>, unapplied: List<String> = emptyList()): String =
        if (dropped.isNotEmpty() || unapplied.isNotEmpty() || results.values.any { it == UNAVAILABLE }) PARTIALLY_SKIPPED else APPLIED

    /**
     * `skipped` of `remote_change_result`: the dropped packages, the settings not applied (`key:reason`), then
     * `action:reason` of each action not done.
     */
    @JvmStatic
    fun skipped(dropped: List<String>, results: Map<String, String>, unapplied: List<String> = emptyList()): List<String> =
        dropped + unapplied + RemoteChangeCheck.ACTIONS.mapNotNull { a ->
            results[a]?.takeIf { it == SERVICE_OFF || it == UNAVAILABLE }?.let { "$a:$it" }
        }

    /**
     * spec «Уведомление «Настройки изменены администратором»»: none for a change of only «прислать журнал» and
     * «обновить подписку» (and none for a rejected one, which never gets here).
     */
    @JvmStatic
    fun notifies(settingKeys: Collection<String>, actions: List<RemoteAction>): Boolean =
        settingKeys.isNotEmpty() || actions.any { it.action !in QUIET_ACTIONS }

    private val QUIET_ACTIONS = setOf(RemoteChangeCheck.SEND_LOG, RemoteChangeCheck.UPDATE_SUBSCRIPTION)

    /** The id of the one `remote_change_result` of [key] (a change id, or a hash of a wrapper without one): 32 hex. */
    @JvmStatic
    fun resultEventId(key: String): String = sha256Hex("crown-remote-change-result\n$key").take(32)

    /**
     * The event id of a rejected change's result: per reason and change id, never the id of the applied result of the
     * same (unverified) id ([resultEventId] of the bare id), so a rejected copy cannot hide the real result (probe,
     * review V3 / R2-1).
     */
    @JvmStatic
    fun rejectedEventId(reason: String, changeId: String): String = resultEventId("rejected:$reason:$changeId")

    /** A UUID-shaped `change_id` for a result whose change gave no id (a wrapper that never parsed). */
    @JvmStatic
    fun wrapperId(signed: TelemetryProtocol.SignedChange): String {
        val hex = sha256Hex("crown-remote-change-wrapper\n${signed.kid}\n${signed.payload}\n${signed.sig}")
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    private fun sha256Hex(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    const val MODE_AUTO = "auto"
    const val MODE_APPS = "apps"

    /** Reason of a setting not applied: «Только выбранные приложения» with no app. */
    const val NO_APPS = "no_apps"

    @JvmStatic
    fun strings(json: JSONArray?): List<String> = (0 until (json?.length() ?: 0)).map { json!!.getString(it) }
}
