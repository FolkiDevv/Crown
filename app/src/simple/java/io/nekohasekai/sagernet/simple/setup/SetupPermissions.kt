package io.nekohasekai.sagernet.simple.setup

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.BatteryOptimizations
import io.nekohasekai.sagernet.utils.OemBackground

/** Which permissions this device needs and which it has. Reading never shows anything and never changes anything. */
class SetupPermissions(private val context: Context, private val store: SetupStore) {

    /** In the order of the wizard. One without a screen on this device is left out: the user could not give it. */
    fun needed(): List<SetupPermission> = SetupPermission.entries.filter { permission ->
        when (permission) {
            SetupPermission.VPN -> DataStore.serviceMode == Key.MODE_VPN
            // Android TV has no battery screens and no vendor managers; its notifications are not shown.
            SetupPermission.BACKGROUND -> !SagerNet.isTv && backgroundIntent() != null
            SetupPermission.AUTOSTART -> !SagerNet.isTv && OemBackground.autostartIntent(context) != null
            SetupPermission.INSTALL -> BuildConfig.IN_APP_UPDATER && Build.VERSION.SDK_INT >= 26 && !installsForbidden() &&
                installIntent().resolveActivity(context.packageManager) != null

            SetupPermission.NOTIFICATIONS -> Build.VERSION.SDK_INT >= 33 && !SagerNet.isTv
        }
    }

    fun granted(): Set<SetupPermission> = SetupPermission.entries.filterTo(HashSet()) { isGranted(it) }

    private fun isGranted(permission: SetupPermission): Boolean = when (permission) {
        SetupPermission.VPN -> vpnAllowed()
        SetupPermission.BACKGROUND -> BatteryOptimizations.state(context) == BatteryOptimizations.State.UNRESTRICTED
        SetupPermission.AUTOSTART -> store.autostartAnswered
        SetupPermission.INSTALL -> !BuildConfig.IN_APP_UPDATER || Build.VERSION.SDK_INT < 26 ||
            context.packageManager.canRequestPackageInstalls()

        SetupPermission.NOTIFICATIONS -> Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * The VPN consent as Android stores it. Not `VpnService.prepare`: for an app that has the consent it takes the VPN
     * over at once, and another app's VPN would go off only because this one was opened.
     */
    @SuppressLint("WrongConstant")
    private fun vpnAllowed(): Boolean = try {
        val ops = context.getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        ops?.checkOpNoThrow(OP_ACTIVATE_VPN, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (e: RuntimeException) {
        Logs.w("simple setup: the VPN consent cannot be read", e)
        false
    }

    /** The system's request while optimized, the app's page once the user restricted it by hand. */
    fun backgroundIntent(): Intent? = if (BatteryOptimizations.isBackgroundRestricted(context)) {
        BatteryOptimizations.detailsIntent(context)
    } else {
        BatteryOptimizations.requestIntent(context)
    }

    fun installIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    /** An administrator or parental control forbids installing apps: the switch cannot be turned on. */
    private fun installsForbidden(): Boolean {
        val users = context.getSystemService(UserManager::class.java) ?: return false
        return users.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) ||
            users.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS) ||
            Build.VERSION.SDK_INT >= 29 && users.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
    }

    companion object {
        /** AppOpsManager.OPSTR_ACTIVATE_VPN, hidden from the SDK. */
        private const val OP_ACTIVATE_VPN = "android:activate_vpn"

        /** Some VPN is on; another app's while this app's service is off. */
        fun vpnNetworkPresent(): Boolean {
            val connectivity = SagerNet.connectivity
            @Suppress("DEPRECATION")
            return connectivity.allNetworks.any {
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }
    }
}
