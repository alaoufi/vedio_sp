package com.myvideolibrary.app.ui.settings

import kotlinx.coroutines.withContext
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.myvideolibrary.app.R
import com.myvideolibrary.app.data.model.AppTheme
import com.myvideolibrary.app.databinding.ActivitySettingsBinding
import com.myvideolibrary.app.util.Formatters
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val viewModel: SettingsViewModel by viewModels()

    @javax.inject.Inject lateinit var okHttpClient: okhttp3.OkHttpClient
    @javax.inject.Inject lateinit var autoBackupManager: com.myvideolibrary.app.data.backup.AutoBackupManager
    @javax.inject.Inject lateinit var recoveryManager: com.myvideolibrary.app.data.repository.RecoveryManager
    @javax.inject.Inject lateinit var backupManager: com.myvideolibrary.app.data.backup.BackupManager


    /**
     * Full backups reuse one folder chosen once. Its SAF permission is taken
     * persistably and the URI is committed synchronously, so later backups
     * write there directly instead of asking for a directory every time.
     */
    private val manualBackupFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        if (!persistTreePermission(uri)) {
            showBackupFolderPermissionLost()
            return@registerForActivityResult
        }
        getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE).edit()
            .putString(KEY_MANUAL_BACKUP_TREE, uri.toString())
            .commit()
        runFullBackupToFolder(uri)
    }

    private fun persistTreePermission(uri: Uri): Boolean {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
        return contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }

    private fun folderAccess(uri: Uri?): com.myvideolibrary.app.data.backup.BackupFolderAccess? {
        uri ?: return null
        val persisted = contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        val dir = runCatching {
            androidx.documentfile.provider.DocumentFile.fromTreeUri(this, uri)
        }.getOrNull()
        return com.myvideolibrary.app.data.backup.BackupFolderAccess(
            uri = uri.toString(),
            persistedReadWrite = persisted,
            exists = dir?.exists() == true && dir.isDirectory,
            canWrite = dir?.canWrite() == true
        )
    }

    private fun manualBackupFolderDecision():
        com.myvideolibrary.app.data.backup.BackupFolderDecision {
        val saved = getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE)
            .getString(KEY_MANUAL_BACKUP_TREE, null)?.let(Uri::parse)
        // Reuse the automatic-backup folder when no manual folder was chosen:
        // the user already granted it persistably and must not be asked again.
        return com.myvideolibrary.app.data.backup.BackupFolderPolicy.resolve(
            listOf(folderAccess(saved), folderAccess(autoBackupManager.folderUri))
        )
    }

    private fun showBackupFolderPermissionLost() {
        AlertDialog.Builder(this)
            .setTitle(R.string.backup)
            .setMessage(R.string.backup_folder_permission_lost)
            .setPositiveButton(R.string.backup_folder_choose_again) { _, _ ->
                runCatching { manualBackupFolderPicker.launch(null) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Quick (data + settings) or full (also the video files) backup. */
    private fun showBackupChoice() {
        val decision = manualBackupFolderDecision()
        val fullLabel = when (decision) {
            is com.myvideolibrary.app.data.backup.BackupFolderDecision.Use ->
                getString(
                    R.string.backup_full_saved_folder,
                    runCatching { folderLabel(Uri.parse(decision.uri)) }
                        .getOrDefault(decision.uri)
                )
            else -> getString(R.string.backup_full)
        }
        val options = mutableListOf(getString(R.string.backup_quick), fullLabel)
        // Changing the directory is an explicit action only; it is never
        // requested as part of an ordinary backup.
        if (decision !is com.myvideolibrary.app.data.backup.BackupFolderDecision.ChooseFirst) {
            options += getString(R.string.backup_change_folder)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.backup)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> viewModel.export()
                    1 -> when (decision) {
                        is com.myvideolibrary.app.data.backup.BackupFolderDecision.Use ->
                            runFullBackupToFolder(Uri.parse(decision.uri))
                        is com.myvideolibrary.app.data.backup.BackupFolderDecision.ChooseFirst ->
                            runCatching { manualBackupFolderPicker.launch(null) }
                        is com.myvideolibrary.app.data.backup.BackupFolderDecision.PermissionLost ->
                            showBackupFolderPermissionLost()
                    }
                    2 -> runCatching { manualBackupFolderPicker.launch(null) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runFullBackupToFolder(treeUri: Uri) {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val text = android.widget.TextView(this).apply {
            textSize = 16f; text = "انتظر لحظات…"
        }
        val bar = android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply { max = 100; isIndeterminate = true }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(text); addView(bar)
        }
        val progress = AlertDialog.Builder(this)
            .setTitle(R.string.backup)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("في الخلفية") { _, _ -> }
            .show()
        lifecycleScope.launch {
            val result = runCatching {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = androidx.documentfile.provider.DocumentFile
                        .fromTreeUri(this@SettingsActivity, treeUri)
                        ?: error("مجلد النسخ غير متاح")
                    if (!dir.exists() || !dir.canWrite()) {
                        error("فُقدت صلاحية مجلد النسخ")
                    }
                    val stamp = java.text.SimpleDateFormat(
                        "yyyy-MM-dd_HHmmss", java.util.Locale.US
                    ).format(java.util.Date())
                    var name = "mvl_manual_$stamp.mvlbak"
                    if (dir.findFile(name) != null) {
                        name = "mvl_manual_${stamp}_${System.currentTimeMillis() % 1000}.mvlbak"
                    }
                    val file = dir.createFile("application/octet-stream", name)
                        ?: error("تعذر إنشاء ملف النسخة في المجلد المحفوظ")
                    try {
                        contentResolver.openOutputStream(file.uri, "w")?.use { out ->
                            backupManager.writeFullArchive(out) { p ->
                                runOnUiThread {
                                    bar.isIndeterminate = p.totalItems == 0
                                    bar.progress = p.percent
                                    text.text = backupCounterText(p)
                                }
                            }
                        } ?: error("تعذر فتح ملف النسخة للكتابة")
                    } catch (e: Exception) {
                        runCatching { file.delete() }
                        throw e
                    }
                }
            }
            progress.dismiss()
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle(R.string.backup)
                .setMessage(result.fold(
                    { s -> getString(R.string.backup_full_done, s.archivedVideos, s.videos, s.missingVideos,
                        com.myvideolibrary.app.util.Formatters.fileSize(s.mediaBytes)) },
                    { e ->
                        "فشل النسخ الاحتياطي: " +
                            com.myvideolibrary.app.data.backup.arabicBackupError(e)
                    }
                ))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun backupCounterText(
        p: com.myvideolibrary.app.data.backup.BackupProgress
    ): String {
        val size = { bytes: Long ->
            com.myvideolibrary.app.util.Formatters.fileSize(bytes)
        }
        return when {
            p.totalItems > 0 && p.totalBytes > 0 ->
                "${p.completedItems} من ${p.totalItems} مقطعًا (${p.percent}%)" +
                    "\n${size(p.completedBytes)} من ${size(p.totalBytes)}" +
                    if (p.message.isNotBlank()) "\n${p.message}" else ""
            p.totalItems > 0 ->
                "${p.completedItems} من ${p.totalItems} (${p.percent}%)" +
                    if (p.message.isNotBlank()) "\n${p.message}" else ""
            else -> "انتظر لحظات…"
        }
    }

    private val restorePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { inspectRestore(it, null) } }

    /** Picks the folder to scan when recovering clips (e.g. the user's vedio_sp folder). */
    private val recoveryFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            runRecovery(uri.toString())
        }
    }
    /** Picks the external folder that automatic backups are written to. */
    private val backupFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            if (persistTreePermission(uri)) promptEnableAutoBackup(uri)
            else showBackupFolderPermissionLost()
        }
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            // Persist access across reboots so downloads can be copied there later.
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.setSaveLocation(uri.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.versionValue.text = com.myvideolibrary.app.BuildConfig.VERSION_NAME

        bindActions()
        observe()

        // Deep link from the home-screen backup reminder: open straight into the
        // auto-backup setup so enabling it is a single tap away.
        if (intent?.getBooleanExtra(EXTRA_OPEN_AUTO_BACKUP, false) == true) {
            binding.root.post { showAutoBackupDialog() }
        }
    }

    private fun bindActions() {
        setupSection(binding.headerAppearance, binding.bodyAppearance, binding.chevAppearance)
        setupSection(binding.headerDownloads, binding.bodyDownloads, binding.chevDownloads)
        setupSection(binding.headerSecurity, binding.bodySecurity, binding.chevSecurity)
        setupSection(binding.headerStorage, binding.bodyStorage, binding.chevStorage)
        setupSection(binding.headerAbout, binding.bodyAbout, binding.chevAbout)

        binding.themeRow.setOnClickListener { showThemeDialog() }
        binding.languageRow.setOnClickListener { showLanguageDialog() }
        binding.endActionRow.setOnClickListener { showEndActionDialog() }
        binding.volumeBoostRow.setOnClickListener { showVolumeBoostDialog() }
        renderVolumeBoost()
        binding.languageValue.text = currentLanguageLabel()
        binding.guideRow.setOnClickListener {
            startActivity(android.content.Intent(this, com.myvideolibrary.app.ui.help.HelpActivity::class.java))
        }
        binding.checkUpdateRow.setOnClickListener { checkForUpdates() }
        binding.crashLogRow.setOnClickListener { showCrashLog() }
        binding.wifiOnlySwitch.setOnClickListener {
            viewModel.setWifiOnly(binding.wifiOnlySwitch.isChecked)
        }
        binding.socialBrowserSwitch.setOnClickListener {
            viewModel.setSocialOpenInBrowser(binding.socialBrowserSwitch.isChecked)
        }
        binding.maxConcurrentRow.setOnClickListener { showMaxConcurrentDialog() }
        binding.audioBoostRow.setOnClickListener { showAudioBoostDialog() }
        renderAudioBoost()

        binding.appLockSwitch.setOnClickListener {
            if (binding.appLockSwitch.isChecked) showSetPinDialog() else viewModel.disableLock()
        }
        binding.changePinRow.setOnClickListener { showSetPinDialog() }
        binding.biometricSwitch.setOnClickListener {
            viewModel.setBiometric(binding.biometricSwitch.isChecked)
        }
        binding.screenshotsSwitch.setOnClickListener {
            viewModel.setPreventScreenshots(binding.screenshotsSwitch.isChecked)
        }
        binding.recentsSwitch.setOnClickListener {
            viewModel.setHideInRecents(binding.recentsSwitch.isChecked)
        }

        binding.saveLocationRow.setOnClickListener { showSaveLocationDialog() }
        binding.clearCacheRow.setOnClickListener { viewModel.clearCache() }
        binding.backupRow.setOnClickListener { showBackupChoice() }
        binding.restoreRow.setOnClickListener { restorePicker.launch(arrayOf("*/*")) }
        binding.autoBackupRow.setOnClickListener { showAutoBackupDialog() }
        binding.recoverRow.setOnClickListener { confirmRecoverFromStorage() }
        renderAutoBackup()
    }

    /** Rebuilds the library from media files still on disk (e.g. after a DB reset). */
    private fun confirmRecoverFromStorage() {
        AlertDialog.Builder(this)
            .setTitle(R.string.recover_storage)
            .setMessage(R.string.recover_storage_confirm)
            .setPositiveButton(R.string.recover_storage_pick_folder) { _, _ ->
                runCatching { recoveryFolderPicker.launch(null) }
                    .onFailure { runRecovery(null) }
            }
            .setNeutralButton(R.string.recover_storage_app_only) { _, _ -> runRecovery(null) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runRecovery(folderUri: String?) {
        Toast.makeText(this, R.string.recover_storage_running, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = runCatching { recoveryManager.recoverFromStorage(folderUri) }.getOrNull()
            val msg = if (result == null) {
                getString(R.string.recover_storage_failed)
            } else {
                getString(
                    R.string.recover_storage_summary,
                    result.recovered, result.relinked, result.stillMissing, result.filesScanned,
                    result.alreadyPresent, result.libraryCount
                )
            }
            // Show the result as a Toast, not a dialog: the scan can outlast the
            // screen being foregrounded, and adding a dialog window to a stopped
            // activity throws BadTokenException.
            Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    // ---- Global default volume boost + effect ----

    private fun renderVolumeBoost() {
        val boost = com.myvideolibrary.app.util.AudioPrefs.boost(this)
        val effect = com.myvideolibrary.app.util.AudioPrefs.effect(this)
        val effectLabel = getString(effectLabelRes(effect))
        binding.volumeBoostValue.text = if (boost == 100 &&
            effect == com.myvideolibrary.app.util.PlayerAudioEffects.Preset.NONE) {
            getString(R.string.volume_boost_off)
        } else {
            getString(R.string.volume_boost_summary, boost, effectLabel)
        }
    }

    private fun effectLabelRes(preset: com.myvideolibrary.app.util.PlayerAudioEffects.Preset): Int =
        when (preset) {
            com.myvideolibrary.app.util.PlayerAudioEffects.Preset.NONE -> R.string.effect_none
            com.myvideolibrary.app.util.PlayerAudioEffects.Preset.BASS -> R.string.effect_bass
            com.myvideolibrary.app.util.PlayerAudioEffects.Preset.SURROUND -> R.string.effect_surround
            com.myvideolibrary.app.util.PlayerAudioEffects.Preset.HALL -> R.string.effect_hall
            com.myvideolibrary.app.util.PlayerAudioEffects.Preset.CONCERT -> R.string.effect_concert
        }

    /** A slider + effect picker that saves the GLOBAL default applied to every clip. */
    private fun showVolumeBoostDialog() {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        var boost = com.myvideolibrary.app.util.AudioPrefs.boost(this)
        var effect = com.myvideolibrary.app.util.AudioPrefs.effect(this)

        val valueLabel = android.widget.TextView(this).apply {
            text = getString(R.string.volume_boost_value, boost)
            textSize = 16f
        }
        container.addView(valueLabel)

        val boostRange = com.myvideolibrary.app.util.AudioPrefs.MAX_BOOST - 100
        val slider = android.widget.SeekBar(this).apply {
            max = boostRange
            progress = (boost - 100).coerceIn(0, boostRange)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, value: Int, fromUser: Boolean) {
                    boost = 100 + (value / 10) * 10
                    valueLabel.text = getString(R.string.volume_boost_value, boost)
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            })
        }
        container.addView(slider)

        container.addView(android.widget.TextView(this).apply {
            text = getString(R.string.audio_effects)
            setPadding(0, pad / 2, 0, 0)
            textSize = 16f
        })

        val presets = com.myvideolibrary.app.util.PlayerAudioEffects.Preset.entries
        val group = android.widget.RadioGroup(this)
        presets.forEachIndexed { index, preset ->
            group.addView(
                com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
                    id = index
                    text = getString(effectLabelRes(preset))
                    isChecked = preset == effect
                }
            )
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            presets.getOrNull(checkedId)?.let { effect = it }
        }
        container.addView(group)

        AlertDialog.Builder(this)
            .setTitle(R.string.volume_boost)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                com.myvideolibrary.app.util.AudioPrefs.setBoost(this, boost)
                com.myvideolibrary.app.util.AudioPrefs.setEffect(this, effect)
                renderVolumeBoost()
                Toast.makeText(this, R.string.volume_boost_saved, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.reset) { _, _ ->
                com.myvideolibrary.app.util.AudioPrefs.setBoost(this, 100)
                com.myvideolibrary.app.util.AudioPrefs.setEffect(
                    this, com.myvideolibrary.app.util.PlayerAudioEffects.Preset.NONE
                )
                renderVolumeBoost()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- Automatic external backup ----

    /** Updates the auto-backup row's subtitle with its current state. */
    private fun renderAutoBackup() {
        binding.autoBackupValue.text = if (!autoBackupManager.isEnabled) {
            getString(R.string.auto_backup_off)
        } else {
            val folder = autoBackupManager.folderUri
                ?.let { runCatching { folderLabel(it) }.getOrNull() } ?: "—"
            val last = autoBackupManager.lastBackupAt
                .takeIf { it > 0 }?.let { Formatters.dateTime(it) }
                ?: getString(R.string.auto_backup_never)
            val sb = StringBuilder(getString(R.string.auto_backup_on_format, folder, last))
            autoBackupManager.lastResult?.takeIf { it != com.myvideolibrary.app.data.backup.AutoBackupManager.RESULT_OK }
                ?.let {
                    sb.append("\n").append(
                        getString(
                            R.string.auto_backup_last_error,
                            com.myvideolibrary.app.data.backup
                                .arabicBackupErrorText(it)
                        )
                    )
                }
            val total = autoBackupManager.mediaTotal
            if (total >= 0) sb.append("\n").append(getString(R.string.auto_backup_media_status, autoBackupManager.mediaSafe, total))
            sb.toString()
        }
    }

    private fun showAutoBackupDialog() {
        if (!autoBackupManager.isEnabled) {
            AlertDialog.Builder(this)
                .setTitle(R.string.auto_backup)
                .setMessage(R.string.auto_backup_intro)
                .setPositiveButton(R.string.auto_backup_choose_folder) { _, _ ->
                    runCatching { backupFolderPicker.launch(null) }
                        .onFailure { Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show() }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val actions = arrayOf(
            getString(R.string.auto_backup_now),
            getString(R.string.auto_backup_change_folder),
            getString(R.string.auto_backup_disable)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.auto_backup)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> runBackupNow()
                    1 -> runCatching { backupFolderPicker.launch(null) }
                    2 -> {
                        autoBackupManager.disable()
                        renderAutoBackup()
                        Toast.makeText(this, R.string.auto_backup_disabled, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    /** After a folder is chosen, turn on automatic backups (no password needed). */
    private fun promptEnableAutoBackup(treeUri: Uri) {
        autoBackupManager.enable(treeUri)
        renderAutoBackup()
        lifecycleScope.launch {
            // Choosing the folder again after a reinstall: bring the library back from it
            // (data + the copies of the clips) instead of backing up an empty library.
            if (backupManager.isLibraryEmpty()) {
                val restored = autoBackupManager.autoRestoreIfEmpty()
                renderAutoBackup()
                if (restored) {
                    androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                        .setMessage(R.string.auto_restore_done)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } else runBackupNow()
        }
    }

    private fun runBackupNow() {
        if (!autoBackupManager.startBackupNow()) {
            Toast.makeText(
                this, "النسخ الاحتياطي شغال أصلًا", Toast.LENGTH_SHORT
            ).show()
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val text = android.widget.TextView(this).apply {
            textSize = 16f; text = "انتظر لحظات…"
        }
        val bar = android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply { max = 100; isIndeterminate = true }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(text); addView(bar)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.auto_backup)
            .setView(box)
            .setCancelable(false)
            // Dismissing is safe: the manager scope keeps copying.
            .setNegativeButton("في الخلفية") { _, _ -> }
            .show()
        val collectJob = lifecycleScope.launch {
            autoBackupManager.backupProgress.collectLatest { p ->
                if (p != null) {
                    bar.isIndeterminate = p.totalItems == 0
                    bar.progress = p.percent
                    text.text = backupCounterText(p)
                }
                if (!autoBackupManager.isBackupRunning && p == null) {
                    dialog.dismiss()
                    renderAutoBackup()
                    val ok = autoBackupManager.lastResult ==
                        com.myvideolibrary.app.data.backup
                            .AutoBackupManager.RESULT_OK
                    val msg = if (ok) getString(R.string.auto_backup_done)
                    else getString(
                        R.string.auto_backup_failed,
                        com.myvideolibrary.app.data.backup
                            .arabicBackupErrorText(autoBackupManager.lastResult)
                    )
                    Toast.makeText(
                        this@SettingsActivity, msg, Toast.LENGTH_LONG
                    ).show()
                    throw kotlinx.coroutines.CancellationException()
                }
            }
        }
        collectJob.invokeOnCompletion { }
        lifecycleScope.launch {
            while (autoBackupManager.isMirroring) {
                kotlinx.coroutines.delay(2000); renderAutoBackup()
            }
            renderAutoBackup()
        }
    }

    private var restoreDialog: AlertDialog? = null
    private var restoreBar: android.widget.ProgressBar? = null
    private var restoreText: android.widget.TextView? = null

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collectLatest { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.myvideolibrary.app.data.backup.RestoreService.state
                    .collectLatest { showRestoreProgress(it) }
            }
        }
    }

    /** Counter dialog: done of total + percent; background keeps the notification. */
    private fun showRestoreProgress(
        ui: com.myvideolibrary.app.data.backup.RestoreUiProgress?
    ) {
        if (ui == null) { restoreDialog?.dismiss(); restoreDialog = null; return }
        if (restoreDialog == null) {
            val pad = (24 * resources.displayMetrics.density).toInt()
            restoreText = android.widget.TextView(this).apply { textSize = 16f }
            restoreBar = android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal
            ).apply { max = 100 }
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(restoreText)
                addView(restoreBar)
            }
            restoreDialog = AlertDialog.Builder(this)
                .setTitle(R.string.restore_title)
                .setView(box)
                .setCancelable(false)
                // Leaving is safe: the foreground service + notification continue.
                .setNegativeButton("في الخلفية") { _, _ ->
                    restoreDialog?.dismiss(); restoreDialog = null
                }
                .setPositiveButton("إغلاق", null)
                .create()
            restoreDialog?.show()
        }
        restoreBar?.progress = ui.percent
        restoreBar?.isIndeterminate = ui.running && ui.total == 0
        restoreText?.text = ui.finishedMessage ?: ui.counterText
        restoreDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isEnabled = !ui.running
            setOnClickListener {
                restoreDialog?.dismiss(); restoreDialog = null
                com.myvideolibrary.app.data.backup.RestoreService.clearFinished()
                viewModel.refresh()
            }
        }
        restoreDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = ui.running
    }

    private var manualBackupDialog: AlertDialog? = null
    private var manualBackupBar: android.widget.ProgressBar? = null
    private var manualBackupText: android.widget.TextView? = null

    private fun showManualBackupProgress(
        p: com.myvideolibrary.app.data.backup.BackupProgress?
    ) {
        if (p == null) {
            manualBackupDialog?.dismiss(); manualBackupDialog = null; return
        }
        if (manualBackupDialog == null) {
            val pad = (24 * resources.displayMetrics.density).toInt()
            manualBackupText = android.widget.TextView(this).apply { textSize = 16f }
            manualBackupBar = android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal
            ).apply { max = 100 }
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(manualBackupText); addView(manualBackupBar)
            }
            manualBackupDialog = AlertDialog.Builder(this)
                .setTitle(R.string.backup)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("في الخلفية") { _, _ ->
                    manualBackupDialog?.dismiss(); manualBackupDialog = null
                }
                .create()
            manualBackupDialog?.show()
        }
        manualBackupBar?.progress = p.percent
        manualBackupBar?.isIndeterminate = p.totalItems == 0
        manualBackupText?.text = backupCounterText(p)
    }

    private fun render(state: SettingsUiState) {
        showManualBackupProgress(state.backupProgress)
        binding.themeValue.text = when (state.theme) {
            AppTheme.SYSTEM -> getString(R.string.theme_system)
            AppTheme.LIGHT -> getString(R.string.theme_light)
            AppTheme.DARK -> getString(R.string.theme_dark)
        }
        binding.wifiOnlySwitch.isChecked = state.wifiOnly
        binding.socialBrowserSwitch.isChecked = state.socialOpenInBrowser
        binding.maxConcurrentValue.text = state.maxConcurrent.toString()
        binding.endActionValue.text = getString(endActionLabel(state.endOfClipAction))
        binding.appLockSwitch.isChecked = state.appLockEnabled && state.hasPin
        binding.changePinRow.isEnabled = state.hasPin
        binding.biometricSwitch.isChecked = state.biometricEnabled
        binding.screenshotsSwitch.isChecked = state.preventScreenshots
        binding.recentsSwitch.isChecked = state.hideInRecents
        binding.storageValue.text = Formatters.fileSize(state.storageUsed)
        binding.saveLocationValue.text = state.saveLocation
            ?.let { runCatching { folderLabel(Uri.parse(it)) }.getOrNull() }
            ?: getString(R.string.save_location_default)

        state.message?.let {
            Toast.makeText(this, it, Toast.LENGTH_LONG).show()
            viewModel.consumeMessage()
        }

        state.exportedFile?.let { file ->
            shareBackup(file)
            viewModel.consumeExportedFile()
        }
    }

    /** Lets the user save/send the encrypted backup outside app-private storage. */
    private fun shareBackup(file: java.io.File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(android.content.Intent.createChooser(share, getString(R.string.backup)))
    }

    // ---- Dialogs ----

    private fun showSaveLocationDialog() {
        val hasCustom = viewModel.state.value.saveLocation != null
        val options = if (hasCustom) {
            arrayOf(getString(R.string.choose_folder), getString(R.string.save_location_default))
        } else {
            arrayOf(getString(R.string.choose_folder))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.save_location)
            .setItems(options) { _, which ->
                if (which == 0) runCatching { folderPicker.launch(null) }
                    .onFailure { Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show() }
                else viewModel.setSaveLocation(null)
            }
            .show()
    }

    /** Human-readable name of the chosen SAF tree, falling back to the last path segment. */
    private fun folderLabel(uri: Uri): String {
        val doc = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, uri)
        return doc?.name ?: uri.lastPathSegment ?: uri.toString()
    }

    /** Shows the last recorded crash (if any), with options to share or clear it. */
    private fun showCrashLog() {
        val log = com.myvideolibrary.app.util.CrashLogger.lastCrash(this)
        if (log == null) {
            Toast.makeText(this, R.string.no_crash_log, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.crash_log)
            .setMessage(log.take(4000))
            .setPositiveButton(R.string.action_share) { _, _ ->
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "Crash log")
                    putExtra(android.content.Intent.EXTRA_TEXT, log)
                }
                startActivity(android.content.Intent.createChooser(send, getString(R.string.action_share)))
            }
            .setNeutralButton(R.string.clear) { _, _ ->
                com.myvideolibrary.app.util.CrashLogger.clear(this)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Makes a settings section collapsible: tap the coloured header to toggle. */
    private fun setupSection(
        header: android.view.View,
        body: android.view.View,
        chevron: android.view.View
    ) {
        chevron.rotation = if (body.visibility == android.view.View.VISIBLE) 180f else 0f
        header.setOnClickListener {
            val show = body.visibility != android.view.View.VISIBLE
            body.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            chevron.animate().rotation(if (show) 180f else 0f).setDuration(180).start()
        }
    }

    /**
     * Manual update check: asks GitHub Releases for the newest build and either
     * offers to download it or reports that the app is already up to date.
     */
    private fun checkForUpdates() {
        binding.checkUpdateValue.setText(R.string.checking_updates)
        lifecycleScope.launch {
            val outcome = com.myvideolibrary.app.util.UpdateChecker.checkOutcome(
                com.myvideolibrary.app.BuildConfig.VERSION_CODE, okHttpClient
            )
            when (outcome) {
                is com.myvideolibrary.app.util.UpdateChecker.Outcome.UpToDate -> {
                    binding.checkUpdateValue.setText(R.string.up_to_date)
                    Toast.makeText(this@SettingsActivity, R.string.up_to_date, Toast.LENGTH_SHORT).show()
                }
                is com.myvideolibrary.app.util.UpdateChecker.Outcome.Failed -> {
                    // A failed check must NOT read as "up to date" — say so and let the user retry.
                    binding.checkUpdateValue.setText(R.string.update_check_failed)
                    Toast.makeText(
                        this@SettingsActivity, R.string.update_check_failed, Toast.LENGTH_LONG
                    ).show()
                }
                is com.myvideolibrary.app.util.UpdateChecker.Outcome.Available -> {
                    val result = outcome.result
                    binding.checkUpdateValue.text =
                        getString(R.string.update_available_message, result.latestVersion)
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.update_available_title)
                        .setMessage(getString(R.string.update_available_message, result.latestVersion))
                        .setPositiveButton(R.string.update_download) { _, _ ->
                            runCatching {
                                startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        Uri.parse(com.myvideolibrary.app.util.UpdateChecker.APK_URL)
                                    )
                                )
                            }
                        }
                        .setNegativeButton(R.string.later, null)
                        .show()
                }
            }
        }
    }


    // ---- Language ----

    /** Native display name of the currently applied app language. */
    private fun currentLanguageLabel(): String {
        val names = resources.getStringArray(R.array.language_names)
        val tags = resources.getStringArray(R.array.language_tags)
        val applied = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        if (applied.isEmpty) return names[0]
        val tag = applied.toLanguageTags()
        val idx = tags.indexOfFirst { it.isNotEmpty() && tag.startsWith(it) }
        return if (idx >= 0) names[idx] else names[0]
    }

    private fun showLanguageDialog() {
        val names = resources.getStringArray(R.array.language_names)
        val tags = resources.getStringArray(R.array.language_tags)
        val applied = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        val appliedTag = applied.toLanguageTags()
        val current = if (applied.isEmpty) 0
        else tags.indexOfFirst { it.isNotEmpty() && appliedTag.startsWith(it) }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.language)
            .setSingleChoiceItems(names, current) { dialog, which ->
                val tag = tags[which]
                val locales = if (tag.isEmpty()) {
                    androidx.core.os.LocaleListCompat.getEmptyLocaleList()
                } else {
                    androidx.core.os.LocaleListCompat.forLanguageTags(tag)
                }
                // AppCompat recreates the activity to apply the new locale.
                androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(locales)
                dialog.dismiss()
            }
            .show()
    }

    private fun endActionLabel(action: com.myvideolibrary.app.data.model.EndOfClipAction): Int =
        when (action) {
            com.myvideolibrary.app.data.model.EndOfClipAction.STOP -> R.string.end_stop
            com.myvideolibrary.app.data.model.EndOfClipAction.REPEAT -> R.string.end_repeat
            com.myvideolibrary.app.data.model.EndOfClipAction.NEXT -> R.string.end_next
        }

    private fun showEndActionDialog() {
        val actions = com.myvideolibrary.app.data.model.EndOfClipAction.entries.toTypedArray()
        val labels = actions.map { getString(endActionLabel(it)) }.toTypedArray()
        val current = actions.indexOf(viewModel.state.value.endOfClipAction).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.end_of_clip)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                viewModel.setEndOfClipAction(actions[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun showThemeDialog() {
        val labels = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val values = arrayOf(AppTheme.SYSTEM, AppTheme.LIGHT, AppTheme.DARK)
        val current = values.indexOf(viewModel.state.value.theme).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                viewModel.setTheme(values[which])
                dialog.dismiss()
            }
            .show()
    }

    private val boostLevels = listOf(
        com.myvideolibrary.app.audio.BoostLevel.OFF to R.string.audio_boost_off,
        com.myvideolibrary.app.audio.BoostLevel.LOW to R.string.audio_boost_low,
        com.myvideolibrary.app.audio.BoostLevel.MEDIUM to R.string.audio_boost_medium,
        com.myvideolibrary.app.audio.BoostLevel.HIGH to R.string.audio_boost_high
    )

    private fun renderAudioBoost() {
        val level = com.myvideolibrary.app.audio.AudioBoostSettings.level(this)
        binding.audioBoostValue.text =
            getString(boostLevels.first { it.first == level }.second)
    }

    /** Download audio boost: off / low / medium (default) / high. */
    private fun showAudioBoostDialog() {
        val current = com.myvideolibrary.app.audio.AudioBoostSettings.level(this)
        val labels = boostLevels.map { getString(it.second) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.audio_boost)
            .setSingleChoiceItems(labels, boostLevels.indexOfFirst { it.first == current }) { d, which ->
                com.myvideolibrary.app.audio.AudioBoostSettings.setLevel(this, boostLevels[which].first)
                renderAudioBoost()
                d.dismiss()
            }
            .show()
    }

    private fun showMaxConcurrentDialog() {
        val values = arrayOf("1", "2", "3", "4", "5")
        AlertDialog.Builder(this)
            .setTitle(R.string.max_concurrent)
            .setItems(values) { _, which -> viewModel.setMaxConcurrent(which + 1) }
            .show()
    }

    private fun showSetPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.pin_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.set_pin)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val pin = input.text.toString()
                if (pin.length in 4..12) {
                    viewModel.setPin(pin)
                } else {
                    Toast.makeText(this, R.string.pin_length_error, Toast.LENGTH_SHORT).show()
                    viewModel.refresh()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.refresh() }
            .setOnCancelListener { viewModel.refresh() }
            .show()
    }

    /**
     * Plain backups are inspected and previewed directly; a password is
     * asked only when inspection proves the file is encrypted.
     */
    private fun inspectRestore(uri: Uri, password: String?) {
        // Immediate feedback the moment restore is requested: never a
        // silent gap while the file is inspected.
        val wait = AlertDialog.Builder(this)
            .setTitle(R.string.restore_title)
            .setMessage("انتظر لحظات…")
            .setCancelable(false)
            .show()
        viewModel.inspectRestore(
            uri = uri,
            password = password,
            onReady = { diff -> wait.dismiss(); confirmRestore(uri, password, diff) },
            onPasswordRequired = { wait.dismiss(); promptRestorePassword(uri) },
            onError = { wait.dismiss() }
        )
    }

    private fun confirmRestore(
        uri: Uri,
        password: String?,
        diff: com.myvideolibrary.app.data.backup.BackupDiff
    ) {
        val date = if (diff.backupCreatedAt > 0) {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(diff.backupCreatedAt))
        } else "—"
        val message = "تاريخ النسخة: $date\n" +
            "في النسخة: ${diff.backup.videos} فيديو، ${diff.backup.folders} مجلد، " +
            "${diff.backup.playlists} قائمة\n" +
            "الحالية: ${diff.current.videos} فيديو، ${diff.current.folders} مجلد، " +
            "${diff.current.playlists} قائمة\n" +
            "جديد سيُضاف: ${diff.newVideos} فيديو، ${diff.newFolders} مجلد، " +
            "${diff.newPlaylists} قائمة\n" +
            "موجود أصلًا ولن يتضاعف: ${diff.alreadyPresentVideos} فيديو\n" +
            (if (diff.missingMediaVideos > 0)
                "تنبيه: ${diff.missingMediaVideos} ملفًا غير داخل النسخة؛ ستبحث التجريبية عنها في مجلدات الجهاز المشتركة وتنسخها، وما كان في تخزين الأصلية الخاص لن يصل إلا بأرشيف كامل بالملفات.\n"
            else "") +
            "ستُؤخذ نسخة «قبل الاستعادة» مؤرخة أولًا، ولن تُحذف بيانات حالية."
        AlertDialog.Builder(this)
            .setTitle(R.string.restore_title)
            .setMessage(message)
            .setPositiveButton(R.string.restore) { _, _ ->
                viewModel.restore(uri, password)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun promptRestorePassword(uri: Uri) {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(R.string.restore_title)
            .setMessage(R.string.restore_message)
            .setView(input)
            .setPositiveButton(R.string.restore) { _, _ ->
                inspectRestore(uri, input.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun passwordField(): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint = getString(R.string.backup_password_hint)
    }

    companion object {
        /** When true, Settings opens straight into the auto-backup setup dialog. */
        const val EXTRA_OPEN_AUTO_BACKUP = "open_auto_backup"
        private const val BACKUP_PREFS = "mvl_backup_prefs"
        private const val KEY_MANUAL_BACKUP_TREE = "manual_tree_uri"

        /** Intent that opens Settings directly on the auto-backup setup. */
        fun autoBackupIntent(context: android.content.Context) =
            android.content.Intent(context, SettingsActivity::class.java)
                .putExtra(EXTRA_OPEN_AUTO_BACKUP, true)
    }
}
