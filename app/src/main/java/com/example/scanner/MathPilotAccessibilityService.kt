package com.example.scanner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

/**
 * Tracks live connection status of [MathPilotAccessibilityService] and exposes
 * reliable tap + AccessibilityNodeInfo click helpers for auto-selecting solved answer buttons.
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

    suspend fun tapAt(
        screenX: Float,
        screenY: Float,
        overlayScreenRects: List<Rect> = emptyList()
    ): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.dispatchTapWithFallback(screenX, screenY, overlayScreenRects)
    }

    fun findAndClickAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect? = null,
        overlayScreenRects: List<Rect> = listOfNotNull(overlayScreenRect)
    ): String? {
        val service = serviceRef?.get() ?: return null
        return service.clickMatchingAnswerNode(solution, questionScreenRect, overlayScreenRects)
    }
}

/**
 * Lightweight user-enabled AccessibilityService used solely to tap or click
 * the matching answer choice on screen when Auto-Select Answer is active.
 */
class MathPilotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityServiceState.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // ScreenCaptureService drives OCR and answer selection directly.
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

    suspend fun dispatchTapWithFallback(
        screenX: Float,
        screenY: Float,
        overlayScreenRects: List<Rect> = emptyList()
    ): Boolean {
        if (!screenX.isFinite() || !screenY.isFinite() || screenX < 0f || screenY < 0f) return false
        val (screenW, screenH) = DisplayBoundsProvider.getScreenBounds(this)
        if (screenW > 0 && screenH > 0) {
            if (screenX >= screenW.toFloat() || screenY >= screenH.toFloat()) {
                return false
            }
        }
        val xi = screenX.toInt()
        val yi = screenY.toInt()
        if (overlayScreenRects.any { it.contains(xi, yi) }) {
            // Never tap through QuizPilot's own floating controls.
            return false
        }

        val candidateRoots = collectExternalAppRoots()
        val activeRoot = rootInActiveWindow
        val activePkg = activeRoot?.packageName?.toString()
        if (activePkg == packageName && candidateRoots.isEmpty()) {
            // Only abort if QuizPilot itself is the foreground activity with no external app window
            return false
        }

        // Guard against Android dropping GestureResultCallback (which previously stalled scanning forever).
        val gestureSucceeded = dispatchTapGesture(screenX, screenY)
        if (gestureSucceeded) return true

        val rootsToTry = if (candidateRoots.isNotEmpty()) candidateRoots else listOfNotNull(activeRoot)
        for (root in rootsToTry) {
            if (clickClickableNodeAt(root, xi, yi)) {
                return true
            }
        }
        return false
    }

    private suspend fun dispatchTapGesture(screenX: Float, screenY: Float): Boolean {
        val path = Path().apply { moveTo(screenX, screenY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return withTimeoutOrNull(GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val dispatched = runCatching {
                    dispatchGesture(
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
                }.getOrDefault(false)
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    companion object {
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 800L
    }

    fun clickMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect?
    ): String? = clickMatchingAnswerNode(solution, questionScreenRect, listOfNotNull(overlayScreenRect))

    fun clickMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): String? {
        val target = AnswerOptionFinder.buildTargetSpec(solution) ?: return null
        val roots = collectExternalAppRoots()
        if (roots.isEmpty()) return null

        val matchingNodes = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        for (root in roots) {
            collectMatchingNodes(root, target, questionScreenRect, overlayScreenRects, matchingNodes)
        }
        if (matchingNodes.isEmpty()) return null

        val sorted = matchingNodes.sortedByDescending { (label, node) ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            var score = 0
            if (node.isClickable) {
                score += 25
            } else if (hasClickableAncestor(node)) {
                score += 20
            }
            val letter = AnswerOptionFinder.extractOptionLetter(label)
            if (target.preferredOptionLabel != null && letter != null) {
                if (letter.equals(target.preferredOptionLabel, ignoreCase = true)) {
                    score += 40
                } else {
                    score -= 35
                }
            } else if (letter != null) {
                score += 12
            }
            if (questionScreenRect != null && bounds.top >= questionScreenRect.bottom - 10) {
                score += 30
            }
            score
        }

        for ((label, node) in sorted) {
            if (performClickUpTree(node)) {
                @Suppress("DEPRECATION")
                matchingNodes.forEach { (_, n) -> if (n !in roots) runCatching { n.recycle() } }
                return label
            }
        }
        @Suppress("DEPRECATION")
        matchingNodes.forEach { (_, n) -> if (n !in roots) runCatching { n.recycle() } }
        return null
    }

    private fun collectExternalAppRoots(): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(2)
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != packageName) {
            result.add(active)
        }
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        for (window in windowList) {
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val wRoot = runCatching { window.root }.getOrNull() ?: continue
                if (wRoot.packageName?.toString() != packageName && result.none { it === wRoot }) {
                    result.add(wRoot)
                }
            }
        }
        return result
    }

    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        target: TargetAnswerSpec,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        out: MutableList<Pair<String, AccessibilityNodeInfo>>
    ) {
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (isInsideAnyOverlay(bounds, overlayScreenRects)) {
            return
        }

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val candidateText = when {
            text.isNotEmpty() && AnswerOptionFinder.matchesTarget(text, target) -> text
            desc.isNotEmpty() && AnswerOptionFinder.matchesTarget(desc, target) -> desc
            else -> null
        }

        if (candidateText != null) {
            val insideQuestion = questionScreenRect != null &&
                questionScreenRect.contains(bounds.centerX(), bounds.centerY())
            if (!insideQuestion) {
                out.add(candidateText to node)
                return
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectMatchingNodes(child, target, questionScreenRect, overlayScreenRects, out)
        }
    }

    private fun isInsideAnyOverlay(bounds: Rect, overlayScreenRects: List<Rect>): Boolean {
        if (overlayScreenRects.isEmpty()) return false
        for (rect in overlayScreenRects) {
            if (rect.contains(bounds.centerX(), bounds.centerY())) return true
            val interLeft = max(rect.left, bounds.left)
            val interTop = max(rect.top, bounds.top)
            val interRight = min(rect.right, bounds.right)
            val interBottom = min(rect.bottom, bounds.bottom)
            if (interLeft < interRight && interTop < interBottom) {
                val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
                val boxArea = (bounds.width().toLong() * bounds.height().toLong()).coerceAtLeast(1L)
                if (interArea.toFloat() / boxArea.toFloat() > 0.25f) return true
            }
        }
        return false
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable && current.isEnabled) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun performClickUpTree(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun clickClickableNodeAt(root: AccessibilityNodeInfo, x: Int, y: Int): Boolean {
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectVisibleContaining(root, x, y, candidates)
        for ((_, node) in candidates.sortedBy { it.first }) {
            if (performClickUpTree(node)) return true
        }
        return false
    }

    private fun collectVisibleContaining(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        out: MutableList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return
        val area = bounds.width().coerceAtLeast(1) * bounds.height().coerceAtLeast(1)
        out.add(area to node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectVisibleContaining(child, x, y, out)
        }
    }
}
