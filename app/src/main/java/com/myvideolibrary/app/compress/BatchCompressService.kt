package com.myvideolibrary.app.compress

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Optional foreground-service shell around [BatchCompressManager] so a batch
 * keeps running with a visible progress notification while the user leaves
 * the app. The manager itself already works in the background in-process;
 * this service only adds the foreground guarantee + notification.
 *
 * Requires the manifest entries documented in INTEGRATION-media.md
 * (FOREGROUND_SERVICE + FOREGROUND_SERVICE_DATA_SYNC on Android 14+, and the
 * service declared with foregroundServiceType="dataSync"). If they are not
 * declared, do not start this service — enqueue on the manager directly.
 *
 * The queue is in-memory: if the process is killed the batch does not resume
 * (originals are untouched either way; finished copies already have records).
 */
class BatchCompressService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = BatchCompressManager.shared()
        if (manager == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL_ALL) {
            manager.cancelAll()
            return START_NOT_STICKY
        }
        if (!manager.hasActiveWork) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        startForegroundCompat(buildNotification(manager))
        observe(manager)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observe(manager: BatchCompressManager) {
        if (observing) return
        observing = true
        serviceScope.launch {
            manager.items.collectLatest { items ->
                val active = items.filter { !it.isTerminal }
                if (active.isEmpty()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    } else {
                        @Suppress("DEPRECATION") stopForeground(true)
                    }
                    stopSelf()
                } else {
                    val notificationManager =
                        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(manager))
                }
            }
        }
    }

    private fun buildNotification(manager: BatchCompressManager): Notification {
        val items = manager.items.value
        val running = items.firstOrNull {
            it.status == CompressStatus.RUNNING || it.status == CompressStatus.PROBING
        }
        val queuedCount = items.count { it.status == CompressStatus.QUEUED }
        val text = buildString {
            if (running != null) {
                append(running.title)
                append(" — ")
                append(running.progressPercent)
                append('%')
            }
            if (queuedCount > 0) {
                if (isNotEmpty()) append(" • ")
                append("في الانتظار: ")
                append(queuedCount)
            }
            if (isEmpty()) append("جارٍ الضغط…")
        }
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = openIntent?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, BatchCompressService::class.java).setAction(ACTION_CANCEL_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("ضغط الملفات")
            .setContentText(text)
            .setProgress(100, manager.overallPercent, running == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(0, "إلغاء الكل", cancelIntent)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }.onFailure { startForeground(NOTIFICATION_ID, notification) }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ضغط الملفات", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "batch_compress"
        private const val NOTIFICATION_ID = 4711
        private const val ACTION_CANCEL_ALL = "com.myvideolibrary.app.compress.CANCEL_ALL"

        /**
         * Starts the foreground shell. Call after
         * [BatchCompressManager.configure] + enqueue. Safe to call repeatedly.
         */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, BatchCompressService::class.java)
            )
        }
    }
}
