package com.myvideolibrary.app.ui.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bumptech.glide.Glide
import com.myvideolibrary.app.data.backup.BackupDiff
import com.myvideolibrary.app.data.backup.BackupManager
import com.myvideolibrary.app.data.backup.BackupPasswordRequiredException
import com.myvideolibrary.app.data.model.AppTheme
import com.myvideolibrary.app.data.repository.SettingsRepository
import com.myvideolibrary.app.security.SecurityManager
import com.myvideolibrary.app.util.StorageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class SettingsUiState(
    val theme: AppTheme = AppTheme.SYSTEM,
    val wifiOnly: Boolean = true,
    val maxConcurrent: Int = 2,
    val socialOpenInBrowser: Boolean = true,
    val appLockEnabled: Boolean = false,
    val hasPin: Boolean = false,
    val biometricEnabled: Boolean = false,
    val preventScreenshots: Boolean = true,
    val hideInRecents: Boolean = true,
    val storageUsed: Long = 0,
    /** User-chosen SAF tree URI for a copy of finished downloads; null = app storage only. */
    val saveLocation: String? = null,
    val endOfClipAction: com.myvideolibrary.app.data.model.EndOfClipAction =
        com.myvideolibrary.app.data.model.EndOfClipAction.NEXT,
    val message: String? = null,
    val backupProgress: com.myvideolibrary.app.data.backup.BackupProgress? = null,
    val exportedFile: java.io.File? = null
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val settingsRepository: SettingsRepository,
    private val securityManager: SecurityManager,
    private val themeManager: ThemeManager,
    private val storageManager: StorageManager,
    private val backupManager: BackupManager,
    private val autoBackupManager: com.myvideolibrary.app.data.backup.AutoBackupManager
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            val settings = settingsRepository.getSettings()
            val used = withContext(Dispatchers.IO) { storageManager.usedBytes() }
            _state.value = SettingsUiState(
                theme = themeManager.theme,
                wifiOnly = settings.wifiOnlyDownloads,
                maxConcurrent = settings.maxConcurrentDownloads,
                socialOpenInBrowser = settings.socialOpenInBrowser,
                appLockEnabled = securityManager.appLockEnabled,
                hasPin = securityManager.hasPin,
                biometricEnabled = securityManager.biometricEnabled,
                preventScreenshots = securityManager.preventScreenshots,
                hideInRecents = securityManager.hideInRecents,
                storageUsed = used,
                saveLocation = settings.storagePath,
                endOfClipAction = com.myvideolibrary.app.data.model.EndOfClipAction
                    .fromId(settings.endOfClipAction)
            )
        }
    }

    fun setEndOfClipAction(action: com.myvideolibrary.app.data.model.EndOfClipAction) {
        viewModelScope.launch {
            settingsRepository.update { it.copy(endOfClipAction = action.id) }
        }
        _state.value = _state.value.copy(endOfClipAction = action)
    }

    fun setSaveLocation(treeUri: String?) {
        viewModelScope.launch {
            settingsRepository.update { it.copy(storagePath = treeUri) }
            _state.value = _state.value.copy(saveLocation = treeUri)
        }
    }

    fun setTheme(theme: AppTheme) {
        themeManager.theme = theme
        viewModelScope.launch { settingsRepository.update { it.copy(theme = theme.id) } }
        _state.value = _state.value.copy(theme = theme)
    }

    fun setWifiOnly(value: Boolean) {
        viewModelScope.launch { settingsRepository.update { it.copy(wifiOnlyDownloads = value) } }
        _state.value = _state.value.copy(wifiOnly = value)
    }

    fun setSocialOpenInBrowser(value: Boolean) {
        viewModelScope.launch { settingsRepository.update { it.copy(socialOpenInBrowser = value) } }
        _state.value = _state.value.copy(socialOpenInBrowser = value)
    }

    fun setMaxConcurrent(value: Int) {
        val clamped = value.coerceIn(1, 5)
        viewModelScope.launch {
            settingsRepository.update { it.copy(maxConcurrentDownloads = clamped) }
        }
        _state.value = _state.value.copy(maxConcurrent = clamped)
    }

    // ---- Security ----

    fun setPin(pin: String) {
        securityManager.setPin(pin)
        securityManager.appLockEnabled = true
        refresh()
    }

    fun disableLock() {
        securityManager.clearPin()
        refresh()
    }

    fun setBiometric(enabled: Boolean) {
        securityManager.biometricEnabled = enabled
        _state.value = _state.value.copy(biometricEnabled = enabled)
    }

    fun setPreventScreenshots(enabled: Boolean) {
        securityManager.preventScreenshots = enabled
        _state.value = _state.value.copy(preventScreenshots = enabled)
    }

    fun setHideInRecents(enabled: Boolean) {
        securityManager.hideInRecents = enabled
        _state.value = _state.value.copy(hideInRecents = enabled)
    }

    // ---- Maintenance ----

    fun clearCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Glide.get(context).clearDiskCache() }
            Glide.get(context).clearMemory()
            postMessage(context.getString(com.myvideolibrary.app.R.string.cache_cleared))
        }
    }

    /**
     * Manual backup, no password. Saved inside the app AND copied to the external
     * backup folder when one is set (so it survives uninstalling); without a
     * folder the share sheet opens so the user can keep it somewhere safe.
     */
    fun export() {
        viewModelScope.launch {
            try {
                _state.value = _state.value.copy(
                    backupProgress = com.myvideolibrary.app.data.backup
                        .BackupProgress("export", 0, 0, "انتظر لحظات…")
                )
                val file = backupManager.export { progress ->
                    _state.value = _state.value.copy(backupProgress = progress)
                }
                val copied = withContext(Dispatchers.IO) { autoBackupManager.copyToFolder(file) }
                _state.value = _state.value.copy(
                    backupProgress = null,
                    message = context.getString(
                        if (copied) com.myvideolibrary.app.R.string.backup_saved_to_folder
                        else com.myvideolibrary.app.R.string.backup_exported,
                        file.name
                    ),
                    exportedFile = if (copied) null else file
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(backupProgress = null)
                postMessage(
                    "فشل النسخ الاحتياطي: " +
                        com.myvideolibrary.app.data.backup.arabicBackupError(e)
                )
            }
        }
    }

    /**
     * Inspects a chosen backup before any restore. A plain (passwordless)
     * backup goes straight to [onReady] with its diff; the password is
     * requested via [onPasswordRequired] only when the file is actually
     * encrypted. Nothing is touched during inspection.
     */
    fun inspectRestore(
        uri: Uri,
        password: String?,
        onReady: (BackupDiff) -> Unit,
        onPasswordRequired: () -> Unit,
        onError: () -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val inspection = backupManager.inspect(uri, password)
                onReady(backupManager.diff(inspection))
            } catch (e: BackupPasswordRequiredException) {
                onPasswordRequired()
            } catch (e: Exception) {
                onError()
                postMessage(
                    "تعثر فحص النسخة: " +
                        com.myvideolibrary.app.data.backup.arabicBackupError(e)
                )
            }
        }
    }

    /** Runs in a foreground service: counter in-app + notification in background. */
    fun restore(uri: Uri, password: String?) {
        if (!com.myvideolibrary.app.data.backup.RestoreService.start(context, uri, password)) {
            postMessage("الاستعادة شغالة أصلًا")
        }
    }

    fun consumeMessage() { _state.value = _state.value.copy(message = null) }

    fun consumeExportedFile() { _state.value = _state.value.copy(exportedFile = null) }

    private fun postMessage(text: String) {
        _state.value = _state.value.copy(message = text)
    }
}
