package com.claudefoss.coderemote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Download notifications: one with the progress of everything still arriving,
 * and one per finished file that opens it when tapped.
 *
 * Progress belongs to the process, not to one [FileSaver], because a download
 * can outlive the Activity that started it. Main thread only, except
 * [finished] and [failed].
 */
object DownloadNotifier {

    /** [total] is 0 when the size isn't known. */
    class Item(val name: String, val received: Long, val total: Long)

    const val PROGRESS_ID = 1
    private const val WAITING_ID = 2
    private const val FINISHED_ID = 3
    private const val FAILED_ID = 4
    private const val CHANNEL_PROGRESS = "download_progress"
    private const val CHANNEL_FINISHED = "download_finished"

    private val items = mutableMapOf<Any, List<Item>>()
    private var serviceRequested = false

    val isActive get() = items.isNotEmpty()

    /** Removes what a killed process left behind; nothing would ever update it. */
    fun clearStale(context: Context) {
        if (isActive) return
        manager(context).cancel(PROGRESS_ID)
        manager(context).cancel(WAITING_ID)
    }

    /** Replaces the downloads shown for [owner]; an empty list removes them. */
    fun progress(context: Context, owner: Any, list: List<Item>) {
        if (list.isEmpty()) items.remove(owner) else items[owner] = list
        if (!isActive) {
            serviceRequested = false
            DownloadService.stop()
            manager(context).cancel(PROGRESS_ID)
            return
        }
        // Once per run of downloads: Android may refuse it (app already in the
        // background, daily limit), and then the notification alone has to do.
        if (!serviceRequested) {
            serviceRequested = true
            DownloadService.start(context)
        }
        manager(context).notify(PROGRESS_ID, progressNotification(context))
    }

    fun progressNotification(context: Context): Notification {
        createChannels(context)
        val all = items.values.flatten()
        val received = all.sumOf { it.received }
        val total = if (all.any { it.total <= 0 }) 0 else all.sumOf { it.total }
        val title = if (all.size > 1) context.getString(R.string.downloading_many, all.size)
        else all.firstOrNull()?.name ?: context.getString(R.string.downloading)
        val size = Formatter.formatShortFileSize(context, received)
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(context.getColor(R.color.brand_accent))
            .setContentTitle(title)
            .setContentIntent(openApp(context))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (total > 0) {
            val percent = (received * 100 / total).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, false).setSubText("$percent%").setContentText(
                context.getString(R.string.download_amount, size, Formatter.formatShortFileSize(context, total))
            )
        } else {
            builder.setProgress(0, 0, true).setContentText(size)
        }
        return builder.build()
    }

    /** Arrived while the app was in the background, where it can't ask where to save. */
    fun waiting(context: Context, name: String) {
        manager(context).notify(
            WAITING_ID,
            message(context, name, context.getString(R.string.download_waiting))
                .setContentIntent(openApp(context)).build()
        )
    }

    fun cancelWaiting(context: Context) = manager(context).cancel(WAITING_ID)

    fun finished(context: Context, name: String, uri: Uri, mimeType: String) {
        val open = Intent(context, OpenFileActivity::class.java).setDataAndType(uri, mimeType)
        val pending = PendingIntent.getActivity(
            context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager(context).notify(
            uri.toString(), FINISHED_ID,
            message(context, name, context.getString(R.string.download_finished))
                // A group each: Android would otherwise bundle them, and
                // tapping the bundle opens the app rather than a file.
                .setGroup(uri.toString())
                .setContentIntent(pending).build()
        )
    }

    fun failed(context: Context, text: String) {
        manager(context).notify(
            FAILED_ID,
            message(context, context.getString(R.string.download_failed), text)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentIntent(openApp(context)).build()
        )
    }

    private fun message(context: Context, title: String, text: String): NotificationCompat.Builder {
        createChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_FINISHED)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setColor(context.getColor(R.color.brand_accent))
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
    }

    /**
     * The same intent the launcher uses, so the running app comes forward
     * instead of a second one starting. (getLaunchIntentForPackage also sets
     * the package, which makes it a different intent.)
     */
    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun createChannels(context: Context) = manager(context).createNotificationChannels(
        listOf(
            NotificationChannel(
                CHANNEL_PROGRESS, context.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW
            ),
            NotificationChannel(
                CHANNEL_FINISHED, context.getString(R.string.channel_finished), NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    )

    private fun manager(context: Context) =
        ContextCompat.getSystemService(context, NotificationManager::class.java)!!
}
