package com.myvideolibrary.app.data.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Live restore progress shown in-app and in the background notification. */
data class RestoreUiProgress(
    val completed: Int = 0,
    val total: Int = 0,
    val alreadyPresent: Int = 0,
    val title: String = "",
    val running: Boolean = true,
    val finishedMessage: String? = null,
    val failed: Boolean = false,
    val destinationLabel: String = "",
    val currentName: String = "",
    val currentItemNumber: Int = 0,
    val currentCompletedBytes: Long = 0,
    val currentTotalBytes: Long = 0,
    val completedBytes: Long = 0,
    val totalBytes: Long = 0
) {
    val percent: Int get() =
        if (total > 0) (completed * 100 / total).coerceIn(0, 100) else 0
    val counterText: String get() = BackupProgress(
        phase = "restore",
        completedBytes = completedBytes,
        totalBytes = totalBytes,
        message = title,
        completedItems = completed,
        totalItems = total,
        alreadyPresentItems = alreadyPresent,
        destinationLabel = destinationLabel,
        currentName = currentName,
        currentItemNumber = currentItemNumber,
        currentCompletedBytes = currentCompletedBytes,
        currentTotalBytes = currentTotalBytes
    ).counterText { com.myvideolibrary.app.util.Formatters.fileSize(it) }
}

/**
 * Foreground shell owning a restore so it keeps running, with a progress
 * counter notification, while the user leaves the app. The chosen document
 * and password live only in memory here, never in an intent or on disk.
 * A repeated restore never duplicates: BackupManager matches by media
 * fingerprint, content hash and path, and counts existing items as done.
 */
@AndroidEntryPoint
class RestoreService : Service() {

    @Inject lateinit var backupManager: BackupManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val uri = pendingUri
        if (uri == null) { stopSelf(); return START_NOT_STICKY }
        val password = pendingPassword
        pendingUri = null; pendingPassword = null
        createChannel()
        _state.value = RestoreUiProgress(title = "انتظر لحظات…")
        startForegroundCompat(notification(_state.value!!))
        scope.launch {
            try {
                val result = backupManager.restoreFull(uri, password) { p ->
                    if (p.totalItems > 0) {
                        val ui = RestoreUiProgress(
                            completed = p.completedItems, total = p.totalItems,
                            alreadyPresent = p.alreadyPresentItems, title = p.message,
                            destinationLabel = p.destinationLabel.ifBlank {
                                "مكتبة التطبيق الداخلية"
                            },
                            currentName = p.currentName,
                            currentItemNumber = p.currentItemNumber,
                            currentCompletedBytes = p.currentCompletedBytes,
                            currentTotalBytes = p.currentTotalBytes,
                            completedBytes = p.completedBytes,
                            totalBytes = p.totalBytes
                        )
                        _state.value = ui
                        notify(ui)
                    }
                }
                val done = RestoreUiProgress(
                    completed = result.insertedVideos + result.alreadyPresentVideos +
                        result.skippedMissingMedia,
                    total = result.insertedVideos + result.alreadyPresentVideos +
                        result.skippedMissingMedia,
                    alreadyPresent = result.alreadyPresentVideos,
                    running = false,
                    failed = result.insertedVideos + result.alreadyPresentVideos == 0 &&
                        result.skippedMissingMedia > 0,
                    finishedMessage = if (result.insertedVideos +
                        result.alreadyPresentVideos == 0 &&
                        result.skippedMissingMedia > 0
                    ) "لم يُستورد أي مقطع: ${result.skippedMissingMedia} ملفًا " +
                        "في تخزين الأصلية الخاص ولا تصل إليه التجريبية، ونسخة " +
                        "الأصلية بيانات وصفية بلا ملفات. خذ أرشيفًا كاملًا " +
                        "بالملفات من الأصلية أو انقل الملفات لمجلد مشترك " +
                        "(التنزيلات/الأفلام) ثم أعد الاستعادة."
                    else "تم استعادة النسخة بنجاح\nأُضيف ${result.insertedVideos} فيديو" +
                        "، ${result.insertedFolders} مجلد، ${result.insertedPlaylists} قائمة" +
                        "، موجود أصلًا ولم يتكرر ${result.alreadyPresentVideos}" +
                        if (result.skippedMissingMedia > 0)
                            "، تخطّي بلا ملف ${result.skippedMissingMedia}" else ""
                )
                _state.value = done
                notify(done)
            } catch (e: Exception) {
                val reached = _state.value
                val missing = if (reached != null && reached.total > 0)
                    (reached.total - reached.completed).coerceAtLeast(0) else 0
                val failed = RestoreUiProgress(
                    completed = reached?.completed ?: 0,
                    total = reached?.total ?: 0,
                    alreadyPresent = reached?.alreadyPresent ?: 0,
                    running = false, failed = true,
                    finishedMessage = "تعثرت الاستعادة: " +
                        arabicBackupError(e) +
                        "\nوصلت إلى ${reached?.completed ?: 0} من " +
                        "${reached?.total ?: 0}، والمتبقي/المفقود $missing." +
                        "\nالحل: أعد الاستعادة من نفس النسخة، فالموجود لن يتكرر؛ " +
                        "وإن كان السبب ملفات مفقودة فخذ أرشيفًا كاملًا بالملفات " +
                        "من الأصلية أو انقل الملفات لمجلد مشترك ثم أعد المحاولة."
                )
                _state.value = failed
                notify(failed)
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION") stopForeground(false)
                }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun notify(ui: RestoreUiProgress) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification(ui))
    }

    private fun notification(ui: RestoreUiProgress): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = open?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(
                when {
                    ui.failed -> "فشلت الاستعادة"
                    ui.running -> "جارٍ استعادة النسخة الاحتياطية"
                    else -> "اكتملت الاستعادة"
                }
            )
            .setContentText(ui.finishedMessage ?: ui.counterText)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(ui.finishedMessage ?: ui.counterText)
            )
            .setProgress(100, ui.percent, ui.running && ui.total == 0)
            .setOngoing(ui.running)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }.onFailure { startForeground(NOTIFICATION_ID, n) }
        } else startForeground(NOTIFICATION_ID, n)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "استعادة النسخ الاحتياطية",
                    NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "backup_restore"
        private const val NOTIFICATION_ID = 4712
        private var pendingUri: Uri? = null
        private var pendingPassword: String? = null
        private val _state = MutableStateFlow<RestoreUiProgress?>(null)
        val state: StateFlow<RestoreUiProgress?> = _state.asStateFlow()

        /** False when a restore is already running (never run two at once). */
        fun start(context: Context, uri: Uri, password: String?): Boolean {
            if (_state.value?.running == true) return false
            // Immediate feedback: the counter dialog/notification show
            // "انتظر لحظات…" at once, never a silent gap after the tap.
            _state.value = RestoreUiProgress(title = "انتظر لحظات…")
            pendingUri = uri; pendingPassword = password
            ContextCompat.startForegroundService(
                context, Intent(context, RestoreService::class.java)
            )
            return true
        }

        fun clearFinished() {
            if (_state.value?.running != true) _state.value = null
        }
    }
}
