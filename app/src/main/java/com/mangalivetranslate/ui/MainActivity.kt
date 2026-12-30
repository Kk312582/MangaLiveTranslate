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
import com.mangalivetranslate.R
import com.mangalivetranslate.core.AppPreferences
import com.mangalivetranslate.core.BubbleStyle
import com.mangalivetranslate.core.MlKitTranslationEngine
import com.mangalivetranslate.core.ScrollSensitivity
import com.mangalivetranslate.core.TranslationEngine
import com.mangalivetranslate.databinding.ActivityMainBinding
import com.mangalivetranslate.service.ScreenTranslateService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var translationEngine: TranslationEngine
    private lateinit var projectionManager: MediaProjectionManager

    private var modelReady = false
    private var isDownloadingModel = false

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        translationEngine = MlKitTranslationEngine()
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        bindControls()
        observeServiceState()
        checkOfflineModelStatus()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
    }

    override fun onDestroy() {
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

        // Allow cellular download for one-time ~30 MB model
        binding.switchAllowCellular.isChecked = prefs.allowCellularDownload
        binding.switchAllowCellular.setOnCheckedChangeListener { _, isChecked ->
            prefs.allowCellularDownload = isChecked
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
                        binding.btnStartStop.text = getString(R.string.btn_stop_service)
                        binding.btnStartStop.setIconResource(R.drawable.ic_stop)
                        binding.btnStartStop.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                        )
                    } else {
                        binding.btnStartStop.text = getString(R.string.btn_start_service)
                        binding.btnStartStop.setIconResource(R.drawable.ic_play)
                        binding.btnStartStop.setBackgroundColor(
                            ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                        )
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

    private fun checkOfflineModelStatus() {
        binding.tvModelStatus.text = getString(R.string.model_checking)
        binding.progressModel.visibility = View.VISIBLE
        binding.btnDownloadModel.isEnabled = false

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
                    binding.tvModelStatus.text = getString(R.string.model_not_downloaded)
                    binding.tvModelStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_amber)
                    )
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
        binding.btnDownloadModel.isEnabled = false
        binding.tvModelStatus.text = getString(R.string.model_downloading)
        binding.tvModelStatus.setTextColor(
            ContextCompat.getColor(this, R.color.accent_blue)
        )

        lifecycleScope.launch {
            val result = translationEngine.ensureModelDownloaded(prefs.allowCellularDownload)
            isDownloadingModel = false
            binding.progressModel.visibility = View.GONE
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
                modelReady = false
                binding.tvModelStatus.text = err.localizedMessage ?: getString(R.string.model_download_failed)
                binding.tvModelStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                )
                binding.btnDownloadModel.text = getString(R.string.btn_retry)
            }
        }
    }

    private fun requestStartProjection() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.error_overlay_required, Toast.LENGTH_LONG).show()
            binding.btnGrantOverlay.performClick()
            return
        }
        if (!modelReady) {
            Toast.makeText(this, R.string.warning_model_missing, Toast.LENGTH_LONG).show()
        }
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun notifyServiceRefreshSettings() {
        if (!ScreenTranslateService.isRunning.value) return
        val intent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ScreenTranslateService.ACTION_REFRESH_SETTINGS
        }
        startService(intent)
    }
}
