package io.nekohasekai.sagernet

import android.annotation.SuppressLint
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.StrictMode
import android.os.UserManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import io.nekohasekai.sagernet.appwidget.Widgets
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.VpnAuthRuntime
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.simple.data.DataGate
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.group.RemoteRouteUpdater
import io.nekohasekai.sagernet.group.SubscriptionScheduler
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.broadcastReceiver
import io.nekohasekai.sagernet.ktx.isOss
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.scan.ScannerStartup
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.update.UpdateManager
import io.nekohasekai.sagernet.utils.*
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON
import java.io.File
import moe.matsuri.nb4a.utils.JavaUtil
import moe.matsuri.nb4a.utils.cleanWebview
import androidx.work.Configuration as WorkConfiguration

class SagerNet : Application(),
    WorkConfiguration.Provider {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        application = this
    }

    val process: String = JavaUtil.getProcessName()
    private val isMainProcess = process == BuildConfig.APPLICATION_ID
    val isBgProcess = process.endsWith(":bg")

    override fun onCreate() {
        super.onCreate()

        // Crown (touch point 14): a crash ends the process through Android's handler; the report comes later.
        CrashHandler.install(this, process)
        // Crown (touch point 26): the process state summary (versions, VPN state) a later reader of this death sees.
        io.nekohasekai.sagernet.simple.telemetry.TelemetryStability.onProcessCreate()

        // Crown (touch point 21): without the database nothing below may run, all of it reads or writes settings. The
        // UI ends up on the data error screen (CrashHandler), the services refuse to start (DataGate.refuseStart).
        if ((isMainProcess || isBgProcess) && !SagerDatabase.isAvailable()) {
            if (isBgProcess) {
                updateNotificationChannels()
                DataGate.endProcessSoon()
            }
            return
        }

        if (isMainProcess || isBgProcess) {
            SettingsMapper.installOutboundHooks()
            // Crown (touch point 25): the telemetry flag is reconciled and event files move into the queue (in the background).
            io.nekohasekai.sagernet.simple.telemetry.TelemetryQueue.onProcessStart()
            // Crown (touch point 26): the exit records of the app's processes become crash and process_death events.
            io.nekohasekai.sagernet.simple.telemetry.TelemetryStability.onProcessStart()
            if (isBgProcess) {
                // The tile, shortcuts, widgets and the boot receiver start the foreground service from here.
                updateNotificationChannels()
                // A new :bg process means no service runs: heal widgets left "Connected" by a killed one.
                Widgets.push(this)
                // Crown (touch point 14): a crash of the previous :bg is reported before the service starts again.
                io.nekohasekai.sagernet.simple.CrashReport.onBackgroundProcessStart(this)
                // Crown (touch point 12): a connection the user wants and no restart brings back is reported.
                io.nekohasekai.sagernet.simple.ServiceRestore.onBackgroundProcessStart(this)
                // The core (and its JNI library) is loaded in the :bg process only.
                CoreRuntime.setup(this)
                AutoSelectorRuntime.install()
                // Crown (touch point 39): the core's own auto-select hears Android's word on the network and on sleep.
                io.nekohasekai.sagernet.simple.autoselector.CoreNetworkSignal.install(this)
                // Warm the default-network cache so a box's interface monitor gets its interface synchronously.
                runOnDefaultDispatcher {
                    // Crown (touch point 35): inline, ahead of BaseService's listener that writes the same field.
                    DefaultNetworkListener.startInline(this@SagerNet) {
                        underlyingNetwork = it
                    }
                }
            }

            // fix multi process issue in Android 9+
            JavaUtil.handleWebviewDir(this)

            runOnDefaultDispatcher {
                PackageCache.register()
                cleanWebview()
            }
        }

        if (isMainProcess) {
            Theme.apply(this)
            Theme.applyNightTheme()
            // Theme resolves "follow battery saver" itself, so the saver's changes are followed here.
            ContextCompat.registerReceiver(
                this,
                broadcastReceiver { _, _ ->
                    if (DataStore.nightTheme == Theme.NIGHT_AUTO_BATTERY) Theme.applyNightTheme()
                },
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            AppLocale.applyStored()
            UpdateManager.onAppStart(this)
            runOnDefaultDispatcher {
                DefaultNetworkListener.startInline(this) {
                    underlyingNetwork = it
                }

                updateNotificationChannels()
            }
            // The icon pack of the removed custom icon feature; a no-op once it is gone.
            runOnDefaultDispatcher { File(filesDir, "custom_icon").deleteRecursively() }
            RemoteRouteUpdater.schedule()
            SubscriptionScheduler.schedule()
            ScannerStartup.start()
            Widgets.watchSelection(this)
        }

        if (BuildConfig.DEBUG) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNotificationChannels()
    }

    // Enqueueing (RemoteWorkManagerService) and SystemJobService live in the main process, so the reschedule after a
    // reboot, force-stop or update (ForceStopRunnable, default process only) must run there too; workers hop to :bg.
    override val workManagerConfiguration: WorkConfiguration
        get() = WorkConfiguration.Builder()
            .setDefaultProcessName(BuildConfig.APPLICATION_ID)
            .build()

    @SuppressLint("InlinedApi")
    companion object {

        lateinit var application: SagerNet

        val isTv by lazy {
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                application.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }

        val configureIntent: (Context) -> PendingIntent by lazy {
            {
                PendingIntent.getActivity(
                    it,
                    0,
                    Intent(
                        application, MainActivity::class.java
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                )
            }
        }
        val activity by lazy { application.getSystemService<ActivityManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val user by lazy { application.getSystemService<UserManager>()!! }
        val uiMode by lazy { application.getSystemService<UiModeManager>()!! }
        val power by lazy { application.getSystemService<PowerManager>()!! }

        fun getClipboardText(): String {
            return clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString() ?: ""
        }

        /** The clip travels as UTF-16 in one binder transaction, whose buffer (about 1 MB) the process shares. */
        const val MAX_CLIP_CHARS = 400_000

        /** False when the text is over [MAX_CLIP_CHARS] or the clipboard refused it. */
        fun trySetPrimaryClip(clip: String): Boolean {
            if (clip.length > MAX_CLIP_CHARS) return false
            return try {
                val data = ClipData.newPlainText(null, clip)
                // Crown (touch point 45): links and configs carry the server's credentials, so Android 13+ and the
                // keyboards that follow it do not show them (ClipDescription.EXTRA_IS_SENSITIVE).
                data.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                clipboard.setPrimaryClip(data)
                true
            } catch (e: RuntimeException) {
                Logs.w(e)
                false
            }
        }

        fun updateNotificationChannels() {
            if (Build.VERSION.SDK_INT >= 26) @RequiresApi(26) {
                notification.createNotificationChannels(
                    listOf(
                        NotificationChannel(
                            "service-vpn",
                            application.getText(R.string.service_vpn),
                            if (Build.VERSION.SDK_INT >= 28) NotificationManager.IMPORTANCE_MIN
                            else NotificationManager.IMPORTANCE_LOW
                        ),   // #1355
                        NotificationChannel(
                            "service-proxy",
                            application.getText(R.string.service_proxy),
                            NotificationManager.IMPORTANCE_LOW
                        ), NotificationChannel(
                            "service-subscription",
                            application.getText(R.string.service_subscription),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            "connection-test",
                            application.getText(R.string.connection_test),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            PlatformNotifications.CHANNEL_WARNINGS,
                            application.getText(R.string.channel_warnings),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            VpnAuthRuntime.CHANNEL,
                            application.getText(R.string.channel_vpn_sign_in),
                            NotificationManager.IMPORTANCE_HIGH
                        )
                    )
                )
            }
        }

        fun startService() = ContextCompat.startForegroundService(
            application, Intent(application, SagerConnection.serviceClass)
        )

        fun reloadService() =
            application.sendBroadcast(Intent(Action.RELOAD).setPackage(application.packageName))

        fun refreshNotification() =
            application.sendBroadcast(Intent(Action.REFRESH_NOTIFICATION).setPackage(application.packageName))

        // Crown (touch point 27): [reason] is SessionEndReason.APP.key for a stop the app makes on its own (telemetry)
        fun stopService(reason: String? = null) = application.sendBroadcast(
            Intent(Action.CLOSE).setPackage(application.packageName)
                .apply { if (reason != null) putExtra(io.nekohasekai.sagernet.simple.telemetry.SessionEndReason.EXTRA, reason) }
        )

        // Crown (touch point 35): written by the network listeners on their own threads, read on others.
        @Volatile
        var underlyingNetwork: Network? = null

        var appVersionNameForDisplay = {
            // Crown: the fork version and the Throne version it is based on
            var n = "${BuildConfig.VERSION_NAME} (Throne ${BuildConfig.UPSTREAM_VERSION_NAME})"
            if (!isOss) {
                n += " ${BuildConfig.FLAVOR}"
            }
            if (BuildConfig.DEBUG) {
                n += " DEBUG"
            }
            n
        }()
    }

}
