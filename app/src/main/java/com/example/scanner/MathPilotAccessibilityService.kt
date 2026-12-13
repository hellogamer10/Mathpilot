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
import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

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

    suspend fun tapAt(screenX: Float, screenY: Float): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.dispatchTapWithFallback(screenX, screenY)
    }

    fun findAndClickAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect?
    ): String? {
        val service = serviceRef?.get() ?: return null
        return service.clickMatchingAnswerNode(solution, questionScreenRect, overlayScreenRect)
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

    suspend fun dispatchTapWithFallback(screenX: Float, screenY: Float): Boolean {
        val root = rootInActiveWindow
        val activePkg = root?.packageName?.toString()
        if (activePkg == packageName) {
            return false
        }
        if (screenX < 0f || screenY < 0f) return false

        val gestureSucceeded = dispatchTapGesture(screenX, screenY)
        if (gestureSucceeded) return true

        // Fallback: click the smallest clickable AccessibilityNodeInfo containing (screenX, screenY)
        return root != null && clickClickableNodeAt(root, screenX.toInt(), screenY.toInt())
    }

    private suspend fun dispatchTapGesture(screenX: Float, screenY: Float): Boolean {
        val path = Path().apply { moveTo(screenX, screenY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 85L)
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

    fun clickMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect?
    ): String? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() == packageName) return null
        val target = AnswerOptionFinder.buildTargetSpec(solution) ?: return null

        val matchingNodes = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        collectMatchingNodes(root, target, questionScreenRect, overlayScreenRect, matchingNodes)
        if (matchingNodes.isEmpty()) return null

        // Prefer nodes positioned below the question
        val sorted = matchingNodes.sortedByDescending { (_, node) ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            var score = 0
            if (node.isClickable) score += 20
            if (questionScreenRect != null && bounds.top >= questionScreenRect.bottom - 10) {
                score += 30
            }
            score
        }

        for ((label, node) in sorted) {
            val clicked = performClickUpTree(node)
            if (clicked) {
                @Suppress("DEPRECATION")
                matchingNodes.forEach { (_, n) -> if (n !== root) runCatching { n.recycle() } }
                return label
            }
        }
        @Suppress("DEPRECATION")
        matchingNodes.forEach { (_, n) -> if (n !== root) runCatching { n.recycle() } }
        return null
    }

    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        target: TargetAnswerSpec,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect?,
        out: MutableList<Pair<String, AccessibilityNodeInfo>>
    ) {
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (overlayScreenRect != null && overlayScreenRect.contains(bounds.centerX(), bounds.centerY())) {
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
            collectMatchingNodes(child, target, questionScreenRect, overlayScreenRect, out)
        }
    }

    private fun performClickUpTree(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun clickClickableNodeAt(root: AccessibilityNodeInfo, x: Int, y: Int): Boolean {
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectClickableContaining(root, x, y, candidates)
        val smallest = candidates.minByOrNull { it.first }?.second ?: return false
        return smallest.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun collectClickableContaining(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        out: MutableList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return
        if (node.isClickable && node.isEnabled) {
            out.add((bounds.width() * bounds.height()) to node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectClickableContaining(child, x, y, out)
        }
    }
}
