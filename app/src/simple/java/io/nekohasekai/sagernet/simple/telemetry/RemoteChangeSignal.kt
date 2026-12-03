package io.nekohasekai.sagernet.simple.telemetry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * spec «Применение тем же путём, что локальная правка»: the open settings screens of both interfaces read the values a
 * remote change touched again. The process that applied the change (usually `:bg`) sends an app-internal broadcast
 * (only this package receives it); a screen that is started listens while it is started ([Watch]) and re-reads. The
 * broadcast carries nothing: the screens read the stored values.
 */
object RemoteChangeSignal {

    private const val ACTION = "io.nekohasekai.sagernet.simple.telemetry.REMOTE_CHANGE_APPLIED"

    @JvmStatic
    fun send(context: Context) {
        try {
            context.sendBroadcast(Intent(ACTION).setPackage(context.packageName))
        } catch (e: Exception) {
            Log.w(TelemetryQueue.TAG, "remote change signal not sent", e)
        }
    }

    /** One screen's listener: [start] when it starts, [stop] when it stops; [onChange] runs on the main thread. */
    class Watch(private val onChange: () -> Unit) {
        private var receiver: BroadcastReceiver? = null

        fun start(context: Context) {
            if (receiver != null) return
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    try {
                        onChange()
                    } catch (e: Exception) {
                        Log.w(TelemetryQueue.TAG, "remote change: a screen did not re-read", e)
                    }
                }
            }
            try {
                ContextCompat.registerReceiver(context, r, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
                receiver = r
            } catch (e: Exception) {
                Log.w(TelemetryQueue.TAG, "remote change signal not watched", e)
            }
        }

        fun stop(context: Context) {
            val r = receiver ?: return
            receiver = null
            try {
                context.unregisterReceiver(r)
            } catch (e: Exception) {
                Unit
            }
        }
    }
}
