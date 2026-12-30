package com.mangalivetranslate.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.mangalivetranslate.BuildConfig
import com.mangalivetranslate.R
import com.mangalivetranslate.core.AppPreferences
import com.mangalivetranslate.core.AppUpdater
import com.mangalivetranslate.core.BubbleStyle
import com.mangalivetranslate.core.HybridTranslationEngine
import com.mangalivetranslate.core.ModelDownloadDiagnostics
import com.mangalivetranslate.core.OfflineGlossaryStore
import com.mangalivetranslate.core.ScrollSensitivity
import com.mangalivetranslate.core.TranslationEngine
import com.mangalivetranslate.core.TranslationMode
import com.mangalivetranslate.databinding.ActivityMainBinding
import com.mangalivetranslate.service.ScreenTranslateService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var glossaryStore: OfflineGlossaryStore
    private lateinit var translationEngine: HybridTranslationEngine
    private lateinit var projectionManager: MediaProjectionManager

    private var modelReady = false
    private var isDownloadingModel = false
    private var downloadJob: Job? = null
    private var availableRelease: AppUpdater.ReleaseInfo? = null
    private var isDownloadingUpdate = false
    private var pendingUpdateApk: File? = null

    private val unknownSourcesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val apk = pendingUpdateApk
            if (apk != null && apk.exists() && AppUpdater.canRequestPackageInstalls(this)) {
                pendingUpdateApk = null
                AppUpdater.launchApkInstaller(this, apk).onFailure { err ->
                    Toast.makeText(
                        this,
                        err.localizedMessage ?: "Unable to open installer",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updatePermissionStatus()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            updatePermissionStatus()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val startIntent = Intent(this, ScreenTranslateService::class.java).apply {
                    action = ScreenTranslateService.ACTION_START
                    putExtra(ScreenTranslateService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenTranslateService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, startIntent)
                Toast.makeText(this, R.string.toast_service_started, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.error_projection_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val importGlossaryLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importGlossaryFromUri(uri)
            }
        }

    private val exportGlossaryLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) {
                exportGlossaryToUri(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        glossaryStore = OfflineGlossaryStore(File(filesDir, "glossary.json"))
        translationEngine = HybridTranslationEngine(
            context = applicationContext,
            prefs = prefs,
            glossaryStore = glossaryStore
        )
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        bindControls()
        updateGlossaryUi()
        observeServiceState()
        checkOfflineModelStatus()
        if (prefs.autoCheckUpdates) {
            checkForAppUpdates(silentIfUpToDate = true)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
        updateNetworkBadge()
        syncTranslationModeFromPrefs()
    }

    override fun onDestroy() {
        downloadJob?.cancel()
        translationEngine.close()
        super.onDestroy()
    }

    private fun bindControls() {
        // Permission actions
        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        }

        binding.btnGrantNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // Offline model download / re-check
        binding.btnDownloadModel.setOnClickListener {
            if (isDownloadingModel) return@setOnClickListener
            if (modelReady) {
                checkOfflineModelStatus()
            } else {
                downloadOfflineModel()
            }
        }

        // Reset stuck download queue & partial files
        binding.btnResetModel.setOnClickListener {
            resetOfflineModel()
        }

        // Quick-test offline translation
        binding.btnTestTranslate.setOnClickListener {
            runQuickTranslationTest()
        }

        // Allow mobile data switch (moved inside Setup card right below Download)
        binding.switchAllowCellular.isChecked = prefs.allowCellularDownload
        binding.switchAllowCellular.setOnCheckedChangeListener { _, isChecked ->
            prefs.allowCellularDownload = isChecked
            updateNetworkBadge()
        }

        // Translation Engine Mode (Offline / Cloud API / Gemini AI)
        bindTranslationModeControls()

        // Glossary / Translation memory import & export
        binding.btnImportGlossary.setOnClickListener {
            importGlossaryLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        binding.btnExportGlossary.setOnClickListener {
            exportGlossaryLauncher.launch("manga_glossary.json")
        }

        binding.btnClearGlossary.setOnClickListener {
            glossaryStore.clear()
            updateGlossaryUi()
            Toast.makeText(this, R.string.toast_glossary_cleared, Toast.LENGTH_SHORT).show()
        }

        // Scroll pause delay slider (250–1000 ms, step 50 ms)
        binding.sliderSettleDelay.value = prefs.settleDelayMs.toFloat()
        binding.tvSettleDelayValue.text = getString(R.string.label_ms_value, prefs.settleDelayMs)
        binding.sliderSettleDelay.addOnChangeListener { _, value, fromUser ->
            val ms = value.toLong()
            binding.tvSettleDelayValue.text = getString(R.string.label_ms_value, ms)
            if (fromUser) {
                prefs.settleDelayMs = ms
            }
        }

        // Bubble style toggle
        val styleId = when (prefs.bubbleStyle) {
            BubbleStyle.WHITE_MANGA -> R.id.btnStyleWhite
            BubbleStyle.DARK_TRANSLUCENT -> R.id.btnStyleDark
        }
        binding.toggleBubbleStyle.check(styleId)
        binding.toggleBubbleStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val style = when (checkedId) {
                R.id.btnStyleDark -> BubbleStyle.DARK_TRANSLUCENT
                else -> BubbleStyle.WHITE_MANGA
            }
            prefs.bubbleStyle = style
            notifyServiceRefreshSettings()
        }

        // Scroll sensitivity toggle
        val sensId = when (prefs.scrollSensitivity) {
            ScrollSensitivity.LOW -> R.id.btnSensLow
            ScrollSensitivity.MEDIUM -> R.id.btnSensMedium
            ScrollSensitivity.HIGH -> R.id.btnSensHigh
        }
        binding.toggleSensitivity.check(sensId)
        binding.toggleSensitivity.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.scrollSensitivity = when (checkedId) {
                R.id.btnSensLow -> ScrollSensitivity.LOW
                R.id.btnSensHigh -> ScrollSensitivity.HIGH
                else -> ScrollSensitivity.MEDIUM
            }
        }

        // Auto-translate on start
        binding.switchAutoStart.isChecked = prefs.autoTranslateOnStart
        binding.switchAutoStart.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoTranslateOnStart = isChecked
        }

        // Rotate vertical speech bubbles 90° clockwise (Google Lens manga style)
        binding.switchRotateVertical.isChecked = prefs.rotateVerticalBubbles
        binding.switchRotateVertical.setOnCheckedChangeListener { _, isChecked ->
            prefs.rotateVerticalBubbles = isChecked
            notifyServiceRefreshSettings()
        }

        // App Updates (GitHub)
        binding.tvCurrentVersion.text = getString(
            R.string.update_current_version,
            BuildConfig.VERSION_NAME.substringBefore("-"),
            BuildConfig.VERSION_CODE
        )
        binding.switchAutoCheckUpdates.isChecked = prefs.autoCheckUpdates
        binding.switchAutoCheckUpdates.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCheckUpdates = isChecked
        }
        binding.btnCheckUpdates.setOnClickListener {
            if (!isDownloadingUpdate) {
                checkForAppUpdates(silentIfUpToDate = false)
            }
        }
        binding.btnUpdateNow.setOnClickListener {
            val release = availableRelease ?: return@setOnClickListener
            if (!isDownloadingUpdate) {
                downloadAndInstallUpdate(release)
            }
        }

        // Main Start / Stop button
        binding.btnStartStop.setOnClickListener {
            if (ScreenTranslateService.isRunning.value) {
                val stopIntent = Intent(this, ScreenTranslateService::class.java).apply {
                    action = ScreenTranslateService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                requestStartProjection()
            }
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ScreenTranslateService.isRunning.collect { running ->
                    if (running) {
                        val fg = ColorStateList.valueOf(Color.WHITE)
                        binding.btnStartStop.text = getString(R.string.btn_stop_service)
                        binding.btnStartStop.setIconResource(R.drawable.ic_stop)
                        binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                        )
                        binding.btnStartStop.setTextColor(fg)
                        binding.btnStartStop.iconTint = fg
                    } else {
                        val fg = ColorStateList.valueOf(Color.parseColor("#052E16"))
                        binding.btnStartStop.text = getString(R.string.btn_start_service)
                        binding.btnStartStop.setIconResource(R.drawable.ic_play)
                        binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                        )
                        binding.btnStartStop.setTextColor(fg)
                        binding.btnStartStop.iconTint = fg
                    }
                }
            }
        }
    }

    private fun updatePermissionStatus() {
        val overlayGranted = Settings.canDrawOverlays(this)
        binding.tvOverlayStatus.text = getString(
            if (overlayGranted) R.string.status_granted else R.string.status_needed
        )
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayGranted) R.color.accent_emerald else R.color.accent_amber
            )
        )
        binding.btnGrantOverlay.visibility = if (overlayGranted) View.GONE else View.VISIBLE

        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        binding.rowNotifications.visibility =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) View.VISIBLE else View.GONE
        binding.tvNotificationsStatus.text = getString(
            if (notificationsGranted) R.string.status_granted else R.string.status_optional
        )
        binding.tvNotificationsStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (notificationsGranted) R.color.accent_emerald else R.color.text_secondary
            )
        )
        binding.btnGrantNotifications.visibility = if (notificationsGranted) View.GONE else View.VISIBLE
    }

    private fun updateNetworkBadge() {
        val check = ModelDownloadDiagnostics.inspectSystem(this)
        val gmsLabel = when {
            !check.playServicesAvailable -> "Play Services missing"
            !check.playServicesEnabled -> "Play Services disabled"
            !check.downloadManagerEnabled -> "Download Manager disabled"
            else -> "System ready"
        }
        binding.tvSystemCheck.text = "${check.network.label} · $gmsLabel"
        val healthy = check.playServicesAvailable &&
            check.playServicesEnabled &&
            check.downloadManagerEnabled &&
            check.network.isConnected
        binding.tvSystemCheck.setTextColor(
            ContextCompat.getColor(
                this,
                if (healthy) R.color.text_secondary else R.color.accent_amber
            )
        )
    }

    private fun checkOfflineModelStatus() {
        binding.tvModelStatus.text = getString(R.string.model_checking)
        binding.progressModel.visibility = View.VISIBLE
        binding.progressModelLinear.visibility = View.GONE
        binding.btnDownloadModel.isEnabled = false
        updateNetworkBadge()

        lifecycleScope.launch {
            val status = translationEngine.getModelStatus()
            binding.progressModel.visibility = View.GONE
            binding.btnDownloadModel.isEnabled = true
            when (status) {
                TranslationEngine.ModelStatus.Ready -> {
                    modelReady = true
                    binding.tvModelStatus.text = getString(R.string.model_ready)
                    binding.tvModelStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                    )
                    binding.btnDownloadModel.text = getString(R.string.btn_recheck)
                }
                TranslationEngine.ModelStatus.NotDownloaded -> {
                    modelReady = false
                    val existing = ModelDownloadDiagnostics.queryAppDownloads(this@MainActivity)
                    val stuck = existing.firstOrNull()
                    if (stuck != null) {
                        binding.tvModelStatus.text = stuck.statusText
                        binding.tvModelStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_amber)
                        )
                    } else {
                        binding.tvModelStatus.text = getString(R.string.model_not_downloaded)
                        binding.tvModelStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_amber)
                        )
                    }
                    binding.btnDownloadModel.text = getString(R.string.btn_download_pack)
                }
                is TranslationEngine.ModelStatus.Error -> {
                    modelReady = false
                    binding.tvModelStatus.text = status.message
                    binding.tvModelStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                    )
                    binding.btnDownloadModel.text = getString(R.string.btn_retry)
                }
            }
        }
    }

    private fun downloadOfflineModel() {
        isDownloadingModel = true
        binding.progressModel.visibility = View.VISIBLE
        binding.progressModelLinear.visibility = View.VISIBLE
        binding.progressModelLinear.isIndeterminate = true
        binding.btnDownloadModel.isEnabled = false
        binding.btnResetModel.isEnabled = true
        binding.tvModelStatus.text = getString(R.string.model_downloading)
        binding.tvModelStatus.setTextColor(
            ContextCompat.getColor(this, R.color.accent_blue)
        )

        downloadJob?.cancel()
        downloadJob = lifecycleScope.launch {
            val result = translationEngine.ensureModelDownloaded(
                allowCellular = prefs.allowCellularDownload,
                onProgress = { progress ->
                    runOnUiThread {
                        if (!isDownloadingModel) return@runOnUiThread
                        binding.tvModelStatus.text = progress.message
                        binding.tvModelStatus.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (progress.isPausedOrWaiting) R.color.accent_amber else R.color.accent_blue
                            )
                        )
                        val pct = progress.percent
                        if (pct != null) {
                            binding.progressModelLinear.isIndeterminate = false
                            binding.progressModelLinear.setProgressCompat(pct, true)
                        } else {
                            binding.progressModelLinear.isIndeterminate = true
                        }
                    }
                }
            )

            isDownloadingModel = false
            binding.progressModel.visibility = View.GONE
            binding.progressModelLinear.visibility = View.GONE
            binding.btnDownloadModel.isEnabled = true

            result.onSuccess {
                modelReady = true
                binding.tvModelStatus.text = getString(R.string.model_ready)
                binding.tvModelStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                )
                binding.btnDownloadModel.text = getString(R.string.btn_recheck)
                Toast.makeText(
                    this@MainActivity,
                    R.string.toast_model_downloaded,
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                modelReady = false
                binding.tvModelStatus.text =
                    err.localizedMessage ?: getString(R.string.model_download_failed)
                binding.tvModelStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                )
                binding.btnDownloadModel.text = getString(R.string.btn_retry)
            }
        }
    }

    private fun resetOfflineModel() {
        downloadJob?.cancel()
        isDownloadingModel = false
        binding.progressModel.visibility = View.VISIBLE
        binding.progressModelLinear.visibility = View.GONE
        binding.btnDownloadModel.isEnabled = false
        binding.btnResetModel.isEnabled = false
        binding.tvModelStatus.text = getString(R.string.model_resetting)

        lifecycleScope.launch {
            translationEngine.resetModel()
            binding.progressModel.visibility = View.GONE
            binding.btnDownloadModel.isEnabled = true
            binding.btnResetModel.isEnabled = true
            modelReady = false
            binding.tvModelStatus.text = getString(R.string.model_reset_done)
            binding.tvModelStatus.setTextColor(
                ContextCompat.getColor(this@MainActivity, R.color.accent_amber)
            )
            binding.btnDownloadModel.text = getString(R.string.btn_download_pack)
            updateNetworkBadge()
        }
    }

    private fun runQuickTranslationTest() {
        binding.btnTestTranslate.isEnabled = false
        lifecycleScope.launch {
            val sample = "こんにちは、元気ですか？"
            val result = translationEngine.translate(sample)
            binding.btnTestTranslate.isEnabled = true
            result.onSuccess { translated ->
                Toast.makeText(
                    this@MainActivity,
                    "$sample → $translated",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    err.localizedMessage ?: getString(R.string.warning_model_missing),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun importGlossaryFromUri(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val content = contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?: throw IllegalStateException("Could not read selected file.")
                    glossaryStore.importJson(content).getOrThrow()
                }
            }
            result.onSuccess { count ->
                updateGlossaryUi()
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_glossary_imported, count),
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    err.localizedMessage ?: getString(R.string.error_glossary_import),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun exportGlossaryToUri(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = glossaryStore.exportJson(translationEngine.combinedCacheSnapshot())
                    contentResolver.openOutputStream(uri)
                        ?.bufferedWriter(Charsets.UTF_8)
                        ?.use { it.write(json) }
                        ?: throw IllegalStateException("Could not write to selected location.")
                }
            }
            result.onSuccess {
                Toast.makeText(this@MainActivity, R.string.toast_glossary_exported, Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    err.localizedMessage ?: getString(R.string.error_glossary_export),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateGlossaryUi() {
        val count = glossaryStore.size()
        binding.tvGlossaryCount.text = getString(R.string.glossary_count_format, count)
        binding.btnClearGlossary.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun requestStartProjection() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.error_overlay_required, Toast.LENGTH_LONG).show()
            binding.btnGrantOverlay.performClick()
            return
        }
        val onlineReady = when (prefs.translationMode) {
            TranslationMode.ONLINE_GOOGLE_CLOUD -> prefs.googleCloudApiKey.isNotBlank()
            TranslationMode.ONLINE_GEMINI -> prefs.geminiApiKey.isNotBlank()
            TranslationMode.OFFLINE_MLKIT -> false
        }
        if (!onlineReady && !modelReady && glossaryStore.size() == 0) {
            Toast.makeText(this, R.string.warning_model_missing, Toast.LENGTH_LONG).show()
        }
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun checkForAppUpdates(silentIfUpToDate: Boolean) {
        if (!silentIfUpToDate) {
            binding.tvUpdateStatus.text = getString(R.string.update_checking)
            binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))
        }
        binding.btnCheckUpdates.isEnabled = false

        lifecycleScope.launch {
            val result = AppUpdater.checkForUpdate(
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME
            )
            binding.btnCheckUpdates.isEnabled = true

            when (result) {
                is AppUpdater.CheckResult.UpdateAvailable -> {
                    availableRelease = result.release
                    binding.tvUpdateStatus.text = getString(
                        R.string.update_available,
                        result.release.versionName,
                        result.release.versionCode?.toString() ?: result.release.tagName
                    )
                    binding.tvUpdateStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                    )
                    binding.btnUpdateNow.visibility = View.VISIBLE
                }
                is AppUpdater.CheckResult.UpToDate -> {
                    availableRelease = null
                    binding.btnUpdateNow.visibility = View.GONE
                    binding.tvUpdateStatus.text = getString(R.string.update_up_to_date)
                    binding.tvUpdateStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
                    )
                    if (!silentIfUpToDate) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.update_up_to_date,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is AppUpdater.CheckResult.Error -> {
                    if (!silentIfUpToDate) {
                        binding.tvUpdateStatus.text = result.message
                        binding.tvUpdateStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_amber)
                        )
                    }
                }
            }
        }
    }

    private fun downloadAndInstallUpdate(release: AppUpdater.ReleaseInfo) {
        isDownloadingUpdate = true
        binding.btnCheckUpdates.isEnabled = false
        binding.btnUpdateNow.isEnabled = false
        binding.progressUpdate.visibility = View.VISIBLE
        binding.progressUpdate.isIndeterminate = true
        binding.tvUpdateStatus.text = getString(R.string.update_downloading)
        binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))

        lifecycleScope.launch {
            val result = AppUpdater.downloadApk(
                context = applicationContext,
                release = release,
                onProgress = { downloaded, total, pct ->
                    runOnUiThread {
                        if (!isDownloadingUpdate) return@runOnUiThread
                        val dlText = ModelDownloadDiagnostics.formatBytesMb(downloaded)
                        val msg = if (total > 0L && pct != null) {
                            "Downloading update… $dlText / ${ModelDownloadDiagnostics.formatBytesMb(total)} ($pct%)"
                        } else {
                            "Downloading update… $dlText"
                        }
                        binding.tvUpdateStatus.text = msg
                        if (pct != null) {
                            binding.progressUpdate.isIndeterminate = false
                            binding.progressUpdate.setProgressCompat(pct, true)
                        }
                    }
                }
            )

            isDownloadingUpdate = false
            binding.progressUpdate.visibility = View.GONE
            binding.btnCheckUpdates.isEnabled = true
            binding.btnUpdateNow.isEnabled = true

            result.onSuccess { apkFile ->
                binding.tvUpdateStatus.text = "Update ready — launching installer…"
                binding.tvUpdateStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                )
                if (!AppUpdater.canRequestPackageInstalls(this@MainActivity)) {
                    pendingUpdateApk = apkFile
                    Toast.makeText(
                        this@MainActivity,
                        R.string.update_install_permission,
                        Toast.LENGTH_LONG
                    ).show()
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    unknownSourcesLauncher.launch(intent)
                    return@onSuccess
                }
                AppUpdater.launchApkInstaller(this@MainActivity, apkFile).onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.localizedMessage ?: "Unable to open installer",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { err ->
                binding.tvUpdateStatus.text = err.localizedMessage ?: "Update download failed"
                binding.tvUpdateStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                )
            }
        }
    }

    private var updatingModeSwitch = false

    private fun bindTranslationModeControls() {
        binding.etCloudApiKey.setText(prefs.googleCloudApiKey)
        binding.etGeminiApiKey.setText(prefs.geminiApiKey)
        binding.etGeminiModel.setText(prefs.geminiModel)
        binding.switchFallbackOffline.isChecked = prefs.fallbackToOffline

        syncTranslationModeFromPrefs()

        binding.switchOnlineMode.setOnCheckedChangeListener { _, isOnline ->
            if (updatingModeSwitch) return@setOnCheckedChangeListener
            val targetMode = if (isOnline) {
                prefs.lastOnlineMode
            } else {
                TranslationMode.OFFLINE_MLKIT
            }
            prefs.translationMode = targetMode
            updateTranslationModeUi(targetMode)
            notifyServiceRefreshSettings()
        }

        binding.toggleTranslationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val provider = when (checkedId) {
                R.id.btnModeCloud -> TranslationMode.ONLINE_GOOGLE_CLOUD
                else -> TranslationMode.ONLINE_GEMINI
            }
            prefs.lastOnlineMode = provider
            if (binding.switchOnlineMode.isChecked) {
                prefs.translationMode = provider
                updateTranslationModeUi(provider)
                notifyServiceRefreshSettings()
            }
        }

        binding.switchFallbackOffline.setOnCheckedChangeListener { _, isChecked ->
            prefs.fallbackToOffline = isChecked
        }

        binding.btnSaveTestKey.setOnClickListener {
            saveAndTestOnlineKey()
        }
    }

    private fun syncTranslationModeFromPrefs() {
        val currentMode = prefs.translationMode
        val isOnline = currentMode != TranslationMode.OFFLINE_MLKIT
        updatingModeSwitch = true
        binding.switchOnlineMode.isChecked = isOnline
        val provider = if (isOnline) currentMode else prefs.lastOnlineMode
        binding.toggleTranslationMode.check(
            if (provider == TranslationMode.ONLINE_GOOGLE_CLOUD) R.id.btnModeCloud else R.id.btnModeGemini
        )
        updatingModeSwitch = false
        updateTranslationModeUi(currentMode)
    }

    private fun updateTranslationModeUi(mode: TranslationMode) {
        val isOnline = mode != TranslationMode.OFFLINE_MLKIT
        binding.toggleTranslationMode.visibility = if (isOnline) View.VISIBLE else View.GONE
        binding.layoutCloudApiKey.visibility =
            if (mode == TranslationMode.ONLINE_GOOGLE_CLOUD) View.VISIBLE else View.GONE
        binding.groupGeminiSettings.visibility =
            if (mode == TranslationMode.ONLINE_GEMINI) View.VISIBLE else View.GONE
        binding.rowOnlineActions.visibility = if (isOnline) View.VISIBLE else View.GONE
        binding.switchFallbackOffline.visibility = if (isOnline) View.VISIBLE else View.GONE

        when (mode) {
            TranslationMode.OFFLINE_MLKIT -> {
                binding.tvModeStatus.text = getString(R.string.mode_status_offline)
                binding.tvModeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
            }
            TranslationMode.ONLINE_GOOGLE_CLOUD -> {
                val hasKey = prefs.googleCloudApiKey.isNotBlank()
                binding.tvModeStatus.text = getString(
                    if (hasKey) R.string.mode_status_cloud_ready else R.string.mode_status_key_missing
                )
                binding.tvModeStatus.setTextColor(
                    ContextCompat.getColor(this, if (hasKey) R.color.accent_emerald else R.color.accent_amber)
                )
            }
            TranslationMode.ONLINE_GEMINI -> {
                val hasKey = prefs.geminiApiKey.isNotBlank()
                binding.tvModeStatus.text = if (hasKey) {
                    getString(R.string.mode_status_gemini_ready, prefs.geminiModel)
                } else {
                    getString(R.string.mode_status_key_missing)
                }
                binding.tvModeStatus.setTextColor(
                    ContextCompat.getColor(this, if (hasKey) R.color.accent_emerald else R.color.accent_amber)
                )
            }
        }
    }

    private fun saveAndTestOnlineKey() {
        val mode = prefs.translationMode
        when (mode) {
            TranslationMode.ONLINE_GOOGLE_CLOUD -> {
                prefs.googleCloudApiKey = binding.etCloudApiKey.text?.toString().orEmpty()
            }
            TranslationMode.ONLINE_GEMINI -> {
                prefs.geminiApiKey = binding.etGeminiApiKey.text?.toString().orEmpty()
                prefs.geminiModel = binding.etGeminiModel.text?.toString().orEmpty()
                binding.etGeminiModel.setText(prefs.geminiModel)
            }
            TranslationMode.OFFLINE_MLKIT -> return
        }

        binding.btnSaveTestKey.isEnabled = false
        binding.tvModeStatus.text = "Testing connection…"
        binding.tvModeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))

        lifecycleScope.launch {
            val sample = listOf("オラッ!!")
            val result = when (mode) {
                TranslationMode.ONLINE_GOOGLE_CLOUD -> translationEngine.cloudEngine.translateBatchStrict(sample)
                TranslationMode.ONLINE_GEMINI -> translationEngine.geminiEngine.translateBatchStrict(sample)
                TranslationMode.OFFLINE_MLKIT -> Result.success(emptyList())
            }
            binding.btnSaveTestKey.isEnabled = true

            result.onSuccess { lines ->
                val out = lines.firstOrNull().orEmpty()
                binding.tvModeStatus.text = "OK: オラッ!! → $out"
                binding.tvModeStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                )
                notifyServiceRefreshSettings()
            }.onFailure { err ->
                binding.tvModeStatus.text = err.localizedMessage ?: "Connection test failed"
                binding.tvModeStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                )
            }
        }
    }

    private fun notifyServiceRefreshSettings() {
        if (!ScreenTranslateService.isRunning.value) return
        val intent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ScreenTranslateService.ACTION_REFRESH_SETTINGS
        }
        startService(intent)
    }
}
