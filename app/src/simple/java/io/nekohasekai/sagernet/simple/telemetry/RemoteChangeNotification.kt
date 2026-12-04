package io.nekohasekai.sagernet.simple.telemetry

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.SimpleActivity
import io.nekohasekai.sagernet.simple.SimpleSection
import org.json.JSONObject

/**
 * spec «Уведомление «Настройки изменены администратором»»: one notification per applied change, in its own channel
 * of default importance; the text is the client's own short list of the changes in the device language (never text
 * from the administrator). A tap opens the history in the simple interface, whatever the launch interface and the
 * advanced mode.
 */
object RemoteChangeNotification {

    const val CHANNEL = "simple-remote-changes"

    /** SimpleActivity extra: open «Изменения администратора» over the settings section. */
    const val EXTRA_HISTORY = "io.nekohasekai.sagernet.simple.REMOTE_HISTORY"

    private const val ID_BASE = 0x52_43_00

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.simple_remote_channel), NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = context.getString(R.string.simple_remote_channel_description) }
            )
        }
    }

    /** The intent that opens the history (also from the classic launch interface). */
    @JvmStatic
    fun historyIntent(context: Context): Intent = Intent(context, SimpleActivity::class.java)
        .putExtra(SimpleActivity.EXTRA_SECTION, SimpleSection.SETTINGS.name)
        .putExtra(EXTRA_HISTORY, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @JvmStatic
    fun show(context: Context, n: Long, record: JSONObject) {
        try {
            ensureChannel(context)
            // Shown after the actions ran: what became of them is known.
            val lines = RemoteChangeText.lines(context, record, results = true)
            val text = lines.joinToString("\n")
            val open = PendingIntent.getActivity(
                context, ID_BASE, historyIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_enhanced_encryption)
                .setContentTitle(context.getString(R.string.simple_remote_title))
                .setContentText(lines.firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            // One per change: a change shown again after its process died replaces its own notification.
            NotificationManagerCompat.from(context).notify(ID_BASE + (n % 0x100).toInt(), notification)
        } catch (e: SecurityException) {
            Log.i(TelemetryQueue.TAG, "remote change notification not allowed")
        } catch (e: Exception) {
            Log.w(TelemetryQueue.TAG, "remote change notification failed", e)
        }
    }
}

/** The short text of a history record, in the device language: one line per setting and per action. */
object RemoteChangeText {

    @JvmStatic
    fun lines(context: Context, record: JSONObject, results: Boolean): List<String> {
        val out = ArrayList<String>()
        val settings = record.optJSONArray("settings")
        for (i in 0 until (settings?.length() ?: 0)) {
            val item = settings!!.optJSONObject(i) ?: continue
            val key = item.optString("key")
            val label = keyLabel(context, key) ?: continue
            out.add(
                context.getString(
                    R.string.simple_remote_change_from_to, label,
                    value(context, key, item.opt("before")), value(context, key, item.opt("after")),
                )
            )
        }
        val outcome = record.optJSONObject("results")
        for (action in RemoteChangePlan.actionsOf(record.optJSONArray("actions"))) {
            var line = when (action.action) {
                RemoteChangeCheck.UPDATE_SUBSCRIPTION -> context.getString(R.string.simple_remote_action_update_subscription)
                RemoteChangeCheck.RECONNECT -> context.getString(R.string.simple_remote_action_reconnect)
                RemoteChangeCheck.SELECT_SERVER -> action.server?.name?.let { context.getString(R.string.simple_remote_action_select_server, it) }
                    ?: context.getString(R.string.simple_remote_action_select_auto)
                RemoteChangeCheck.RUN_REPAIR -> context.getString(R.string.simple_remote_action_run_repair)
                RemoteChangeCheck.SEND_LOG -> context.getString(R.string.simple_remote_action_send_log)
                else -> continue
            }
            if (results) {
                when (outcome?.optString(action.action)) {
                    RemoteChangePlan.SERVICE_OFF -> line += " — " + context.getString(R.string.simple_remote_result_service_off)
                    RemoteChangePlan.UNAVAILABLE -> line += " — " + context.getString(R.string.simple_remote_result_unavailable)
                }
            }
            out.add(line)
        }
        if (results) {
            val dropped = record.optJSONArray("dropped")
            if (dropped != null && dropped.length() > 0) {
                // A count, never the names: the operator chose them.
                out.add(context.resources.getQuantityString(R.plurals.simple_remote_dropped, dropped.length(), dropped.length()))
            }
            val unapplied = RemoteChangePlan.strings(record.optJSONArray("unapplied"))
            if ("split_tunnel:${RemoteChangePlan.NO_APPS}" in unapplied) out.add(context.getString(R.string.simple_remote_split_no_apps))
            if ("traffic_mode:${RemoteChangePlan.NO_APPS}" in unapplied) out.add(context.getString(R.string.simple_remote_no_apps))
        }
        return out
    }

    /**
     * `scheme://host` of each DNS address of a comma list (the local value may be one; built-in names as they are); the
     * user info, port and path are left out, the whole kept short.
     */
    @JvmStatic
    fun dnsShown(value: String): String {
        // One valid address as a whole is never split: a remote value always is one (its path may hold commas).
        if (RemoteChangeCheck.dnsValid(value.trim())) return dnsOne(value.trim()).take(160)
        val parts = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        // A comma may also sit in a URL's user info: split only when every part is an address of its own.
        val list = if (parts.size > 1 && parts.all { RemoteChangeCheck.dnsValid(it) || ipLiteral(it) }) parts else listOf(value.trim())
        return list.joinToString(", ") { dnsOne(it) }.take(160)
    }

    /** A bare IPv4 or IPv6 address (brackets allowed), by the same strict checks as a remote DNS host. */
    private fun ipLiteral(part: String): Boolean =
        RemoteChangeCheck.ipv4Valid(part) || RemoteChangeCheck.ipv6Valid(part.removePrefix("[").removeSuffix("]"))

    private fun dnsOne(value: String): String {
        val sep = value.indexOf("://")
        if (sep < 0) return value.substringAfterLast('@').take(32)
        val rest = value.substring(sep + 3)
        val authority = rest.substringBefore('/').substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        return value.substring(0, sep) + "://" + host.take(64)
    }

    private fun keyLabel(context: Context, key: String): String? = when (key) {
        "traffic_mode" -> context.getString(R.string.simple_remote_key_traffic_mode)
        "remote_dns" -> context.getString(R.string.simple_remote_key_remote_dns)
        "direct_dns" -> context.getString(R.string.simple_remote_key_direct_dns)
        "mtu" -> context.getString(R.string.simple_remote_key_mtu)
        "vpn_ipv6" -> context.getString(R.string.simple_remote_key_vpn_ipv6)
        "split_tunnel" -> context.getString(R.string.simple_remote_key_split_tunnel)
        "sub_auto_update" -> context.getString(R.string.simple_remote_key_sub_auto_update)
        else -> null
    }

    private fun value(context: Context, key: String, value: Any?): String = when (key) {
        "traffic_mode" -> when (value) {
            "auto" -> context.getString(R.string.simple_mode_auto)
            "smart" -> context.getString(R.string.simple_mode_smart)
            "whitelist" -> context.getString(R.string.simple_mode_whitelist)
            "apps" -> context.getString(R.string.simple_mode_apps)
            else -> value?.toString().orEmpty()
        }
        // Scheme and host only: the path (up to 512 characters, chosen by the operator) is never shown.
        "remote_dns", "direct_dns" -> (value as? String)?.let(::dnsShown).orEmpty()
        "vpn_ipv6" -> context.getString(if (value == true) R.string.simple_remote_on else R.string.simple_remote_off)
        "split_tunnel" -> (value as? JSONObject)?.let { split ->
            val count = split.optInt("count")
            val shown = when {
                !split.optBoolean("enabled") -> context.getString(R.string.simple_remote_split_off)
                split.optBoolean("bypass", true) -> context.resources.getQuantityString(R.plurals.simple_remote_split_bypass, count, count)
                else -> context.resources.getQuantityString(R.plurals.simple_remote_split_only, count, count)
            }
            // The same number of other apps: say the list changed (RemoteChangePlan.splitRow).
            if (split.optBoolean("replaced")) shown + " " + context.getString(R.string.simple_remote_split_replaced) else shown
        }.orEmpty()
        "sub_auto_update" -> (value as? Number)?.toInt()?.let {
            if (it > 0) context.getString(R.string.simple_remote_interval_on, it) else context.getString(R.string.simple_remote_interval_off)
        } ?: value?.toString().orEmpty()
        else -> if (value == null || value == JSONObject.NULL) "" else value.toString()
    }
}
