package com.claudefoss.coderemote

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Does no work itself: running in the foreground while a download is active
 * stops Android from freezing the app, and the download with it, when the user
 * switches away. Lives only as long as [DownloadNotifier] has downloads.
 */
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        // Required after startForegroundService, even if the download is already over.
        try {
            ServiceCompat.startForeground(
                this, DownloadNotifier.PROGRESS_ID, DownloadNotifier.progressNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (e: Exception) {
            DebugLogger.log(TAG, "foreground refused: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!DownloadNotifier.isActive) end()
        return START_NOT_STICKY
    }

    /** Android 15+ limits how long this kind of service may run per day. */
    override fun onTimeout(startId: Int, fgsType: Int) = end()

    override fun onDestroy() {
        super.onDestroy()
        if (running === this) running = null
    }

    private fun end() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "ClaudeFossSave"
        private var running: DownloadService? = null

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
            } catch (e: Exception) {
                DebugLogger.log(TAG, "service refused: $e")
            }
        }

        // If it was requested but hasn't started yet, onStartCommand ends it.
        fun stop() {
            running?.end()
        }
    }
}
