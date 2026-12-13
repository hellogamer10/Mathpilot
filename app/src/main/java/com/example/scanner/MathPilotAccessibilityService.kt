package com.example.scanner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

/**
 * Tracks live connection status of [MathPilotAccessibilityService] and exposes
 * a single safe gesture-tap entrypoint for auto-selecting solved answer buttons.
 */
object AccessibilityServiceState {

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    @Volatile
    private var serviceRef: WeakReference<MathPilotAccessibilityService>? = null

    internal fun attach(service: MathPilotAccessibilityService) {
        serviceRef = WeakReference(service)
        _isConnected.value = true
    }

    internal fun detach(service: MathPilotAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            _isConnected.value = false
        }
    }

    fun isEnabledInSettings(context: Context): Boolean {
        if (_isConnected.value && serviceRef?.get() != null) return true
        val expected = ComponentName(context, MathPilotAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    suspend fun tapAt(screenX: Float, screenY: Float): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.dispatchTapAt(screenX, screenY)
    }
}

/**
 * Lightweight user-enabled AccessibilityService used solely to dispatch a touch tap
 * on the matching answer choice when Auto-Select Answer is active.
 */
class MathPilotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityServiceState.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No background event scraping needed; ScreenCaptureService drives OCR on demand.
    }

    override fun onInterrupt() {
        // Nothing to interrupt
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        AccessibilityServiceState.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityServiceState.detach(this)
        super.onDestroy()
    }

    suspend fun dispatchTapAt(screenX: Float, screenY: Float): Boolean {
        // Safety guard: never auto-tap inside MathPilot's own UI window
        val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (activePkg == packageName) {
            return false
        }
        if (screenX < 0f || screenY < 0f) return false

        val path = Path().apply { moveTo(screenX, screenY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                mainHandler
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }
    }
}
