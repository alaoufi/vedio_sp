package com.myvideolibrary.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Downloads the newest APK and hands it to the system installer, so an update
 * installs in-app instead of bouncing the user to a browser. Because every build
 * is signed with the same committed debug key, the update installs over the
 * current app in place — user data is preserved.
 */
object ApkUpdateInstaller {

    /** Subfolder under cacheDir where the downloaded APK is staged. */
    private const val DIR = "updates"
    private const val FILE = "update.apk"

    /**
     * Streams [url] to a cache file, reporting progress 0..100 (or -1 when the
     * total size is unknown). Returns the downloaded file, or null on failure.
     */
    suspend fun download(
        context: Context,
        client: OkHttpClient,
        url: String,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, DIR).apply { mkdirs() }
            val out = File(dir, FILE)
            if (out.exists()) out.delete()

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "VideoLibrary")
                .build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body ?: return@withContext null
                val total = body.contentLength()
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read: Int
                        var downloaded = 0L
                        var lastPct = -1
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt()
                                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                            } else {
                                onProgress(-1)
                            }
                        }
                        output.flush()
                        // A connection that drops mid-way ends the stream without an
                        // exception: never hand a truncated APK to the installer.
                        if (total > 0 && downloaded != total) {
                            out.delete()
                            return@withContext null
                        }
                    }
                }
            }
            out
        }.getOrNull()
    }

    /** Why a downloaded file can't be installed, or null when it's a valid update. */
    sealed interface Verdict {
        data object Ok : Verdict
        data object Unreadable : Verdict
        data object WrongApp : Verdict
        data class NotNewer(val apkVersion: Long) : Verdict
    }

    /**
     * Checks the APK before installing: it must parse, be THIS app (same package)
     * and be a newer build. An older/same build would make the system installer
     * refuse or just offer "Open" — which looked like "it opens without installing".
     */
    fun verify(context: Context, apk: File, currentVersion: Long): Verdict {
        if (!apk.exists() || apk.length() == 0L) return Verdict.Unreadable
        val info = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull() ?: return Verdict.Unreadable
        if (info.packageName != context.packageName) return Verdict.WrongApp
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
        return if (v > currentVersion) Verdict.Ok else Verdict.NotNewer(v)
    }

    /** Android O+ gates APK installs behind a per-app "unknown sources" permission. */
    fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    /** Opens the system screen to grant this app permission to install packages. */
    fun openUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /**
     * Installs [apk] through the official [android.content.pm.PackageInstaller]
     * session API (the old ACTION_VIEW route is deprecated and on many devices just
     * flashes and returns without installing). The system then shows its own
     * "Update this app?" confirmation; the outcome — success or the exact failure
     * reason — comes back to [InstallResultReceiver]. Data is kept: same package,
     * same signing key, newer version = in-place update.
     */
    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = android.content.pm.PackageInstaller.SessionParams(
            android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("update.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                session.fsync(out)
            }
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) android.app.PendingIntent.FLAG_MUTABLE else 0)
            val callback = android.app.PendingIntent.getBroadcast(
                context, sessionId,
                Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName),
                flags
            )
            session.commit(callback.intentSender)
        }
    }

    // ---- Last install outcome, so the app can explain a failure on return ----

    private const val PREFS = "apk_update"
    private const val KEY_ERROR = "last_error"

    fun recordError(context: Context, message: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ERROR, message ?: "unknown").apply()
    }

    /** Returns and clears the last installer failure message, if any. */
    fun takeError(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_ERROR, null)?.also { prefs.edit().remove(KEY_ERROR).apply() }
    }
}

/**
 * Receives the PackageInstaller session result: launches the system confirmation
 * when user action is needed, and records the exact reason when it fails.
 */
class InstallResultReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            android.content.pm.PackageInstaller.EXTRA_STATUS,
            android.content.pm.PackageInstaller.STATUS_FAILURE
        )
        when (status) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { confirm?.let { context.startActivity(it) } }
                    .onFailure { ApkUpdateInstaller.recordError(context, it.message) }
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> Unit // the app restarts updated
            else -> ApkUpdateInstaller.recordError(
                context,
                intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?: "status $status"
            )
        }
    }
}
