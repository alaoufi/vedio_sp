package com.myvideolibrary.app.ui.settings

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
import com.myvideolibrary.app.security.LicenseManager
import com.myvideolibrary.app.util.Formatters
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val viewModel: SettingsViewModel by viewModels()

    @javax.inject.Inject lateinit var licenseManager: com.myvideolibrary.app.security.LicenseManager
    @javax.inject.Inject lateinit var okHttpClient: okhttp3.OkHttpClient
    @javax.inject.Inject lateinit var autoBackupManager: com.myvideolibrary.app.data.backup.AutoBackupManager
    @javax.inject.Inject lateinit var recoveryManager: com.myvideolibrary.app.data.repository.RecoveryManager

    private val restorePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { inspectRestore(it, null) } }

    /** Picks the external folder that automatic backups are written to. */
    private val backupFolderPicker = registerForActivityResult(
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
            promptEnableAutoBackup(uri)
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
        binding.licenseValue.text = licenseStatusText()

        bindActions()
        observe()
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
        binding.languageValue.text = currentLanguageLabel()
        binding.guideRow.setOnClickListener {
            startActivity(android.content.Intent(this, com.myvideolibrary.app.ui.help.HelpActivity::class.java))
        }
        binding.checkUpdateRow.setOnClickListener { checkForUpdates() }
        binding.crashLogRow.setOnClickListener { showCrashLog() }
        binding.wifiOnlySwitch.setOnClickListener {
            viewModel.setWifiOnly(binding.wifiOnlySwitch.isChecked)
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
        binding.backupRow.setOnClickListener { promptBackupPassword() }
        binding.restoreRow.setOnClickListener {
            restorePicker.launch(arrayOf("*/*"))
        }
        binding.autoBackupRow.setOnClickListener { showAutoBackupDialog() }
        binding.recoverRow.setOnClickListener { confirmRecoverFromStorage() }
        renderAutoBackup()
    }

    /** Rebuilds the library from media files still on disk (e.g. after a DB reset). */
    private fun confirmRecoverFromStorage() {
        AlertDialog.Builder(this)
            .setTitle(R.string.recover_storage)
            .setMessage(R.string.recover_storage_confirm)
            .setPositiveButton(R.string.recover_storage_run) { _, _ ->
                Toast.makeText(this, R.string.recover_storage_running, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val result = runCatching { recoveryManager.recoverFromStorage() }.getOrNull()
                    val msg = when {
                        result == null -> getString(R.string.recover_storage_failed)
                        result.recovered > 0 -> getString(R.string.recover_storage_done, result.recovered)
                        result.filesScanned == 0 -> getString(R.string.recover_storage_no_files)
                        else -> getString(R.string.recover_storage_nothing)
                    }
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.recover_storage)
                        .setMessage(msg)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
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
            getString(R.string.auto_backup_on_format, folder, last)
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

    /** After a folder is chosen, ask for the encryption password and turn it on. */
    private fun promptEnableAutoBackup(treeUri: Uri) {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(R.string.auto_backup)
            .setMessage(R.string.backup_encrypt_message)
            .setView(input)
            .setPositiveButton(R.string.enable) { _, _ ->
                val pw = input.text.toString()
                if (pw.length < 6) {
                    Toast.makeText(this, R.string.password_too_short, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                autoBackupManager.enable(treeUri, pw)
                renderAutoBackup()
                runBackupNow()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runBackupNow() {
        Toast.makeText(this, R.string.auto_backup_running, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = autoBackupManager.backupNow()
            renderAutoBackup()
            val msg = if (result.isSuccess) getString(R.string.auto_backup_done)
            else getString(R.string.auto_backup_failed, autoBackupManager.lastResult ?: "")
            Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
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

    private fun render(state: SettingsUiState) {
        binding.themeValue.text = when (state.theme) {
            AppTheme.SYSTEM -> getString(R.string.theme_system)
            AppTheme.LIGHT -> getString(R.string.theme_light)
            AppTheme.DARK -> getString(R.string.theme_dark)
        }
        binding.wifiOnlySwitch.isChecked = state.wifiOnly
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

    /** Human-readable trial / subscription state for the About section. */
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

    private fun licenseStatusText(): String {
        val days = licenseManager.daysLeft()
        return when {
            licenseManager.state() != LicenseManager.State.ACTIVE -> getString(R.string.license_inactive)
            days == null -> getString(R.string.license_permanent)
            licenseManager.isTrial() -> getString(R.string.license_trial_days, days)
            else -> getString(R.string.license_sub_days, days)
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

    private fun promptBackupPassword() {
        val input = passwordField()
        AlertDialog.Builder(this)
            .setTitle(R.string.backup_encrypt_title)
            .setMessage(R.string.backup_encrypt_message)
            .setView(input)
            .setPositiveButton(R.string.export) { _, _ ->
                val pw = input.text.toString()
                if (pw.length >= 6) viewModel.export(pw)
                else Toast.makeText(this, R.string.password_too_short, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Plain backups are inspected and previewed directly; a password is
     * asked only when inspection proves the file is encrypted.
     */
    private fun inspectRestore(uri: Uri, password: String?) {
        viewModel.inspectRestore(
            uri = uri,
            password = password,
            onReady = { diff -> confirmRestore(uri, password, diff) },
            onPasswordRequired = { promptRestorePassword(uri) }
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
}
