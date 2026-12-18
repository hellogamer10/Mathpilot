package com.example.scanner

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.MainActivity
import com.example.R
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import kotlin.math.abs
import kotlin.math.hypot

internal data class OverlayTouchLogEvent(
    val controlId: String,
    val stage: String,
    val consumed: Boolean,
    val detail: String = ""
)

/**
 * Diagnostic logger for every stage of an overlay control's touch-to-action lifecycle:
 * ACTION_DOWN -> ACTION_UP / ACTION_CANCEL -> CLICK_CALLBACK -> ACTION_STARTED / ACTION_SKIPPED / ERROR.
 */
internal object OverlayTouchDiagnostics {
    private const val TAG = "QuizPilotOverlayTouch"

    @Volatile
    var listener: ((OverlayTouchLogEvent) -> Unit)? = null

    fun record(controlId: String, stage: String, consumed: Boolean, detail: String = "") {
        val event = OverlayTouchLogEvent(controlId, stage, consumed, detail)
        listener?.invoke(event)
        val suffix = if (detail.isNotEmpty()) " detail=$detail" else ""
        if (stage == "ERROR") {
            Log.e(TAG, "[$controlId] stage=$stage consumed=$consumed$suffix")
        } else {
            Log.d(TAG, "[$controlId] stage=$stage consumed=$consumed$suffix")
        }
    }
}

/**
 * Compact, horizontal, freely movable floating overlay built with native Android Views
 * to keep RAM footprint tiny on 2 GB devices.
 *
 * Touch-to-action guarantees:
 * - Every interactive control directly owns a >= 48dp touch height inside the bar/pill (no stale TouchDelegates).
 * - Pointer-ID aware [DraggableOverlayContainer] tracks touch slop accurately across all clickable children
 *   (including the answer pill text column) without swallowing ordinary taps or firing clicks during drags.
 * - Per-gesture duplicate-callback guard prevents double-firing within one touch sequence without dropping
 *   rapid legitimate taps via global wall-clock lockouts.
 * - Monotonic state revision counter prevents deferred snapshots from overwriting button-triggered state changes.
 */
internal class FloatingOverlayController(
    private val context: Context,
    private val onScanNow: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onToggleOnlineOffline: () -> Unit = {},
    private val onCloseOverlay: () -> Unit
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    internal var rootContainer: LinearLayout? = null
        private set
    internal var layoutParams: WindowManager.LayoutParams? = null
        private set

    private var dragHandleArea: View? = null
    private var barContainer: LinearLayout? = null
    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    internal var modeToggleButton: TextView? = null
        private set
    internal var scanButtonView: ImageButton? = null
        private set
    internal var pauseButtonView: ImageButton? = null
        private set
    internal var openButtonView: ImageButton? = null
        private set
    internal var closeButtonView: ImageButton? = null
        private set
    private var pillContainer: LinearLayout? = null
    private var pillExprText: TextView? = null
    private var pillAnswerText: TextView? = null
    internal var pillOpenButton: LinearLayout? = null
        private set
    internal var pillCopyButton: TextView? = null
        private set
    internal var pillDismissButton: ImageButton? = null
        private set

    private var currentAnswerForCopy: String? = null
    private var hapticsEnabled: Boolean = true

    @Volatile
    private var touchSequenceId: Long = 0L
    private val lastClickedTouchSeqByControl = HashMap<String, Long>()

    @Volatile
    private var isTouchInteractionActive: Boolean = false
    private var stateRevision: Long = 0L
    private var pendingSnapshot: ScannerUiSnapshot? = null
    private var pendingSnapshotRevision: Long = -1L
    private var lastAppliedSnapshot: ScannerUiSnapshot = ScannerUiSnapshot()

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun setHapticsEnabled(enabled: Boolean) {
        hapticsEnabled = enabled
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(): Boolean {
        if (!canDrawOverlays()) return false
        if (rootContainer != null) return true

        val (container, params) = buildOverlayViewTree()
        return try {
            windowManager.addView(container, params)
            rootContainer = container
            layoutParams = params
            OverlayTouchDiagnostics.record("overlay_root", "ATTACHED", consumed = true)
            true
        } catch (e: Exception) {
            rootContainer = null
            layoutParams = null
            OverlayTouchDiagnostics.record(
                "overlay_root",
                "ERROR",
                consumed = false,
                detail = "addView failed: ${e.message}"
            )
            false
        }
    }

    /**
     * Builds the overlay view hierarchy and initializes [layoutParams].
     * Exposed internally so Robolectric tests can test click/drag reliability directly without system overlay IPC.
     */
    @SuppressLint("ClickableViewAccessibility")
    internal fun buildOverlayViewTree(): Pair<LinearLayout, WindowManager.LayoutParams> {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val overlayWindowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(96)
        }

        val container = DraggableOverlayContainer(context, params).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(6), 0, dp(4), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#4D4F8BFF"))
            }
            elevation = dp(4).toFloat()
        }
        barContainer = bar

        // Dedicated Left Drag Handle Cluster (App Icon + Status Dot + Bounded Status Label)
        val handleCluster = LinearLayout(context).apply {
            tag = "overlay_drag_handle"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
            contentDescription = "Drag QuizPilot overlay"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48)
            )
        }

        val iconView = ImageView(context).apply {
            setImageResource(R.drawable.img_mathpilot_icon_1797164440217)
            contentDescription = context.getString(R.string.app_name)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(4)
            }
        }
        handleCluster.addView(iconView)

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginEnd = dp(4)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4F8BFF"))
            }
        }
        statusDot = dot
        handleCluster.addView(dot)

        val statusTxt = TextView(context).apply {
            text = context.getString(R.string.status_ready)
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            minWidth = dp(44)
            maxWidth = dp(58)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(2)
            }
        }
        statusLabel = statusTxt
        handleCluster.addView(statusTxt)
        dragHandleArea = handleCluster
        bar.addView(handleCluster)

        // Synchronized Online / Offline Toggle Chip inside Overlay (direct 46dp touch height in bar)
        val modeBtn = createDiagnosticTextView(
            controlId = CTRL_MODE_TOGGLE,
            cornerRadiusPx = dp(14).toFloat(),
            fillColor = Color.parseColor("#34D399")
        ).apply {
            tag = CTRL_MODE_TOGGLE
            text = "Online"
            contentDescription = context.getString(R.string.overlay_mode_toggle_desc)
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(46)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(46)
            ).apply {
                marginEnd = dp(2)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(CTRL_MODE_TOGGLE, v) {
                    onToggleOnlineOffline()
                }
            }
        }
        modeToggleButton = modeBtn
        bar.addView(modeBtn)

        // Scan Now button (full 48dp bar touch height directly on the button, zero TouchDelegate drift)
        val scanButton = createIconButton(
            controlId = CTRL_SCAN_NOW,
            resId = android.R.drawable.ic_menu_search,
            contentDesc = context.getString(R.string.scanner_scan_now),
            tintColor = Color.parseColor("#4F8BFF"),
            widthPx = dp(40),
            heightPx = dp(48),
            padVerticalPx = dp(11)
        ) { view ->
            executeControlClick(CTRL_SCAN_NOW, view) {
                onScanNow()
            }
        }.apply { tag = CTRL_SCAN_NOW }
        scanButtonView = scanButton
        bar.addView(scanButton)

        // Pause / Resume button
        val pauseButton = createIconButton(
            controlId = CTRL_PAUSE_RESUME,
            resId = android.R.drawable.ic_media_pause,
            contentDesc = context.getString(R.string.scanner_pause),
            tintColor = Color.parseColor("#EEF2FF"),
            widthPx = dp(40),
            heightPx = dp(48),
            padVerticalPx = dp(11)
        ) { view ->
            executeControlClick(CTRL_PAUSE_RESUME, view) {
                onTogglePause()
            }
        }.apply { tag = CTRL_PAUSE_RESUME }
        pauseButtonView = pauseButton
        bar.addView(pauseButton)

        // Open QuizPilot button
        val openButton = createIconButton(
            controlId = CTRL_OPEN_APP,
            resId = android.R.drawable.ic_menu_view,
            contentDesc = "Open QuizPilot",
            tintColor = Color.parseColor("#8B7BFF"),
            widthPx = dp(40),
            heightPx = dp(48),
            padVerticalPx = dp(11)
        ) { view ->
            executeControlClick(CTRL_OPEN_APP, view) {
                openMainApp(openResult = false)
            }
        }.apply { tag = CTRL_OPEN_APP }
        openButtonView = openButton
        bar.addView(openButton)

        // Close Overlay button
        val closeButton = createIconButton(
            controlId = CTRL_CLOSE,
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Close overlay",
            tintColor = Color.parseColor("#94A3B8"),
            widthPx = dp(40),
            heightPx = dp(48),
            padVerticalPx = dp(11)
        ) { view ->
            executeControlClick(CTRL_CLOSE, view) {
                onCloseOverlay()
            }
        }.apply { tag = CTRL_CLOSE }
        closeButtonView = closeButton
        bar.addView(closeButton)

        container.addView(bar)

        // Compact Answer Pill (every child has >= 48dp touch height and diagnostic click handling)
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            minimumHeight = dp(52)
            setPadding(dp(10), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#F0141B2D"))
                setStroke(dp(1), Color.parseColor("#6634D399"))
            }
        }

        val textCol = createDiagnosticLinearLayout(CTRL_PILL_OPEN).apply {
            tag = CTRL_PILL_OPEN
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(48)
            setPadding(dp(4), dp(4), dp(6), dp(4))
            background = createPillRippleDrawable(dp(12).toFloat(), Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
            setOnClickListener { v ->
                executeControlClick(CTRL_PILL_OPEN, v) {
                    openMainApp(openResult = true)
                }
            }
        }
        val exprTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            maxWidth = dp(215)
            ellipsize = TextUtils.TruncateAt.END
        }
        val ansTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            maxWidth = dp(215)
            ellipsize = TextUtils.TruncateAt.END
        }
        pillExprText = exprTxt
        pillAnswerText = ansTxt
        textCol.addView(exprTxt)
        textCol.addView(ansTxt)
        pillOpenButton = textCol
        pill.addView(textCol)

        val copyBtn = createDiagnosticTextView(
            controlId = CTRL_PILL_COPY,
            cornerRadiusPx = dp(12).toFloat(),
            fillColor = Color.TRANSPARENT
        ).apply {
            tag = CTRL_PILL_COPY
            text = context.getString(R.string.result_copy)
            setTextColor(Color.parseColor("#4F8BFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48)
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(CTRL_PILL_COPY, v) {
                    copyCurrentAnswer()
                }
            }
        }
        pillCopyButton = copyBtn
        pill.addView(copyBtn)

        val dismissPill = createIconButton(
            controlId = CTRL_PILL_DISMISS,
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Dismiss result",
            tintColor = Color.parseColor("#94A3B8"),
            widthPx = dp(42),
            heightPx = dp(48),
            padVerticalPx = dp(11)
        ) { view ->
            executeControlClick(CTRL_PILL_DISMISS, view) {
                pill.visibility = View.GONE
            }
        }.apply { tag = CTRL_PILL_DISMISS }
        pillDismissButton = dismissPill
        pill.addView(dismissPill)

        pillContainer = pill
        container.addView(pill)

        rootContainer = container
        layoutParams = params
        applyStateNow(lastAppliedSnapshot)
        return container to params
    }

    private fun executeControlClick(controlId: String, view: View, action: () -> Unit) {
        if (touchSequenceId > 0L && lastClickedTouchSeqByControl[controlId] == touchSequenceId) {
            OverlayTouchDiagnostics.record(
                controlId,
                "ACTION_SKIPPED",
                consumed = false,
                detail = "duplicate_callback_seq=$touchSequenceId"
            )
            return
        }
        lastClickedTouchSeqByControl[controlId] = touchSequenceId
        OverlayTouchDiagnostics.record(
            controlId,
            "CLICK_CALLBACK",
            consumed = true,
            detail = "seq=$touchSequenceId"
        )
        performHaptic(view)
        try {
            action()
            OverlayTouchDiagnostics.record(
                controlId,
                "ACTION_STARTED",
                consumed = true,
                detail = "seq=$touchSequenceId"
            )
        } catch (e: Exception) {
            OverlayTouchDiagnostics.record(
                controlId,
                "ERROR",
                consumed = true,
                detail = "action failed: ${e.message}"
            )
        }
    }

    /**
     * Pointer-ID aware draggable container:
     * - Assigns a monotonic [touchSequenceId] per ACTION_DOWN gesture so duplicate clicks for the same
     *   gesture are blocked while sequential valid taps always succeed.
     * - Starts drag at `touchSlop` on the left drag handle or non-button space.
     * - Uses `touchSlop * 2.5f` Euclidean distance on any clickable child (discovered recursively, including
     *   pill text column) so normal finger tremors during taps NEVER cancel clicks into drags.
     * - Prevents deferred background snapshots from overwriting state changes made during click execution.
     */
    private inner class DraggableOverlayContainer(
        ctx: Context,
        private val params: WindowManager.LayoutParams
    ) : LinearLayout(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.coerceAtLeast(8)
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var startedOnClickableChild = false
        private var startedControlId: String = "overlay_drag_handle"
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchSequenceId++
                    isTouchInteractionActive = true
                    activePointerId = ev.getPointerId(0)
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = ev.rawX
                    initialTouchY = ev.rawY
                    val hitChild = findClickableChildAt(this, ev.x, ev.y)
                    startedOnClickableChild = hitChild != null
                    startedControlId = hitChild?.tag?.toString() ?: "overlay_drag_handle"
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val dx = abs(ev.rawX - initialTouchX)
                        val dy = abs(ev.rawY - initialTouchY)
                        val distance = hypot(dx, dy)
                        val threshold = if (startedOnClickableChild) touchSlop * 2.5f else touchSlop.toFloat()
                        if (distance > threshold) {
                            isDragging = true
                            OverlayTouchDiagnostics.record(
                                startedControlId,
                                "ACTION_MOVE_DRAG",
                                consumed = true,
                                detail = "dist=${distance.toInt()} thresh=${threshold.toInt()}"
                            )
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val pointerIndex = ev.actionIndex
                    if (ev.getPointerId(pointerIndex) == activePointerId) {
                        val newIndex = if (pointerIndex == 0) 1 else 0
                        if (newIndex < ev.pointerCount) {
                            activePointerId = ev.getPointerId(newIndex)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) {
                        // Child dispatch runs right after onInterceptTouchEvent(ACTION_UP);
                        // release touch lock without overwriting click-driven state updates.
                        finishInteraction(flushDeferredImmediately = false)
                    } else {
                        finishInteraction(flushDeferredImmediately = true)
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchInteractionActive = true
                    activePointerId = event.getPointerId(0)
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    OverlayTouchDiagnostics.record("overlay_drag_handle", "ACTION_DOWN", consumed = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        val distance = hypot(dx.toFloat(), dy.toFloat())
                        val threshold = if (startedOnClickableChild) touchSlop * 2.5f else touchSlop.toFloat()
                        if (!isDragging && distance > threshold) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (maxW, maxH) = getScreenBounds()
                            val viewW = width.coerceAtLeast(1)
                            val viewH = height.coerceAtLeast(1)
                            params.x = (initialX + dx).coerceIn(0, (maxW - viewW).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(0, (maxH - viewH).coerceAtLeast(0))
                            if (layoutParams is WindowManager.LayoutParams) {
                                runCatching { windowManager.updateViewLayout(this, params) }
                            }
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDragging
                    OverlayTouchDiagnostics.record(
                        "overlay_drag_handle",
                        if (event.actionMasked == MotionEvent.ACTION_UP) "ACTION_UP" else "ACTION_CANCEL",
                        consumed = wasDragging
                    )
                    finishInteraction(flushDeferredImmediately = true)
                    return wasDragging
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDetachedFromWindow() {
            isTouchInteractionActive = false
            isDragging = false
            startedOnClickableChild = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            super.onDetachedFromWindow()
        }

        private fun finishInteraction(flushDeferredImmediately: Boolean) {
            isDragging = false
            startedOnClickableChild = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            isTouchInteractionActive = false
            val deferred = pendingSnapshot
            val deferredRev = pendingSnapshotRevision
            if (deferred != null) {
                val applyPending = Runnable {
                    if (pendingSnapshot === deferred && pendingSnapshotRevision == stateRevision && deferredRev == stateRevision) {
                        pendingSnapshot = null
                        applyStateNow(deferred)
                    }
                }
                if (flushDeferredImmediately) {
                    applyPending.run()
                } else {
                    post(applyPending)
                }
            }
        }

        private fun findClickableChildAt(group: ViewGroup, localX: Float, localY: Float): View? {
            for (i in group.childCount - 1 downTo 0) {
                val child = group.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val rect = Rect()
                child.getDrawingRect(rect)
                val inside = runCatching {
                    offsetDescendantRectToMyCoords(child, rect)
                    rect.contains(localX.toInt(), localY.toInt())
                }.getOrDefault(false)
                if (!inside) continue
                if (child is ViewGroup) {
                    findClickableChildAt(child, localX, localY)?.let { return it }
                }
                if (child.isClickable && child.isEnabled) {
                    return child
                }
            }
            return null
        }
    }

    private fun getScreenBounds(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
    }

    private fun computeViewScreenRect(target: View, root: View, params: WindowManager.LayoutParams?): Rect? {
        if (target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0) return null
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        // Fallback to authoritative WindowManager.LayoutParams coordinates when getLocationOnScreen isn't settled yet
        if (loc[0] == 0 && loc[1] == 0 && params != null && (params.x != 0 || params.y != 0)) {
            val offsetRect = Rect()
            target.getDrawingRect(offsetRect)
            if (root is ViewGroup) {
                runCatching { root.offsetDescendantRectToMyCoords(target, offsetRect) }
            }
            val left = params.x + offsetRect.left
            val top = params.y + offsetRect.top
            return Rect(left, top, left + target.width, top + target.height)
        }
        return Rect(loc[0], loc[1], loc[0] + target.width, loc[1] + target.height)
    }

    /**
     * Returns separate on-screen bounding rectangles for each currently visible overlay section
     * (control bar and answer pill), avoiding a giant union box over empty transparent space.
     */
    fun getOverlayVisibleRectsOnScreen(): List<Rect> {
        val root = rootContainer ?: return emptyList()
        if (root.visibility != View.VISIBLE) return emptyList()
        val lp = layoutParams
        val rects = ArrayList<Rect>(2)
        barContainer?.let { bar ->
            computeViewScreenRect(bar, root, lp)?.let { rects.add(it) }
        }
        pillContainer?.let { pill ->
            if (pill.visibility == View.VISIBLE) {
                computeViewScreenRect(pill, root, lp)?.let { rects.add(it) }
            }
        }
        if (rects.isEmpty()) {
            computeViewScreenRect(root, root, lp)?.let { rects.add(it) }
        }
        return rects
    }

    fun getOverlayBoundsOnScreen(): Rect? {
        val visible = getOverlayVisibleRectsOnScreen()
        if (visible.isEmpty()) return null
        return Rect(visible.first()).apply {
            for (i in 1 until visible.size) union(visible[i])
        }
    }

    fun getOverlayVisibleRectsInBitmap(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): List<Rect> {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val scaleX = bitmapWidth.toFloat() / screenWidth.toFloat()
        val scaleY = bitmapHeight.toFloat() / screenHeight.toFloat()
        val pad = 6
        return getOverlayVisibleRectsOnScreen().mapNotNull { screenRect ->
            val r = Rect(
                ((screenRect.left * scaleX).toInt() - pad).coerceAtLeast(0),
                ((screenRect.top * scaleY).toInt() - pad).coerceAtLeast(0),
                ((screenRect.right * scaleX).toInt() + pad).coerceAtMost(bitmapWidth),
                ((screenRect.bottom * scaleY).toInt() + pad).coerceAtMost(bitmapHeight)
            )
            if (r.width() > 0 && r.height() > 0) r else null
        }
    }

    fun getOverlayBoundsInBitmap(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Rect? {
        val rects = getOverlayVisibleRectsInBitmap(bitmapWidth, bitmapHeight, screenWidth, screenHeight)
        if (rects.isEmpty()) return null
        return Rect(rects.first()).apply {
            for (i in 1 until rects.size) union(rects[i])
        }
    }

    fun updateState(snapshot: ScannerUiSnapshot) {
        stateRevision++
        lastAppliedSnapshot = snapshot
        if (isTouchInteractionActive) {
            pendingSnapshot = snapshot
            pendingSnapshotRevision = stateRevision
            return
        }
        pendingSnapshot = null
        applyStateNow(snapshot)
    }

    private fun applyStateNow(snapshot: ScannerUiSnapshot) {
        val label = when (snapshot.status) {
            ScannerStatus.READY -> context.getString(R.string.status_ready)
            ScannerStatus.REQUESTING_PERMISSION -> context.getString(R.string.status_requesting)
            ScannerStatus.SCANNING -> snapshot.lastSelectedAnswer?.let { "Tap: $it" }
                ?: context.getString(R.string.status_scanning)
            ScannerStatus.RECOGNISING -> context.getString(R.string.status_recognising)
            ScannerStatus.SOLVING -> context.getString(R.string.status_solving)
            ScannerStatus.RESULT_FOUND -> if (snapshot.ambiguousCandidates.size >= 2) "Select Q" else context.getString(R.string.status_result_found)
            ScannerStatus.NO_QUESTION_DETECTED -> "No Q"
            ScannerStatus.RECOGNITION_FAILED -> snapshot.lastFailure?.errorType?.let {
                when (it) {
                    com.example.knowledge.QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE -> "Online req"
                    com.example.knowledge.QuizErrorType.NO_INTERNET -> "No Net"
                    else -> "Error"
                }
            } ?: "Error"
            ScannerStatus.PAUSED -> context.getString(R.string.status_paused)
        }
        if (statusLabel?.text?.toString() != label) {
            statusLabel?.text = label
        }

        val dotColor = when (snapshot.status) {
            ScannerStatus.SCANNING, ScannerStatus.RECOGNISING, ScannerStatus.SOLVING -> "#4F8BFF"
            ScannerStatus.RESULT_FOUND -> "#34D399"
            ScannerStatus.PAUSED -> "#FBBF24"
            ScannerStatus.RECOGNITION_FAILED -> "#F87171"
            else -> "#94A3B8"
        }
        (statusDot?.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))

        // Synchronized Online / Offline toggle button appearance
        modeToggleButton?.let { btn ->
            val (modeText, bgHex, txtHex) = when {
                snapshot.offlineOnlyMode -> Triple("Offline", "#FBBF24", "#0F172A")
                !snapshot.isInternetConnected -> Triple("No Net", "#F87171", "#0F172A")
                else -> Triple("Online", "#34D399", "#0F172A")
            }
            if (btn.text?.toString() != modeText) {
                btn.text = modeText
            }
            btn.setTextColor(Color.parseColor(txtHex))
            updateModeChipColor(btn.background, Color.parseColor(bgHex))
        }

        pauseButtonView?.setImageResource(
            if (snapshot.isPaused) android.R.drawable.ic_media_play
            else android.R.drawable.ic_media_pause
        )
        pauseButtonView?.contentDescription = context.getString(
            if (snapshot.isPaused) R.string.scanner_resume else R.string.scanner_pause
        )

        val result = snapshot.latestResult
        when {
            snapshot.status == ScannerStatus.RESULT_FOUND && result != null -> showAnswerPill(result)
            snapshot.status == ScannerStatus.RECOGNITION_FAILED && snapshot.lastFailure != null -> {
                currentAnswerForCopy = null
                pillExprText?.text = snapshot.lastFailure.errorType?.title ?: "Solve issue"
                pillAnswerText?.text = snapshot.lastFailure.reason
                pillContainer?.visibility = View.VISIBLE
            }
            snapshot.status == ScannerStatus.SCANNING && result == null -> {
                currentAnswerForCopy = null
                pillContainer?.visibility = View.GONE
            }
        }
    }

    private fun updateModeChipColor(drawable: android.graphics.drawable.Drawable?, color: Int) {
        when (drawable) {
            is GradientDrawable -> drawable.setColor(color)
            is RippleDrawable -> {
                val base = drawable.findDrawableByLayerId(android.R.id.background) as? GradientDrawable
                    ?: (drawable.numberOfLayers.takeIf { it > 0 }?.let { drawable.getDrawable(0) as? GradientDrawable })
                base?.setColor(color)
            }
        }
    }

    private fun showAnswerPill(result: MathSolveResult.Success) {
        currentAnswerForCopy = result.answer
        val subjTag = if (result.subject != SubjectCategory.MATHEMATICS && result.subject != SubjectCategory.AUTO) {
            "[${result.subject.displayName}] "
        } else ""
        val cacheTag = if (result.fromCache) " • Cached" else ""
        pillExprText?.text = "$subjTag${result.interpretedExpression}$cacheTag"
        pillAnswerText?.text = "= ${result.answer}"
        pillContainer?.visibility = View.VISIBLE
    }

    private fun copyCurrentAnswer() {
        val text = currentAnswerForCopy?.takeIf { it.isNotBlank() } ?: run {
            OverlayTouchDiagnostics.record(CTRL_PILL_COPY, "ACTION_SKIPPED", consumed = true, detail = "empty_answer")
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QuizPilot Answer", text))
        Toast.makeText(context, context.getString(R.string.result_copied), Toast.LENGTH_SHORT).show()
    }

    private fun openMainApp(openResult: Boolean = false) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(EXTRA_OPEN_RESULT, openResult)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure { e ->
            OverlayTouchDiagnostics.record(
                if (openResult) CTRL_PILL_OPEN else CTRL_OPEN_APP,
                "ERROR",
                consumed = true,
                detail = "startActivity failed: ${e.message}"
            )
        }
    }

    fun hide() {
        val view = rootContainer ?: return
        runCatching { windowManager.removeView(view) }
        isTouchInteractionActive = false
        pendingSnapshot = null
        rootContainer = null
        layoutParams = null
        dragHandleArea = null
        barContainer = null
        statusDot = null
        statusLabel = null
        modeToggleButton = null
        scanButtonView = null
        pauseButtonView = null
        openButtonView = null
        closeButtonView = null
        pillContainer = null
        pillExprText = null
        pillAnswerText = null
        pillOpenButton = null
        pillCopyButton = null
        pillDismissButton = null
    }

    private fun createIconButton(
        controlId: String,
        resId: Int,
        contentDesc: String,
        tintColor: Int,
        widthPx: Int,
        heightPx: Int,
        padVerticalPx: Int,
        onClick: (View) -> Unit
    ): ImageButton {
        return object : ImageButton(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }.apply {
            setImageResource(resId)
            setColorFilter(tintColor)
            background = createPillRippleDrawable((widthPx / 2f), Color.TRANSPARENT)
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(widthPx / 6, padVerticalPx, widthPx / 6, padVerticalPx)
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx)
            setOnClickListener(onClick)
        }
    }

    private fun createDiagnosticTextView(
        controlId: String,
        cornerRadiusPx: Float,
        fillColor: Int
    ): TextView {
        return object : TextView(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }.apply {
            background = createPillRippleDrawable(cornerRadiusPx, fillColor)
        }
    }

    private fun createDiagnosticLinearLayout(controlId: String): LinearLayout {
        return object : LinearLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }
    }

    private fun createPillRippleDrawable(cornerRadiusPx: Float, fillColor: Int): RippleDrawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#4DFFFFFF")),
            content,
            mask
        )
    }

    private fun logControlMotionEvent(controlId: String, event: MotionEvent, consumed: Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                OverlayTouchDiagnostics.record(
                    controlId = controlId,
                    stage = MotionEvent.actionToString(event.actionMasked),
                    consumed = consumed,
                    detail = "x=${event.x.toInt()},y=${event.y.toInt()}"
                )
            }
        }
    }

    private fun performHaptic(view: View) {
        if (hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    companion object {
        const val EXTRA_OPEN_RESULT = "extra_open_result"
        const val CTRL_MODE_TOGGLE = "overlay_mode_toggle"
        const val CTRL_SCAN_NOW = "overlay_scan_now"
        const val CTRL_PAUSE_RESUME = "overlay_pause_resume"
        const val CTRL_OPEN_APP = "overlay_open_app"
        const val CTRL_CLOSE = "overlay_close"
        const val CTRL_PILL_OPEN = "overlay_pill_open"
        const val CTRL_PILL_COPY = "overlay_pill_copy"
        const val CTRL_PILL_DISMISS = "overlay_pill_dismiss"
    }
}
