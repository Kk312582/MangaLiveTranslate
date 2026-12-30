package com.mangalivetranslate.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.mangalivetranslate.R
import com.mangalivetranslate.core.AppPreferences
import com.mangalivetranslate.core.FrameDiffDetector
import com.mangalivetranslate.core.HybridTranslationEngine
import com.mangalivetranslate.core.JapaneseOcrEngine
import com.mangalivetranslate.core.OfflineGlossaryStore
import com.mangalivetranslate.core.TextRect
import com.mangalivetranslate.core.TranslationEngine
import com.mangalivetranslate.core.TranslationMode
import com.mangalivetranslate.overlay.BubbleOverlayView
import com.mangalivetranslate.overlay.FloatingPillView
import com.mangalivetranslate.overlay.TranslatedBubble
import com.mangalivetranslate.ui.MainActivity
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground MediaProjection service that captures screen frames, detects scrolling on a masked
 * 36x64 grayscale grid, hides stale bubbles immediately while scrolling, waits for scroll settle
 * (250–1000 ms), runs offline bundled Japanese OCR + ML Kit ja->en translation, and draws
 * auto-sizing English overlays.
 */
class ScreenTranslateService : Service(), FloatingPillView.Listener {

    private enum class CaptureState {
        IDLE_DISPLAYING,
        SCROLLING,
        SETTLING,
        CAPTURING,
        TRANSLATING,
        HIDDEN
    }

    private lateinit var prefs: AppPreferences
    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var ocrEngine: JapaneseOcrEngine
    private lateinit var translationEngine: TranslationEngine
    private val diffDetector = FrameDiffDetector()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: BubbleOverlayView? = null
    private var pillView: FloatingPillView? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var captureWidth = 0
    private var captureHeight = 0
    private var captureInsetTopPx = 0
    private var captureInsetBottomPx = 0
    private var captureDensityDpi = DisplayMetrics.DENSITY_DEFAULT

    private var state: CaptureState = CaptureState.HIDDEN
    private var autoTranslateEnabled = true
    private var userOverlaysVisible = true
    private var manualScanRequested = false
    private var lastFrameCheckMs = 0L
    private var settleJob: Job? = null
    private var translateJob: Job? = null

    // Always holds the latest clean, overlay-free raw frame bitmap.
    private var lastRawBitmap: Bitmap? = null
    private var baselineGrid: FloatArray? = null
    private var lastMotionGrid: FloatArray? = null
    private var activeBubbleExclusionRects: List<TextRect> = emptyList()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopSelfCleanly()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        autoTranslateEnabled = prefs.autoTranslateOnStart
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        ocrEngine = JapaneseOcrEngine()
        val glossaryFile = File(filesDir, "glossary.json")
        translationEngine = HybridTranslationEngine(
            context = applicationContext,
            prefs = prefs,
            glossaryStore = OfflineGlossaryStore(glossaryFile)
        )
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_SETTINGS -> {
                overlayView?.setStyle(prefs.bubbleStyle)
                overlayView?.setRotateVerticalBubbles(prefs.rotateVerticalBubbles)
                pillView?.updateOnlineModeState(prefs.translationMode != TranslationMode.OFFLINE_MLKIT)
                return START_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                // Android 14/15 requirement: call startForeground() BEFORE getMediaProjection()!
                startForegroundWithProjectionType()
                startProjectionPipeline(resultCode, resultData)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    // --- FloatingPillView.Listener ---

    override fun onToggleAuto() {
        autoTranslateEnabled = !autoTranslateEnabled
        pillView?.updateAutoState(autoTranslateEnabled)
        if (!autoTranslateEnabled) {
            settleJob?.cancel()
            pillView?.visibility = View.VISIBLE
            if (state == CaptureState.SCROLLING || state == CaptureState.SETTLING) {
                state = if (userOverlaysVisible) CaptureState.IDLE_DISPLAYING else CaptureState.HIDDEN
            }
            pillView?.updateStatus(
                if (userOverlaysVisible) FloatingPillView.PillStatus.IDLE else FloatingPillView.PillStatus.HIDDEN
            )
        } else {
            manualScanRequested = true
            triggerImmediateCleanCapture()
        }
    }

    override fun onToggleOnlineMode() {
        val currentlyOnline = prefs.translationMode != TranslationMode.OFFLINE_MLKIT
        if (currentlyOnline) {
            prefs.translationMode = TranslationMode.OFFLINE_MLKIT
            pillView?.updateOnlineModeState(false)
            Toast.makeText(
                this,
                getString(R.string.toast_switched_mode, TranslationMode.OFFLINE_MLKIT.label),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val targetOnline = when {
                prefs.hasKeyFor(prefs.lastOnlineMode) -> prefs.lastOnlineMode
                prefs.hasKeyFor(TranslationMode.ONLINE_GEMINI) -> TranslationMode.ONLINE_GEMINI
                prefs.hasKeyFor(TranslationMode.ONLINE_GOOGLE_CLOUD) -> TranslationMode.ONLINE_GOOGLE_CLOUD
                else -> null
            }
            if (targetOnline == null) {
                Toast.makeText(this, R.string.toast_add_key_first, Toast.LENGTH_LONG).show()
                return
            }
            prefs.lastOnlineMode = targetOnline
            prefs.translationMode = targetOnline
            pillView?.updateOnlineModeState(true)
            Toast.makeText(
                this,
                getString(R.string.toast_switched_mode, targetOnline.label),
                Toast.LENGTH_SHORT
            ).show()
        }

        if (userOverlaysVisible) {
            manualScanRequested = true
            triggerImmediateCleanCapture()
        }
    }

    override fun onManualScan() {
        userOverlaysVisible = true
        overlayView?.setOverlaysVisible(true)
        pillView?.updateVisibilityState(true)
        manualScanRequested = true
        triggerImmediateCleanCapture()
    }

    override fun onToggleVisibility() {
        userOverlaysVisible = !userOverlaysVisible
        overlayView?.setOverlaysVisible(userOverlaysVisible)
        pillView?.updateVisibilityState(userOverlaysVisible)
        if (!userOverlaysVisible) {
            settleJob?.cancel()
            state = CaptureState.HIDDEN
            pillView?.updateStatus(FloatingPillView.PillStatus.HIDDEN)
        } else {
            state = CaptureState.IDLE_DISPLAYING
            pillView?.updateStatus(FloatingPillView.PillStatus.IDLE)
        }
    }

    override fun onStopService() {
        stopSelfCleanly()
    }

    override fun onDragMoved(deltaX: Int, deltaY: Int) {
        val params = pillParams ?: return
        val pill = pillView ?: return
        params.x = (params.x + deltaX).coerceIn(0, (captureWidth - pill.width).coerceAtLeast(0))
        params.y = (params.y + deltaY).coerceIn(0, (captureHeight - pill.height).coerceAtLeast(0))
        try {
            windowManager.updateViewLayout(pill, params)
        } catch (_: IllegalArgumentException) {
            // View already detached
        }
    }

    override fun onDragFinished() {
        // Coordinates are already clamped during drag; nothing extra needed.
    }

    // --- Setup & Teardown ---

    private fun startForegroundWithProjectionType() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjectionPipeline(resultCode: Int, resultData: Intent) {
        cleanupProjectionOnly()
        readScreenMetrics()
        setupOverlays()

        // 1. Obtain MediaProjection (startForeground() has already been called).
        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: SecurityException) {
            Toast.makeText(this, getString(R.string.error_projection_denied), Toast.LENGTH_LONG).show()
            stopSelfCleanly()
            return
        }

        if (projection == null) {
            stopSelfCleanly()
            return
        }
        mediaProjection = projection

        // 2. Android 14/15 requirement: registerCallback() BEFORE createVirtualDisplay()!
        projection.registerCallback(projectionCallback, mainHandler)

        // 3. Setup ImageReader + dedicated background HandlerThread.
        val thread = HandlerThread("MangaCaptureThread").apply { start() }
        val handler = Handler(thread.looper)
        imageThread = thread
        imageHandler = handler

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )
        reader.setOnImageAvailableListener({ r -> onFrameAvailable(r) }, handler)
        imageReader = reader

        // 4. Create VirtualDisplay targeting the ImageReader surface.
        virtualDisplay = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            captureWidth,
            captureHeight,
            captureDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        _isRunning.value = true
        state = if (autoTranslateEnabled) CaptureState.CAPTURING else CaptureState.IDLE_DISPLAYING
        manualScanRequested = autoTranslateEnabled
        pillView?.updateStatus(FloatingPillView.PillStatus.IDLE)

        if (autoTranslateEnabled) {
            triggerImmediateCleanCapture()
        }
    }

    private fun readScreenMetrics() {
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = windowManager.currentWindowMetrics
            val bounds = windowMetrics.bounds
            captureWidth = bounds.width().coerceAtLeast(1)
            captureHeight = bounds.height().coerceAtLeast(1)
            captureDensityDpi = resources.configuration.densityDpi

            val insets = windowMetrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.statusBars() or
                    android.view.WindowInsets.Type.navigationBars() or
                    android.view.WindowInsets.Type.displayCutout()
            )
            captureInsetTopPx = insets.top.coerceAtLeast(0)
            captureInsetBottomPx = insets.bottom.coerceAtLeast(0)
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            captureWidth = metrics.widthPixels.coerceAtLeast(1)
            captureHeight = metrics.heightPixels.coerceAtLeast(1)
            captureDensityDpi = metrics.densityDpi

            captureInsetTopPx = getSystemDimenPx("status_bar_height")
            captureInsetBottomPx = getSystemDimenPx("navigation_bar_height")
        }
    }

    private fun getSystemDimenPx(name: String): Int {
        val resId = resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 0
    }

    private fun setupOverlays() {
        if (overlayView == null) {
            val view = BubbleOverlayView(this).apply {
                setStyle(prefs.bubbleStyle)
                setRotateVerticalBubbles(prefs.rotateVerticalBubbles)
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = 1.0f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            windowManager.addView(view, params)
            overlayView = view
        }

        if (pillView == null) {
            val pill = FloatingPillView(this, this).apply {
                updateAutoState(autoTranslateEnabled)
                updateOnlineModeState(prefs.translationMode != TranslationMode.OFFLINE_MLKIT)
                updateVisibilityState(userOverlaysVisible)
                updateStatus(FloatingPillView.PillStatus.IDLE)
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (captureWidth - (265 * resources.displayMetrics.density).toInt()).coerceAtLeast(16)
                y = (captureHeight * 0.16f).toInt().coerceAtLeast(80)
            }
            windowManager.addView(pill, params)
            pillView = pill
            pillParams = params
        }
    }

    // --- Capture, Diffing & State Machine ---

    private fun onFrameAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return

        val nowMs = System.currentTimeMillis()
        // Throttle frame diffing to ~12 fps so CPU & battery stay low while reading manga.
        if (!manualScanRequested && state != CaptureState.CAPTURING && nowMs - lastFrameCheckMs < FRAME_CHECK_INTERVAL_MS) {
            image.close()
            return
        }
        lastFrameCheckMs = nowMs

        val newBmp = imageToBitmap(image)
        image.close()
        if (newBmp == null) return

        mainHandler.post {
            processCapturedBitmap(newBmp)
        }
    }

    private fun processCapturedBitmap(newBmp: Bitmap) {
        if (newBmp.isRecycled) return

        // Handle clean capture after overlays have been hidden (or manual scan fallback).
        if (state == CaptureState.CAPTURING) {
            manualScanRequested = false
            replaceLastRawBitmap(newBmp)
            val clean = lastRawBitmap
            if (clean != null && !clean.isRecycled) {
                baselineGrid = diffDetector.toGrayscaleGrid(clean)
                lastMotionGrid = baselineGrid
                runTranslationPipeline(clean)
            } else if (!newBmp.isRecycled) {
                newBmp.recycle()
            }
            return
        }

        if (manualScanRequested && overlayView?.visibility != View.VISIBLE) {
            manualScanRequested = false
            val clean = if (newBmp !== lastRawBitmap) newBmp else lastRawBitmap
            if (clean != null && !clean.isRecycled) {
                if (clean !== lastRawBitmap) {
                    replaceLastRawBitmap(clean)
                }
                baselineGrid = diffDetector.toGrayscaleGrid(clean)
                lastMotionGrid = baselineGrid
                runTranslationPipeline(clean)
            } else if (!newBmp.isRecycled) {
                newBmp.recycle()
            }
            return
        }

        if (!autoTranslateEnabled || !userOverlaysVisible || state == CaptureState.HIDDEN) {
            newBmp.recycle()
            return
        }

        val currentGrid = diffDetector.toGrayscaleGrid(newBmp)
        val sensitivity = prefs.scrollSensitivity

        // Build exclusion mask covering drawn English bubbles and floating control pill.
        val exclusions = buildExclusionRects()
        val mask = diffDetector.buildMask(captureWidth, captureHeight, exclusions)

        when (state) {
            CaptureState.IDLE_DISPLAYING -> {
                val base = baselineGrid
                if (base == null) {
                    baselineGrid = currentGrid
                    lastMotionGrid = currentGrid
                    // Do NOT store overlaid frame in lastRawBitmap; recycle newBmp to keep lastRawBitmap clean!
                    newBmp.recycle()
                    return
                }

                val diff = diffDetector.compare(base, currentGrid, mask, sensitivity)
                if (diff.isSignificantChange) {
                    // Scrolling started: hide old bubbles immediately so they don't lag behind artwork.
                    hideOverlaysForScroll()
                    lastMotionGrid = currentGrid
                    state = CaptureState.SCROLLING
                    pillView?.updateStatus(FloatingPillView.PillStatus.SCROLLING)
                    scheduleSettleCapture()
                }

                // Recycle newBmp in IDLE_DISPLAYING so lastRawBitmap stays overlay-free!
                newBmp.recycle()
            }

            CaptureState.SCROLLING, CaptureState.SETTLING -> {
                val prev = lastMotionGrid
                if (prev != null) {
                    val motion = diffDetector.compare(prev, currentGrid, mask, sensitivity)
                    if (motion.isSignificantChange) {
                        lastMotionGrid = currentGrid
                        state = CaptureState.SCROLLING
                        scheduleSettleCapture()
                    }
                } else {
                    lastMotionGrid = currentGrid
                }
                replaceLastRawBitmap(newBmp)
            }

            CaptureState.TRANSLATING -> {
                val prev = lastMotionGrid ?: baselineGrid
                if (prev != null) {
                    val motion = diffDetector.compare(prev, currentGrid, mask, sensitivity)
                    if (motion.isSignificantChange) {
                        // User resumed scrolling while translating — cancel stale job & re-enter SCROLLING.
                        translateJob?.cancel()
                        hideOverlaysForScroll()
                        lastMotionGrid = currentGrid
                        state = CaptureState.SCROLLING
                        pillView?.updateStatus(FloatingPillView.PillStatus.SCROLLING)
                        scheduleSettleCapture()
                        replaceLastRawBitmap(newBmp)
                        return
                    }
                }
                newBmp.recycle()
            }

            CaptureState.CAPTURING, CaptureState.HIDDEN -> {
                newBmp.recycle()
            }
        }
    }

    private fun hideOverlaysForScroll() {
        overlayView?.clearBubbles()
        activeBubbleExclusionRects = emptyList()
    }

    private fun scheduleSettleCapture() {
        settleJob?.cancel()
        val delayMs = prefs.settleDelayMs
        settleJob = serviceScope.launch {
            delay(delayMs)
            if (!autoTranslateEnabled || !userOverlaysVisible) return@launch
            state = CaptureState.SETTLING
            // Hide both bubble overlay and floating pill briefly so neither blocks OCR.
            hideOverlaysForScroll()
            overlayView?.visibility = View.INVISIBLE
            pillView?.visibility = View.INVISIBLE
            delay(OVERLAY_HIDE_SETTLE_MS)
            state = CaptureState.CAPTURING
        }
    }

    private fun triggerImmediateCleanCapture() {
        settleJob?.cancel()
        translateJob?.cancel()
        hideOverlaysForScroll()
        overlayView?.visibility = View.INVISIBLE
        pillView?.visibility = View.INVISIBLE
        pillView?.updateStatus(FloatingPillView.PillStatus.TRANSLATING)
        serviceScope.launch {
            delay(OVERLAY_HIDE_SETTLE_MS)
            state = CaptureState.CAPTURING
        }
    }

    private fun runTranslationPipeline(clean: Bitmap) {
        // Restore floating pill immediately now that the clean raw frame has been grabbed.
        pillView?.visibility = View.VISIBLE

        if (clean.isRecycled) {
            overlayView?.visibility = View.VISIBLE
            state = CaptureState.IDLE_DISPLAYING
            pillView?.updateStatus(FloatingPillView.PillStatus.IDLE)
            return
        }

        // Only update lastRawBitmap if clean is a distinct bitmap reference.
        if (clean !== lastRawBitmap) {
            replaceLastRawBitmap(clean)
        }

        // Copy bitmap for safe off-main-thread OCR even if lastRawBitmap is later recycled/replaced.
        val workBitmap = try {
            clean.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: OutOfMemoryError) {
            overlayView?.visibility = View.VISIBLE
            state = CaptureState.IDLE_DISPLAYING
            pillView?.updateStatus(FloatingPillView.PillStatus.ERROR)
            return
        }

        state = CaptureState.TRANSLATING
        pillView?.updateStatus(FloatingPillView.PillStatus.TRANSLATING)

        translateJob?.cancel()
        translateJob = serviceScope.launch {
            try {
                val bubbles = ocrEngine.recognizeBubbles(
                    bitmap = workBitmap,
                    excludeTopPx = captureInsetTopPx,
                    excludeBottomPx = captureInsetBottomPx
                )
                if (bubbles.isEmpty()) {
                    overlayView?.clearBubbles()
                    activeBubbleExclusionRects = emptyList()
                    overlayView?.visibility = if (userOverlaysVisible) View.VISIBLE else View.INVISIBLE
                    state = if (userOverlaysVisible) CaptureState.IDLE_DISPLAYING else CaptureState.HIDDEN
                    pillView?.updateStatus(
                        if (userOverlaysVisible) FloatingPillView.PillStatus.IDLE else FloatingPillView.PillStatus.HIDDEN
                    )
                    return@launch
                }

                val translations = withContext(Dispatchers.IO) {
                    translationEngine.translateBatch(bubbles.map { it.japaneseText })
                }

                val translatedBubbles = bubbles.mapIndexedNotNull { index, merged ->
                    val eng = translations.getOrNull(index)?.trim().orEmpty()
                    if (eng.isEmpty()) null
                    else TranslatedBubble(
                        sourceBox = merged.box,
                        englishText = eng,
                        isVerticalSource = merged.isVertical
                    )
                }

                if (userOverlaysVisible) {
                    overlayView?.setStyle(prefs.bubbleStyle)
                    overlayView?.setRotateVerticalBubbles(prefs.rotateVerticalBubbles)
                    overlayView?.setBubbles(translatedBubbles)
                    overlayView?.visibility = View.VISIBLE
                    overlayView?.post {
                        activeBubbleExclusionRects = overlayView?.getExclusionRects().orEmpty()
                    }
                    state = CaptureState.IDLE_DISPLAYING
                    pillView?.updateStatus(FloatingPillView.PillStatus.IDLE)
                } else {
                    state = CaptureState.HIDDEN
                    pillView?.updateStatus(FloatingPillView.PillStatus.HIDDEN)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                overlayView?.visibility = if (userOverlaysVisible) View.VISIBLE else View.INVISIBLE
                state = if (userOverlaysVisible) CaptureState.IDLE_DISPLAYING else CaptureState.HIDDEN
                pillView?.updateStatus(FloatingPillView.PillStatus.ERROR)
                Toast.makeText(
                    this@ScreenTranslateService,
                    e.localizedMessage ?: getString(R.string.error_translate_failed),
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                if (!workBitmap.isRecycled) {
                    workBitmap.recycle()
                }
            }
        }
    }

    private fun replaceLastRawBitmap(newBitmap: Bitmap) {
        val previous = lastRawBitmap
        if (newBitmap === previous) return
        lastRawBitmap = newBitmap
        if (previous != null && !previous.isRecycled) {
            previous.recycle()
        }
    }

    private fun buildExclusionRects(): List<TextRect> {
        val list = ArrayList<TextRect>(activeBubbleExclusionRects.size + 1)
        list.addAll(activeBubbleExclusionRects)
        pillView?.getExclusionRect()?.let { list.add(it) }
        return list
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val plane = planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null

        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        return try {
            val paddedBitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            paddedBitmap.copyPixelsFromBuffer(buffer)
            if (paddedWidth == image.width) {
                paddedBitmap
            } else {
                val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height)
                paddedBitmap.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun stopSelfCleanly() {
        cleanupResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupProjectionOnly() {
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        mediaProjection?.let { projection ->
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            projection.stop()
        }
        mediaProjection = null

        imageThread?.quitSafely()
        imageThread = null
        imageHandler = null
    }

    private fun cleanupResources() {
        settleJob?.cancel()
        translateJob?.cancel()
        serviceScope.cancel()
        cleanupProjectionOnly()

        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        overlayView = null

        pillView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        pillView = null
        pillParams = null

        lastRawBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        lastRawBitmap = null

        ocrEngine.close()
        translationEngine.close()
        _isRunning.value = false
    }

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenTranslateService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_translate_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, getString(R.string.action_stop), stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.mangalivetranslate.action.START"
        const val ACTION_STOP = "com.mangalivetranslate.action.STOP"
        const val ACTION_REFRESH_SETTINGS = "com.mangalivetranslate.action.REFRESH_SETTINGS"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "manga_live_translate_channel"
        private const val NOTIFICATION_ID = 1001
        private const val VIRTUAL_DISPLAY_NAME = "MangaLiveTranslateDisplay"
        private const val FRAME_CHECK_INTERVAL_MS = 80L
        private const val OVERLAY_HIDE_SETTLE_MS = 65L

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
