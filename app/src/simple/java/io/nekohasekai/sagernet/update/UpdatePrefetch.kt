package io.nekohasekai.sagernet.update

import android.content.Context
import android.net.NetworkCapabilities
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal object UpdatePolicy {
    fun enabled(auto: Boolean, wifi: Boolean, unwanted: Boolean) = auto && wifi && !unwanted

    fun eligible(caps: NetworkCapabilities?) = caps != null && wifi(
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    )

    fun wifi(wifi: Boolean, internet: Boolean, validated: Boolean, unmetered: Boolean, physical: Boolean) =
        wifi && internet && validated && unmetered && physical

    fun allows(offer: UpdateChecker.Offer) = BuildConfig.IN_APP_UPDATER &&
        enabled(DataStore.updateCheckAuto, DataStore.updateWifi, UpdateManager.unwanted(offer))

    // WorkManager observes the default (possibly VPN) network. Cancel even a blocked OkHttp read
    // when the physical network or a shared setting changes without a constraint event.
    suspend fun monitor(guard: () -> Unit, transfer: suspend () -> Unit) = coroutineScope {
        guard()
        val watcher = launch {
            while (true) {
                delay(500)
                guard()
            }
        }
        try {
            transfer()
        } finally {
            watcher.cancel()
        }
    }

    fun network() = SagerNet.connectivity.let { cm ->
        val active = cm.activeNetwork ?: return@let null
        val caps = cm.getNetworkCapabilities(active) ?: return@let null
        val physical = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) SagerNet.underlyingNetwork else active
        physical?.takeIf { eligible(cm.getNetworkCapabilities(it)) }
    }
}

/** Remote work never enters the permission, installer or VPN resume paths. */
class UpdatePrefetch(context: Context, params: WorkerParameters) : RemoteCoroutineWorker(context, params) {
    private class Deferred : IOException()

    override suspend fun doRemoteWork(): Result = withContext(Dispatchers.IO) {
        val key = inputData.getString("offer")
        val offer = UpdateCache.current()?.takeIf { it.key == key && UpdatePolicy.allows(it) }
            ?: return@withContext Result.success()
        fun retry() = if (runAttemptCount < 3) Result.retry() else Result.success()
        try {
            val network = UpdatePolicy.network() ?: return@withContext retry()
            fun guard() {
                if (!UpdatePolicy.allows(offer) || UpdateCache.current()?.key != key ||
                    UpdatePolicy.network() != network) throw Deferred()
            }
            UpdatePolicy.monitor(::guard) {
                UpdateCache.prepare(offer, progress = {}, guard = ::guard) {
                    UpdateNotifications.available(app, offer, ready = true)
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: UpdateVerifier.Rejected) {
            Result.success()
        } catch (e: Exception) {
            Logs.d("Update prefetch deferred: ${e.javaClass.simpleName}")
            if (UpdatePolicy.allows(offer) && UpdateCache.current()?.key == key) retry() else Result.success()
        }
    }
}
