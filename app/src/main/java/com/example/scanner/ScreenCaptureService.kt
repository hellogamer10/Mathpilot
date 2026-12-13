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
import com.example.math.MathCandidateExtractor
import com.example.math.ProblemSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service managing user-consented [MediaProjection] screen capture,
 * configurable interval OCR scanning, resource cleanup, and the floating overlay.
 *
 * Compliant with Android 10 (API 29) through Android 16 (API 36), including:
 * - Android 14+ foregroundServiceType="mediaProjection" startForeground ordering.
 * - Mandatory [MediaProjection.Callback] registration before creating VirtualDisplay.
 * - [MediaProjection.Callback.onStop] and [onCapturedContentResize] resource lifecycle handling.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var app: MathPilotApp
    private val frameProcessor = FrameOcrProcessor()
    private var overlayController: FloatingOverlayController? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var scanLoopJob: Job? = null
    private var settingsJob: Job? = null
    private var snapshotJob: Job? = null

    private var currentSettings = AppSettings()
    private var isPaused = false
    private var captureWidth = 720
    private var captureHeight = 1280
    private var captureDensityDpi = 320

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // System or user stopped projection via status bar chip or lock screen
            mainHandler.post {
                stopAllAndFinish()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) {
                mainHandler.post {
                    resizeCaptureSurface(width, height)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as MathPilotApp
        ensureNotificationChannel()

        overlayController = FloatingOverlayController(
            context = this,
            onScanNow = { triggerSingleScan(forceScan = true) },
            onTogglePause = { togglePause() },
            onCloseOverlay = { stopAllAndFinish() }
        )

        settingsJob = serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                val intervalChanged = currentSettings.scanIntervalSeconds != settings.scanIntervalSeconds
                currentSettings = settings
                overlayController?.setHapticsEnabled(settings.hapticFeedbackEnabled)
                if (settings.overlayEnabled && mediaProjection != null) {
                    val shown = overlayController?.show() == true
                    app.scannerSessionRepository.setOverlayVisible(shown)
                } else if (!settings.overlayEnabled) {
                    overlayController?.hide()
                    app.scannerSessionRepository.setOverlayVisible(false)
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
            ACTION_SCAN_NOW -> triggerSingleScan(forceScan = true)
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_TOGGLE_PAUSE -> togglePause()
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
        if (mediaProjection != null) {
            val (w, h, dpi) = computeDisplayMetrics()
            if (w != captureWidth || h != captureHeight) {
                captureDensityDpi = dpi
                resizeCaptureSurface(w, h)
            }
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
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            app.scannerSessionRepository.publishFailure("Unable to initialize MediaProjection.")
            stopAllAndFinish()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val (w, h, dpi) = computeDisplayMetrics()
        captureWidth = w
        captureHeight = h
        captureDensityDpi = dpi
        setupVirtualDisplay(projection, w, h, dpi)

        isPaused = false
        app.scannerSessionRepository.setCaptureActive(active = true, paused = false)

        if (currentSettings.overlayEnabled) {
            val shown = overlayController?.show() == true
            app.scannerSessionRepository.setOverlayVisible(shown)
        }

        restartPeriodicLoop()
    }

    private fun setupVirtualDisplay(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        imageReader?.close()
        // maxImages = 2 keeps memory footprint minimal while allowing acquireLatestImage()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "MathPilotCapture",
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

    private fun computeDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = resources.displayMetrics.densityDpi
        val rawW: Int
        val rawH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels
            rawH = dm.heightPixels
        }
        val (bw, bh) = boundResolution(rawW, rawH)
        return Triple(bw, bh, densityDpi)
    }

    private fun boundResolution(w: Int, h: Int): Pair<Int, Int> {
        val maxDim = maxOf(w, h)
        if (maxDim <= 1280) return w.coerceAtLeast(1) to h.coerceAtLeast(1)
        val scale = 1280f / maxDim.toFloat()
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    private fun restartPeriodicLoop() {
        scanLoopJob?.cancel()
        scanLoopJob = serviceScope.launch {
            // Brief initial delay so user can switch back to their target app if needed
            delay(800L)
            while (isActive && !isPaused && mediaProjection != null) {
                performScanCycle(forceScan = false)
                delay(currentSettings.scanIntervalSeconds * 1000L)
            }
        }
    }

    private fun triggerSingleScan(forceScan: Boolean) {
        if (mediaProjection == null) {
            app.scannerSessionRepository.updateStatus(
                ScannerStatus.READY,
                "Tap Start Scanning to grant screen capture permission."
            )
            return
        }
        serviceScope.launch {
            performScanCycle(forceScan = forceScan)
        }
    }

    private suspend fun performScanCycle(forceScan: Boolean) {
        val reader = imageReader ?: return
        if (isPaused && !forceScan) return

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            app.scannerSessionRepository.updateStatus(ScannerStatus.RECOGNISING)
            val ocrOutput = withContext(Dispatchers.Default) {
                frameProcessor.processImage(image, forceScan = forceScan)
            }
            if (ocrOutput.skippedDuplicate) {
                app.scannerSessionRepository.updateStatus(
                    if (isPaused) ScannerStatus.PAUSED else ScannerStatus.SCANNING
                )
                return
            }

            app.scannerSessionRepository.updateStatus(ScannerStatus.SOLVING)
            val candidates = withContext(Dispatchers.Default) {
                MathCandidateExtractor.extractCandidates(ocrOutput.lines, ProblemSource.SCREEN_SCAN)
            }

            val best = candidates.firstOrNull()
            if (best != null) {
                val highlights = candidates.map { it.solution.interpretedExpression }
                app.scannerSessionRepository.publishSolution(best.solution, highlights)
                if (currentSettings.saveHistoryEnabled) {
                    app.historyRepository.saveSolution(best.solution)
                }
            } else {
                app.scannerSessionRepository.publishNoQuestionFound()
            }
        } catch (e: Exception) {
            app.scannerSessionRepository.publishFailure(
                e.message ?: "Unable to process screen frame."
            )
        } finally {
            runCatching { image.close() }
        }
    }

    private fun togglePause() {
        setPaused(!isPaused)
    }

    private fun setPaused(paused: Boolean) {
        if (mediaProjection == null) return
        isPaused = paused
        if (paused) {
            scanLoopJob?.cancel()
            scanLoopJob = null
            frameProcessor.release()
            app.scannerSessionRepository.setCaptureActive(active = true, paused = true)
        } else {
            app.scannerSessionRepository.setCaptureActive(active = true, paused = false)
            restartPeriodicLoop()
        }
        updateNotification()
    }

    private fun stopAllAndFinish() {
        scanLoopJob?.cancel()
        scanLoopJob = null
        overlayController?.hide()
        app.scannerSessionRepository.setOverlayVisible(false)
        releaseCaptureResources()
        frameProcessor.release()
        app.scannerSessionRepository.setCaptureActive(active = false, paused = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCaptureResources() {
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
        settingsJob?.cancel()
        snapshotJob?.cancel()
        overlayController?.hide()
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
