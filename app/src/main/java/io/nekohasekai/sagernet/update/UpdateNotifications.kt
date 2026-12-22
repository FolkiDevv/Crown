package io.nekohasekai.sagernet.update

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R

/** The update channel: "available" (daily check), download progress, install prompt and failures. */
@SuppressLint("MissingPermission")
object UpdateNotifications {

    private const val CHANNEL = "app-update"
    private const val ID_AVAILABLE = 0x75_01
    private const val ID_PROGRESS = 0x75_02
    private const val EXTRA_VERSION_NAME = "io.nekohasekai.sagernet.update.VERSION_NAME"

    /** A launch intent extra: the update notification was tapped (the simple interface shows the update). */
    const val EXTRA_SHOW_UPDATE = "io.nekohasekai.sagernet.update.SHOW_UPDATE"

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL, context.getString(R.string.update_notification_channel), NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun builder(context: Context): NotificationCompat.Builder {
        ensureChannel(context)
        return NotificationCompat.Builder(context, CHANNEL)
            .setContentIntent(activityIntent(context))
            .setOnlyAlertOnce(true)
    }

    private fun post(context: Context, id: Int, builder: NotificationCompat.Builder) {
        runCatching { NotificationManagerCompat.from(context).notify(id, builder.build()) }
    }

    private fun activityIntent(context: Context) = PendingIntent.getActivity(
        context, 0, Intent(context, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun receiverIntent(context: Context, action: String, versionCode: Long = 0) = PendingIntent.getBroadcast(
        context, action.hashCode(),
        Intent(context, UpdateReceiver::class.java).setAction(action).putExtra(UpdateReceiver.EXTRA_VERSION_CODE, versionCode),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /**
     * The app as a launcher opens it, asked to show the update ([EXTRA_SHOW_UPDATE]): the new interface offers it in
     * its sheet. Any app can send this extra to the exported launcher activity; it only starts a check.
     */
    private fun showUpdateIntent(context: Context): PendingIntent {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?.putExtra(EXTRA_SHOW_UPDATE, true)
            ?: Intent(context, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context, 2, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun available(context: Context, offer: UpdateChecker.Offer, ready: Boolean = false) {
        val builder = builder(context)
            .setSmallIcon(R.drawable.ic_baseline_update_24)
            .setContentTitle(context.getString(R.string.update_notification_available, offer.versionName))
            .setContentText(context.getString(R.string.update_notification_available_text))
            .setContentIntent(showUpdateIntent(context))
            .setAutoCancel(true)
            // Read back by cancelInstalled once this version (or a newer one) is installed.
            .addExtras(Bundle().apply { putString(EXTRA_VERSION_NAME, offer.versionName) })
        if (ready) {
            // Non-exported activity, immutable, distinct per manifest. Never trust launcher extras to install.
            val install = PendingIntent.getActivity(
                context, 3, Intent(context, UpdateActivity::class.java)
                    .setAction(offer.key).putExtra(UpdateActivity.EXTRA_READY, offer.key)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentText(context.getString(R.string.update_notification_tap_install))
                .setContentIntent(install)
                .addAction(0, context.getString(R.string.update_action_install), install)
        }
        if (offer.versionCode > 0) {
            builder.addAction(
                0, context.getString(R.string.update_action_skip),
                receiverIntent(context, UpdateReceiver.ACTION_SKIP, offer.versionCode)
            )
        }
        post(context, ID_AVAILABLE, builder)
    }

    fun progress(context: Context, offer: UpdateChecker.Offer, done: Long, total: Long) {
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        post(
            context, ID_PROGRESS, builder(context)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(context.getString(R.string.update_downloading_x, offer.versionName))
                .setContentText(
                    context.getString(
                        R.string.update_progress,
                        Formatter.formatShortFileSize(context, done),
                        Formatter.formatShortFileSize(context, total)
                    )
                )
                .setProgress(100, percent, total <= 0)
                .setOngoing(true)
                .addAction(0, context.getString(android.R.string.cancel), receiverIntent(context, UpdateReceiver.ACTION_CANCEL))
        )
    }

    /** Shown when the system confirmation cannot be opened from the background. */
    fun installPrompt(context: Context, confirm: Intent) {
        val tap = PendingIntent.getActivity(
            context, 1, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, ID_PROGRESS, builder(context)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.update_notification_ready))
                .setContentText(context.getString(R.string.update_notification_tap_install))
                .setContentIntent(tap)
                .setAutoCancel(true)
        )
    }

    fun failed(context: Context, message: String) {
        post(
            context, ID_PROGRESS, builder(context)
                .setSmallIcon(R.drawable.ic_baseline_update_24)
                .setContentTitle(context.getString(R.string.update_failed))
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
        )
    }

    fun cancelProgress(context: Context) = NotificationManagerCompat.from(context).cancel(ID_PROGRESS)

    fun cancelAvailable(context: Context) = NotificationManagerCompat.from(context).cancel(ID_AVAILABLE)

    /**
     * Removes the "available" notification when it offers the installed version or an older one: the update was
     * installed another way, or the notification was posted by an older build (without its version).
     */
    fun cancelInstalled(context: Context) {
        val shown = runCatching { context.getSystemService(NotificationManager::class.java).activeNotifications }
            .getOrNull() ?: return
        // A killed manual transfer leaves only its resumable prefix. Keep installer prompts and failures.
        if (shown.any { it.id == ID_PROGRESS && it.isOngoing }) cancelProgress(context)
        val available = shown.firstOrNull { it.id == ID_AVAILABLE } ?: return
        val offered = available.notification.extras.getString(EXTRA_VERSION_NAME)
        if (offered == null || (Semver.compare(offered, BuildConfig.VERSION_NAME) ?: 1) <= 0) cancelAvailable(context)
    }
}
