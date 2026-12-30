package io.nekohasekai.sagernet.utils

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import io.nekohasekai.sagernet.ktx.launchCustomTab
import java.util.Locale

/**
 * Vendor auto-start / background managers that kill VPN apps on top of Doze. Their component names change between
 * ROM versions, so this is best effort with dontkillmyapp.com as the fallback.
 */
object OemBackground {

    private val components = mapOf(
        "xiaomi" to listOf("com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity"),
        "redmi" to listOf("com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity"),
        "poco" to listOf("com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity"),
        "huawei" to listOf("com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity"),
        "honor" to listOf("com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity"),
        "oppo" to listOf("com.coloros.safecenter/.permission.startup.StartupAppListActivity"),
        "realme" to listOf("com.coloros.safecenter/.permission.startup.StartupAppListActivity"),
        "vivo" to listOf("com.vivo.permissionmanager/.activity.BgStartUpManagerActivity"),
        "samsung" to listOf("com.samsung.android.lool/com.samsung.android.sm.battery.ui.BatteryActivity"),
        "oneplus" to listOf("com.oneplus.security/.chainlaunch.view.ChainLaunchAppListActivity"),
        "asus" to listOf("com.asus.mobilemanager/.entry.FunctionActivity"),
    )

    private val manufacturer get() = Build.MANUFACTURER.lowercase(Locale.ROOT)

    /** Crown: the vendor's autostart list, null where there is none (Samsung's screen is about the battery only). */
    fun autostartIntent(context: Context): Intent? =
        if (manufacturer == "samsung") null else intents(context).firstOrNull()

    private fun intents(context: Context): List<Intent> = components[manufacturer].orEmpty()
        .mapNotNull { ComponentName.unflattenFromString(it) }
        .map { Intent().setComponent(it) }
        .filter { it.resolveActivity(context.packageManager) != null }

    /** Opens the vendor screen when one resolves and starts, else the dontkillmyapp.com page of the vendor. */
    fun open(context: Context) {
        for (intent in intents(context)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        context.launchCustomTab("https://dontkillmyapp.com/$manufacturer")
    }
}
