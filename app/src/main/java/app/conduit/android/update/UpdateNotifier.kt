package app.conduit.android.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.File

/** Notification boundary for app-update download progress and tap-to-install completion prompts. */
interface UpdateNotificationSink {
    fun showProgress(release: AppRelease, bytesDownloaded: Long, totalBytes: Long)
    fun showReadyToInstall(release: AppRelease, apkFile: File)
    fun cancel()
}

/**
 * Pure JVM helper that converts byte progress into integer notification percent (`0..100`, or
 * `-1` for indeterminate) and suppresses redundant updates within the same download.
 */
internal class UpdateDownloadProgressTracker {
    private var activeTag: String? = null
    private var lastPercent: Int? = null

    /**
     * Returns the integer percent (`0..100`, or `-1` for indeterminate) when a new notification
     * update should be posted, or `null` when nothing changed since the last update.
     */
    @Synchronized
    fun nextNotificationPercent(releaseTag: String, bytesDownloaded: Long, totalBytes: Long): Int? {
        val percent = computePercent(bytesDownloaded, totalBytes)
        if (activeTag == releaseTag && lastPercent == percent) return null
        activeTag = releaseTag
        lastPercent = percent
        return percent
    }

    @Synchronized
    fun reset() {
        activeTag = null
        lastPercent = null
    }

    companion object {
        fun computePercent(bytesDownloaded: Long, totalBytes: Long): Int {
            if (totalBytes <= 0L) return -1
            val safeDownloaded = bytesDownloaded.coerceAtLeast(0L)
            return ((safeDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }
    }
}

/**
 * Posts silent ongoing download-progress notifications and tap-to-install completion
 * notifications on a dedicated `app_updates` notification channel.
 */
class UpdateNotifier(context: Context) : UpdateNotificationSink {
    private val appContext = context.applicationContext
    private val progressTracker = UpdateDownloadProgressTracker()

    override fun showProgress(release: AppRelease, bytesDownloaded: Long, totalBytes: Long) {
        if (!canPostNotifications()) return
        val percent = progressTracker.nextNotificationPercent(release.tagName, bytesDownloaded, totalBytes) ?: return
        ensureChannel()
        val builder = NotificationCompat.Builder(appContext, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(trf("Downloading version %s…", release.versionName))
            .setContentText(tr("Conduit is downloading its update."))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setWhen(System.currentTimeMillis())
        postNotification(builder)
    }

    override fun showReadyToInstall(release: AppRelease, apkFile: File) {
        progressTracker.reset()
        if (!canPostNotifications()) return
        ensureChannel()
        val installIntent = runCatching {
            ApkInstaller.createInstallIntent(appContext, apkFile)
        }.getOrNull() ?: return
        val pending = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = tr("Tap to install the update.")
        val builder = NotificationCompat.Builder(appContext, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(trf("Version %s is ready to install", release.versionName))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setContentIntent(pending)
            .setWhen(System.currentTimeMillis())
        postNotification(builder)
    }

    override fun cancel() {
        progressTracker.reset()
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
        }
    }

    /** Creates the updates channel once; also called at startup so it exists in Android Settings early. */
    fun ensureChannel() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_UPDATES) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_UPDATES,
                    tr("App updates"),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = tr("A downloaded app update is ready to install.")
                },
            )
        }
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    private fun postNotification(builder: NotificationCompat.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, builder.build())
        }
    }

    companion object {
        const val CHANNEL_UPDATES = "app_updates"
        const val NOTIFICATION_ID = 610116
    }
}
