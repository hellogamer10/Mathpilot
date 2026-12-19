package com.example.scanner

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.MathPilotApp
import com.example.R
import com.example.data.AppSettings
import com.example.knowledge.ApiUsageTracker
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.QuizSolverCoordinator
import com.example.math.ProblemSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service managing user-consented [MediaProjection] screen capture,
 * configurable interval OCR scanning, MainQuestionDetector + fingerprint deduplication,
 * synchronized Online/Offline toggle cancellation, automatic answer selection
 * via [MathPilotAccessibilityService], and the compact floating overlay.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var app: MathPilotApp
    private val frameProcessor = FrameOcrProcessor()
    private val analysisController = ScreenAnalysisController()
    private var overlayController: FloatingOverlayController? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var scanLoopJob: Job? = null
    private var activeSolveJob: Job? = null
    private var settingsJob: Job? = null
    private var snapshotJob: Job? = null
    private var diagnosticsJob: Job? = null

    private var currentSettings = AppSettings()
    private var isPaused = false
    private var isScanInProgress = false
    private var captureWidth = 720
    private var captureHeight = 1280
    private var displayWidth = 720
    private var displayHeight = 1280
    private var captureDensityDpi = 320

    private var lastSavedSolutionKey: String? = null
    private var lastTapSignature: String? = null
    private var lastTapAtMillis: Long = 0L
    private var pendingAutoClickRetries: Int = 0
    private var pendingForceScan: Boolean = false
    private var lastOcrOutput: OcrExtractionOutput? = null
    private var selectionOverlayView: SelectionOverlayView? = null
    private var selectionOverlayAttached: Boolean = false
    private var selectionJob: Job? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopAllAndFinish()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) {
                mainHandler.post {
                    // Always keep physical displayWidth/displayHeight authoritative for tap coordinates;
                    // only resize the MediaProjection capture surface.
                    val metrics = computeDisplayMetrics()
                    displayWidth = metrics.rawWidth
                    displayHeight = metrics.rawHeight
                    resizeCaptureSurface(width, height)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as MathPilotApp
        SelectionZoneManager.attach(this)
        ApiUsageTracker.attach(this)
        ensureNotificationChannel()

        overlayController = FloatingOverlayController(
            context = this,
            onScanNow = { triggerSingleScan(forceScan = true, forceFresh = false) },
            onTogglePause = { togglePause() },
            onToggleOnlineOffline = { toggleOnlineOfflineMode() },
            onSelectAreaPressed = { handleSelectAreaButtonPress() },
            onEditAreaPressed = {
                SelectionZoneManager.enterEditMode()
                syncSelectionOverlayWindow()
            },
            onRetryFailed = { triggerSingleScan(forceScan = true, forceFresh = true) },
            onCloseOverlay = { stopAllAndFinish() }
        )

        selectionJob = serviceScope.launch {
            SelectionController.activeZone.collectLatest { zone ->
                app.scannerSessionRepository.updateSelectionMode(zone?.mode ?: SelectionMode.NONE)
                frameProcessor.resetDeduplication()
                SelectionController.snapshot(DisplayBoundsProvider.getScreenMetrics(this@ScreenCaptureService))
                syncSelectionOverlayWindow()
            }
        }

        diagnosticsJob = serviceScope.launch {
            CoordinateDiagnosticsState.state.collectLatest { diag ->
                selectionOverlayView?.updateDiagnostics(diag)
                if (diag.enabled && selectionOverlayView == null && mediaProjection != null) {
                    syncSelectionOverlayWindow()
                }
            }
        }

        settingsJob = serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                val intervalChanged = currentSettings.scanIntervalSeconds != settings.scanIntervalSeconds
                val modeChanged = currentSettings.offlineOnlyMode != settings.offlineOnlyMode
                val diagChanged = currentSettings.coordinateDiagnosticsEnabled != settings.coordinateDiagnosticsEnabled
                currentSettings = settings
                app.aiProviderManager.refreshStates(settings)
                if (diagChanged || CoordinateDiagnosticsState.enabled.value != settings.coordinateDiagnosticsEnabled) {
                    CoordinateDiagnosticsState.setEnabled(settings.coordinateDiagnosticsEnabled)
                }

                val connected = NetworkConnectivityMonitor.isConnected(this@ScreenCaptureService)
                app.scannerSessionRepository.setModeAndConnectivity(settings.offlineOnlyMode, connected)

                if (modeChanged) {
                    activeSolveJob?.cancel()
                    activeSolveJob = null
                    frameProcessor.resetDeduplication()
                }

                overlayController?.setHapticsEnabled(settings.hapticFeedbackEnabled)
                if (settings.overlayEnabled && mediaProjection != null) {
                    val shown = overlayController?.show() == true
                    app.scannerSessionRepository.setOverlayVisible(shown)
                    syncSelectionOverlayWindow()
                } else if (!settings.overlayEnabled) {
                    overlayController?.hide()
                    removeSelectionOverlayWindow()
                    app.scannerSessionRepository.setOverlayVisible(false)
                } else if (diagChanged) {
                    syncSelectionOverlayWindow()
                }
                if (intervalChanged && mediaProjection != null && !isPaused) {
                    restartPeriodicLoop()
                    updateNotification()
                }
            }
        }

        snapshotJob = serviceScope.launch {
            app.scannerSessionRepository.snapshot.collectLatest { snap ->
                overlayController?.updateState(snap)
            }
        }
    }

    private fun handleSelectAreaButtonPress() {
        val outcome = SelectionZoneManager.onSelectAreaButtonPressed()
        when (outcome) {
            SelectButtonPressOutcome.OpenDrawMode -> {
                syncSelectionOverlayWindow()
                android.widget.Toast.makeText(
                    this,
                    "Draw one rectangle, then pick Permanent (Green) or Temporary (Red).",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            is SelectButtonPressOutcome.FirstPressArmed -> {
                android.widget.Toast.makeText(
                    this,
                    "Press Area again to clear ${outcome.mode.displayLabel} zone.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            is SelectButtonPressOutcome.ClearedZone -> {
                syncSelectionOverlayWindow()
                android.widget.Toast.makeText(
                    this,
                    "${outcome.previousMode.displayLabel} area cleared.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun syncSelectionOverlayWindow() {
        val zone = SelectionController.getCurrentZone()
        val drawMode = SelectionController.isDrawModeActive.value
        val editMode = SelectionController.isEditModeActive.value
        val diagEnabled = CoordinateDiagnosticsState.enabled.value
        val shouldShow = (zone != null || drawMode || editMode || diagEnabled) &&
            currentSettings.overlayEnabled &&
            android.provider.Settings.canDrawOverlays(this)

        if (!shouldShow) {
            removeSelectionOverlayWindow()
            return
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val interactive = drawMode || editMode
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val flags = if (interactive) baseFlags else (baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val existing = selectionOverlayView
        val newlyAdded: Boolean
        if (existing == null) {
            val created = SelectionOverlayView(
                context = this,
                onModeChosen = { rect, sw, sh, mode ->
                    val currentFp = app.scannerSessionRepository.snapshot.value.latestResult?.fingerprint
                    SelectionController.setSelectionFromScreenRect(rect, sw, sh, mode, currentFp)
                    frameProcessor.resetDeduplication()
                    syncSelectionOverlayWindow()
                },
                onEditSaved = { rect, sw, sh ->
                    SelectionController.updateSelectionRect(rect, sw, sh)
                    SelectionController.exitInteractiveModes()
                    frameProcessor.resetDeduplication()
                    syncSelectionOverlayWindow()
                },
                onCancelled = {
                    SelectionController.exitInteractiveModes()
                    syncSelectionOverlayWindow()
                }
            )
            created.updateState(zone, drawMode, editMode)
            created.updateDiagnostics(CoordinateDiagnosticsState.state.value)
            selectionOverlayView = created
            selectionOverlayAttached = runCatching { wm.addView(created, lp); true }.getOrDefault(false)
            newlyAdded = selectionOverlayAttached
        } else {
            existing.updateState(zone, drawMode, editMode)
            existing.updateDiagnostics(CoordinateDiagnosticsState.state.value)
            if (selectionOverlayAttached) {
                runCatching { wm.updateViewLayout(existing, lp) }
                newlyAdded = false
            } else {
                selectionOverlayAttached = runCatching { wm.addView(existing, lp); true }.getOrDefault(false)
                newlyAdded = selectionOverlayAttached
            }
        }

        // CRITICAL Z-ORDER FIX:
        // Whenever the selection/diagnostics window is added above the floating bar window,
        // re-raise the interactive FloatingOverlayController strictly on TOP so taps on the
        // bar buttons are never intercepted or obscured by a full-screen window above them.
        if (newlyAdded && !interactive) {
            overlayController?.bringToFrontInWindowManager()
        }
    }

    private fun removeSelectionOverlayWindow() {
        val view = selectionOverlayView ?: return
        if (selectionOverlayAttached) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            runCatching { wm.removeView(view) }
        }
        selectionOverlayAttached = false
        selectionOverlayView = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    beginForegroundWithProjection(resultCode, resultData)
                } else {
                    app.scannerSessionRepository.publishFailure("Screen capture permission was not granted.")
                    stopSelf()
                }
            }
            ACTION_SCAN_NOW -> triggerSingleScan(forceScan = true, forceFresh = true)
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_OFFLINE_ONLINE -> toggleOnlineOfflineMode()
            ACTION_SHOW_OVERLAY -> {
                val shown = overlayController?.show() == true
                app.scannerSessionRepository.setOverlayVisible(shown)
            }
            ACTION_HIDE_OVERLAY -> {
                overlayController?.hide()
                app.scannerSessionRepository.setOverlayVisible(false)
            }
            ACTION_STOP -> stopAllAndFinish()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayController?.clampPositionToScreen()
        syncSelectionOverlayWindow()
        if (mediaProjection != null) {
            val metrics = computeDisplayMetrics()
            displayWidth = metrics.rawWidth
            displayHeight = metrics.rawHeight
            if (metrics.captureWidth != captureWidth || metrics.captureHeight != captureHeight) {
                captureDensityDpi = metrics.densityDpi
                resizeCaptureSurface(metrics.rawWidth, metrics.rawHeight)
            }
        }
    }

    @Deprecated("Deprecated in Android API, retained for low-RAM devices")
    override fun onLowMemory() {
        super.onLowMemory()
        lastOcrOutput = null
        frameProcessor.release()
        app.scannerSessionRepository.trimTransientState()
    }

    private fun toggleOnlineOfflineMode() {
        val nextOffline = !currentSettings.offlineOnlyMode
        currentSettings = currentSettings.copy(offlineOnlyMode = nextOffline)
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_MODE_TOGGLE,
            "SERVICE_ACTION",
            consumed = true,
            detail = "nextOffline=$nextOffline"
        )
        activeSolveJob?.cancel()
        activeSolveJob = null
        frameProcessor.resetDeduplication()
        val connected = NetworkConnectivityMonitor.isConnected(this)
        app.scannerSessionRepository.setModeAndConnectivity(nextOffline, connected)
        serviceScope.launch {
            app.settingsRepository.setOfflineOnlyMode(nextOffline)
        }
    }

    private fun beginForegroundWithProjection(resultCode: Int, resultData: Intent) {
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

        releaseCaptureResources()
        lastSavedSolutionKey = null
        lastTapSignature = null
        lastTapAtMillis = 0L
        pendingAutoClickRetries = 0
        frameProcessor.resetDeduplication()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            app.scannerSessionRepository.publishFailure("Unable to initialize MediaProjection.")
            stopAllAndFinish()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val metrics = computeDisplayMetrics()
        displayWidth = metrics.rawWidth
        displayHeight = metrics.rawHeight
        captureWidth = metrics.captureWidth
        captureHeight = metrics.captureHeight
        captureDensityDpi = metrics.densityDpi
        setupVirtualDisplay(projection, captureWidth, captureHeight, captureDensityDpi)

        isPaused = false
        app.scannerSessionRepository.setCaptureActive(active = true, paused = false)

        if (currentSettings.overlayEnabled) {
            val shown = overlayController?.show() == true
            app.scannerSessionRepository.setOverlayVisible(shown)
        }

        restartPeriodicLoop(initialDelayMs = 800L, forceFirst = true)
    }

    private fun setupVirtualDisplay(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        imageReader?.close()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "QuizPilotCapture",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
    }

    private fun resizeCaptureSurface(rawWidth: Int, rawHeight: Int) {
        val projection = mediaProjection ?: return
        val (boundedW, boundedH) = boundResolution(rawWidth, rawHeight)
        if (boundedW == captureWidth && boundedH == captureHeight) return
        captureWidth = boundedW
        captureHeight = boundedH

        virtualDisplay?.release()
        virtualDisplay = null
        setupVirtualDisplay(projection, boundedW, boundedH, captureDensityDpi)
        frameProcessor.resetDeduplication()
    }

    private data class DisplaySizeMetrics(
        val rawWidth: Int,
        val rawHeight: Int,
        val captureWidth: Int,
        val captureHeight: Int,
        val densityDpi: Int
    )

    private fun computeDisplayMetrics(): DisplaySizeMetrics {
        val snap = DisplayBoundsProvider.getScreenMetrics(this)
        val (bw, bh) = boundResolution(snap.rawWidthPx, snap.rawHeightPx)
        CoordinateDiagnosticsState.updateScreenMetrics(
            snap.copy(captureWidthPx = bw, captureHeightPx = bh)
        )
        return DisplaySizeMetrics(snap.rawWidthPx, snap.rawHeightPx, bw, bh, snap.densityDpi)
    }

    private fun boundResolution(w: Int, h: Int): Pair<Int, Int> {
        val maxDim = maxOf(w, h)
        val cap = FrameOcrProcessor.MAX_CAPTURE_EDGE_PX
        if (maxDim <= cap) return w.coerceAtLeast(1) to h.coerceAtLeast(1)
        val scale = cap.toFloat() / maxDim.toFloat()
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    private fun restartPeriodicLoop(initialDelayMs: Long = 550L, forceFirst: Boolean = false) {
        scanLoopJob?.cancel()
        scanLoopJob = serviceScope.launch {
            delay(initialDelayMs)
            var nextForce = forceFirst
            while (isActive && !isPaused && mediaProjection != null) {
                val restartImmediatelyFromStart = performScanCycle(forceScan = nextForce, forceFresh = false)
                nextForce = restartImmediatelyFromStart
                val waitMs = if (restartImmediatelyFromStart) {
                    550L
                } else {
                    currentSettings.scanIntervalSeconds * 1000L
                }
                delay(waitMs)
            }
        }
    }

    private fun triggerSingleScan(forceScan: Boolean, forceFresh: Boolean) {
        if (mediaProjection == null) {
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_SCAN_NOW,
                "ACTION_SKIPPED",
                consumed = true,
                detail = "mediaProjection=null"
            )
            app.scannerSessionRepository.updateStatus(
                ScannerStatus.READY,
                "Tap Start Scanning to grant screen capture permission."
            )
            return
        }
        if (isScanInProgress) {
            pendingForceScan = true
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_SCAN_NOW,
                "ACTION_QUEUED",
                consumed = true,
                detail = "scan_in_progress"
            )
            return
        }
        serviceScope.launch {
            if (forceFresh) {
                frameProcessor.resetDeduplication()
            }
            val restartFromStart = performScanCycle(forceScan = forceScan, forceFresh = forceFresh)
            if (restartFromStart && !isPaused) {
                restartPeriodicLoop(initialDelayMs = 550L, forceFirst = true)
            }
        }
    }

    private suspend fun performScanCycle(forceScan: Boolean, forceFresh: Boolean): Boolean {
        val reader = imageReader ?: run {
            if (forceScan) {
                OverlayTouchDiagnostics.record(
                    FloatingOverlayController.CTRL_SCAN_NOW,
                    "ACTION_SKIPPED",
                    consumed = true,
                    detail = "imageReader=null"
                )
            }
            return false
        }
        if (isPaused && !forceScan) return false
        if (isScanInProgress) {
            if (forceScan) pendingForceScan = true
            return false
        }

        // Keep live connectivity status synced
        val connected = NetworkConnectivityMonitor.isConnected(this)
        app.scannerSessionRepository.setModeAndConnectivity(currentSettings.offlineOnlyMode, connected)

        // Do not scan QuizPilot's own UI while the user is looking at QuizPilot
        if (app.scannerSessionRepository.isAppInForeground && !forceScan) {
            app.scannerSessionRepository.updateStatus(
                ScannerStatus.SCANNING,
                "Switch to another app to scan math or quiz questions on screen."
            )
            return false
        }

        if (forceScan) {
            app.scannerSessionRepository.updateStatus(ScannerStatus.RECOGNISING)
        }

        var image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }
        if (image == null && forceScan) {
            repeat(2) {
                delay(65L)
                image = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (image != null) return@repeat
            }
        }
        val activeZone = SelectionController.getCurrentZone()
        val screenMetrics = DisplayBoundsProvider.getScreenMetrics(this, captureWidth, captureHeight)
        SelectionController.snapshot(screenMetrics)

        // Reuse the last captured frame on static quiz screens when the user taps Scan Now.
        // Moving the overlay NEVER invalidates a cached screen frame because overlay position
        // and OCR selection coordinates are completely independent.
        val canReuseCachedFrame = image == null && forceScan && lastOcrOutput != null
        val cachedFallback = if (canReuseCachedFrame) lastOcrOutput else null
        if (image == null && cachedFallback == null) {
            if (forceScan) {
                OverlayTouchDiagnostics.record(
                    FloatingOverlayController.CTRL_SCAN_NOW,
                    "ACTION_SKIPPED",
                    consumed = true,
                    detail = "no_image_available"
                )
                app.scannerSessionRepository.updateStatus(
                    if (isPaused) ScannerStatus.PAUSED else ScannerStatus.SCANNING,
                    "Waiting for fresh screen frame..."
                )
            }
            return false
        }

        isScanInProgress = true
        try {
            if (!forceScan) {
                app.scannerSessionRepository.updateStatus(ScannerStatus.RECOGNISING)
            }
            val ocrOutput = if (image != null) {
                val activeImage = image
                val overlaySnapshot = OverlayBoundsSnapshot(
                    rootBoundsScreen = overlayController?.getOverlayBoundsOnScreen(),
                    visibleRectsScreen = overlayController?.getOverlayVisibleRectsOnScreen().orEmpty(),
                    isVisible = overlayController?.rootContainer != null
                )
                val overlayBitmapRects = analysisController.mapOverlayScreenRectsToBitmap(
                    overlayBounds = overlaySnapshot,
                    bitmapWidth = captureWidth,
                    bitmapHeight = captureHeight,
                    metrics = screenMetrics
                )

                val fresh = withContext(Dispatchers.Default) {
                    frameProcessor.processImage(
                        image = activeImage,
                        forceScan = forceScan,
                        overlayRectsInBitmap = overlayBitmapRects,
                        selectionZone = activeZone
                    )
                }
                if (!fresh.skippedDuplicate) {
                    lastOcrOutput = fresh
                }
                fresh
            } else {
                cachedFallback!!.copy(skippedDuplicate = false)
            }

            if (ocrOutput.skippedDuplicate) {
                app.scannerSessionRepository.updateStatus(
                    if (isPaused) ScannerStatus.PAUSED else ScannerStatus.SCANNING
                )
                return false
            }

            app.scannerSessionRepository.updateOcrMetadata(
                confidence = ocrOutput.averageConfidence,
                warning = ocrOutput.mathValidationWarning,
                needsConfirmation = ocrOutput.needsUserConfirmation
            )

            // If user restricted OCR to a selection rectangle and NOTHING was found inside,
            // strictly show exact message "Answer not here" (NEVER silently fall back to full screen).
            if (activeZone != null && ocrOutput.lines.isEmpty()) {
                pendingAutoClickRetries = 0
                app.scannerSessionRepository.publishAnswerNotHere()
                return false
            }

            app.scannerSessionRepository.updateStatus(ScannerStatus.SOLVING)
            val settingsSnapshot = currentSettings
            val solveDispatcher = if (settingsSnapshot.offlineOnlyMode) Dispatchers.Default else Dispatchers.IO

            // Cancel obsolete in-flight solve before launching a new one
            activeSolveJob?.cancel()
            val outcome = coroutineScope {
                val deferred = async(solveDispatcher) {
                    QuizSolverCoordinator.solveFromOcrLines(
                        lines = ocrOutput.lines,
                        frameWidth = ocrOutput.bitmapWidth,
                        frameHeight = ocrOutput.bitmapHeight,
                        lineConfidences = ocrOutput.lineConfidences,
                        selectedSubjectOverride = settingsSnapshot.selectedSubject,
                        offlineOnlyMode = settingsSnapshot.offlineOnlyMode,
                        angleUnitDegrees = settingsSnapshot.angleUnitDegrees,
                        context = this@ScreenCaptureService,
                        settings = settingsSnapshot,
                        historyRepository = app.historyRepository,
                        aiProviderManager = app.aiProviderManager,
                        forceFresh = forceFresh,
                        respectSelectionBounds = activeZone != null,
                        selectionZoneKey = activeZone?.identityKey()
                    )
                }
                activeSolveJob = deferred
                try {
                    deferred.await()
                } finally {
                    if (activeSolveJob === deferred) activeSolveJob = null
                }
            }

            // Discard if mode switched while waiting
            if (settingsSnapshot.offlineOnlyMode != currentSettings.offlineOnlyMode) {
                return false
            }

            when (outcome) {
                is QuizSolverCoordinator.OcrSolveOutcome.Solved -> {
                    val best = outcome.candidates.firstOrNull() ?: return false
                    // Auto-reset Temporary (red) zone ONLY on a genuinely new question fingerprint.
                    // Permanent (green) zone never auto-resets.
                    val autoClearedTemp = SelectionZoneManager.onQuestionFingerprintDetected(best.solution.fingerprint)
                    if (autoClearedTemp) {
                        syncSelectionOverlayWindow()
                    }
                    val highlights = outcome.candidates.map { it.solution.interpretedExpression }
                    val a11yConnected = AccessibilityServiceState.isConnected.value
                    val hintIfNoA11y = if (currentSettings.autoSelectAnswerEnabled && !a11yConnected) {
                        "Enable \"QuizPilot Auto-Select\" in Accessibility settings to tap answers automatically."
                    } else {
                        null
                    }
                    app.scannerSessionRepository.publishSolution(best.solution, highlights, hintIfNoA11y)

                    val solutionKey = "${best.solution.fingerprint ?: best.solution.interpretedExpression}=${best.solution.answer}"
                    if (currentSettings.saveHistoryEnabled && !best.solution.fromCache && solutionKey != lastSavedSolutionKey) {
                        lastSavedSolutionKey = solutionKey
                        app.historyRepository.saveSolution(best.solution)
                    }

                    if (currentSettings.autoSelectAnswerEnabled && a11yConnected) {
                        val freshOverlayRects = overlayController?.getOverlayVisibleRectsOnScreen().orEmpty()
                        val overlaySnap = OverlayBoundsSnapshot(
                            rootBoundsScreen = overlayController?.getOverlayBoundsOnScreen(),
                            visibleRectsScreen = freshOverlayRects,
                            isVisible = overlayController?.rootContainer != null
                        )
                        val metricsNow = computeDisplayMetrics()
                        val analysisMetrics = ScreenMetricsSnapshot(
                            rawWidthPx = metricsNow.rawWidth,
                            rawHeightPx = metricsNow.rawHeight,
                            captureWidthPx = ocrOutput.bitmapWidth,
                            captureHeightPx = ocrOutput.bitmapHeight,
                            density = resources.displayMetrics.density,
                            densityDpi = metricsNow.densityDpi
                        )
                        val match = withContext(Dispatchers.Default) {
                            analysisController.resolveAnswerTarget(
                                solution = best.solution,
                                questionBoxInBitmap = best.boundingBox,
                                tokens = ocrOutput.answerTokens,
                                bitmapWidth = ocrOutput.bitmapWidth,
                                bitmapHeight = ocrOutput.bitmapHeight,
                                metrics = analysisMetrics,
                                overlayBounds = overlaySnap
                            )
                        }

                        var selectedLabel: String? = null
                        if (match != null) {
                            val tapped = AccessibilityServiceState.tapAt(
                                screenX = match.screenX,
                                screenY = match.screenY,
                                overlayScreenRects = freshOverlayRects
                            )
                            if (tapped) {
                                lastTapSignature = "${best.solution.interpretedExpression}=>${match.screenX.toInt() / 24},${match.screenY.toInt() / 24}"
                                lastTapAtMillis = System.currentTimeMillis()
                                pendingAutoClickRetries = 0
                                selectedLabel = match.matchedText
                            }
                        }

                        val questionScreenRect = analysisController.mapBitmapRectToScreen(
                            bitmapRect = best.boundingBox,
                            bitmapWidth = ocrOutput.bitmapWidth,
                            bitmapHeight = ocrOutput.bitmapHeight,
                            metrics = analysisMetrics
                        )
                        if (selectedLabel == null) {
                            val nodeLabel = AccessibilityServiceState.findAndClickAnswerNode(
                                solution = best.solution,
                                questionScreenRect = questionScreenRect,
                                overlayScreenRects = freshOverlayRects
                            )
                            if (nodeLabel != null) {
                                lastTapSignature = "${best.solution.interpretedExpression}=>node:$nodeLabel"
                                lastTapAtMillis = System.currentTimeMillis()
                                pendingAutoClickRetries = 0
                                selectedLabel = nodeLabel
                            }
                        }

                        if (selectedLabel == null && pendingAutoClickRetries < 1) {
                            // Perform one bounded real fallback retry without re-running API calls.
                            pendingAutoClickRetries++
                            delay(120L)
                            val retryLabel = AccessibilityServiceState.findAndClickAnswerNode(
                                solution = best.solution,
                                questionScreenRect = questionScreenRect,
                                overlayScreenRects = overlayController?.getOverlayVisibleRectsOnScreen().orEmpty()
                            )
                            if (retryLabel != null) {
                                lastTapSignature = "${best.solution.interpretedExpression}=>retry:$retryLabel"
                                lastTapAtMillis = System.currentTimeMillis()
                                pendingAutoClickRetries = 0
                                selectedLabel = retryLabel
                            }
                        }

                        if (selectedLabel != null) {
                            pendingAutoClickRetries = 0
                            if (currentSettings.autoCalculateFromStart) {
                                lastSavedSolutionKey = null
                                frameProcessor.resetDeduplication()
                                app.scannerSessionRepository.resetForNextCalculation(selectedLabel)
                                return true
                            } else {
                                app.scannerSessionRepository.publishSelectedOnly(selectedLabel)
                            }
                        }
                    } else {
                        pendingAutoClickRetries = 0
                    }
                }
                is QuizSolverCoordinator.OcrSolveOutcome.Ambiguous -> {
                    pendingAutoClickRetries = 0
                    app.scannerSessionRepository.publishAmbiguousCandidates(outcome.candidates)
                }
                is QuizSolverCoordinator.OcrSolveOutcome.Failed -> {
                    pendingAutoClickRetries = 0
                    app.scannerSessionRepository.publishTypedFailure(outcome.failure)
                }
                QuizSolverCoordinator.OcrSolveOutcome.NoQuestion -> {
                    pendingAutoClickRetries = 0
                    if (activeZone != null) {
                        app.scannerSessionRepository.publishAnswerNotHere()
                    } else {
                        app.scannerSessionRepository.publishNoQuestionFound()
                    }
                }
            }
            return false
        } catch (_: CancellationException) {
            return false
        } catch (e: Exception) {
            app.scannerSessionRepository.publishFailure(
                app.secureKeyStore.redactSecrets(e.message ?: "Unable to process screen frame.")
            )
            return false
        } finally {
            isScanInProgress = false
            runCatching { image?.close() }
            if (pendingForceScan && mediaProjection != null) {
                pendingForceScan = false
                mainHandler.post {
                    if (mediaProjection != null) {
                        triggerSingleScan(forceScan = true, forceFresh = false)
                    }
                }
            }
        }
    }

    private fun togglePause() {
        setPaused(!isPaused)
    }

    private fun setPaused(paused: Boolean) {
        if (mediaProjection == null) {
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_PAUSE_RESUME,
                "ACTION_SKIPPED",
                consumed = true,
                detail = "mediaProjection=null"
            )
            return
        }
        isPaused = paused
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_PAUSE_RESUME,
            "SERVICE_ACTION",
            consumed = true,
            detail = "paused=$paused"
        )
        if (paused) {
            scanLoopJob?.cancel()
            scanLoopJob = null
            activeSolveJob?.cancel()
            activeSolveJob = null
            frameProcessor.release()
            app.scannerSessionRepository.setCaptureActive(active = true, paused = true)
        } else {
            frameProcessor.resetDeduplication()
            app.scannerSessionRepository.setCaptureActive(active = true, paused = false)
            restartPeriodicLoop(initialDelayMs = 500L, forceFirst = true)
        }
        updateNotification()
    }

    private fun stopAllAndFinish() {
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_CLOSE,
            "SERVICE_ACTION",
            consumed = true,
            detail = "stopAllAndFinish"
        )
        pendingForceScan = false
        scanLoopJob?.cancel()
        scanLoopJob = null
        activeSolveJob?.cancel()
        activeSolveJob = null
        overlayController?.hide()
        removeSelectionOverlayWindow()
        app.scannerSessionRepository.setOverlayVisible(false)
        releaseCaptureResources()
        frameProcessor.release()
        app.scannerSessionRepository.setCaptureActive(active = false, paused = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCaptureResources() {
        lastOcrOutput = null
        pendingForceScan = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.fgs_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (isPaused) {
            getString(R.string.fgs_notif_paused)
        } else {
            getString(R.string.fgs_notif_text, currentSettings.scanIntervalSeconds)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(getString(R.string.fgs_notif_title))
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                getString(if (isPaused) R.string.scanner_resume else R.string.scanner_pause),
                toggleIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.scanner_stop),
                stopIntent
            )
            .build()
    }

    override fun onDestroy() {
        scanLoopJob?.cancel()
        activeSolveJob?.cancel()
        settingsJob?.cancel()
        snapshotJob?.cancel()
        selectionJob?.cancel()
        diagnosticsJob?.cancel()
        overlayController?.hide()
        removeSelectionOverlayWindow()
        releaseCaptureResources()
        frameProcessor.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "mathpilot_scanner_channel"
        private const val NOTIFICATION_ID = 4091

        const val ACTION_START_CAPTURE = "com.example.scanner.ACTION_START_CAPTURE"
        const val ACTION_SCAN_NOW = "com.example.scanner.ACTION_SCAN_NOW"
        const val ACTION_PAUSE = "com.example.scanner.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.scanner.ACTION_RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.example.scanner.ACTION_TOGGLE_PAUSE"
        const val ACTION_TOGGLE_OFFLINE_ONLINE = "com.example.scanner.ACTION_TOGGLE_OFFLINE_ONLINE"
        const val ACTION_SHOW_OVERLAY = "com.example.scanner.ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.example.scanner.ACTION_HIDE_OVERLAY"
        const val ACTION_STOP = "com.example.scanner.ACTION_STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        fun startCaptureIntent(context: Context, resultCode: Int, data: Intent): Intent {
            return Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_CAPTURE
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }

        fun controlIntent(context: Context, action: String): Intent {
            return Intent(context, ScreenCaptureService::class.java).apply {
                this.action = action
            }
        }
    }
}
