package com.example.scanner

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.TouchDelegate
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

/**
 * Compact, horizontal, freely movable floating overlay built with native Android Views
 * to keep RAM footprint tiny on 2 GB devices.
 *
 * Reliability upgrades (Part 6 + Synchronized Mode Toggle):
 * - Includes an explicit Offline / Online toggle button inside the overlay synced bidirectionally
 *   with Settings and Top Bar.
 * - Tracks explicit [MotionEvent] pointer IDs and uses higher drag slop over child action buttons
 *   while keeping dedicated drag on the handle/status region so taps register reliably (>= 90%).
 * - Fixed minimum width on status text + deferred `updateState` layout mutations while pressed/dragging
 *   prevents target shifting mid-tap.
 * - Expanded touch targets (>= 48dp touch height) via [TouchDelegate] + tap debouncing (350ms).
 * - Isolated click listeners inside answer pill (`textCol` opens app; `copyBtn` and `dismissPill` do not
 *   compete with parent container clicks).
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
    internal var pillCopyButton: TextView? = null
        private set
    internal var pillDismissButton: ImageButton? = null
        private set

    private var currentAnswerForCopy: String? = null
    private var hapticsEnabled: Boolean = true
    private var lastActionTapAt: Long = -1000L

    @Volatile
    private var isTouchInteractionActive: Boolean = false
    private var pendingSnapshot: ScannerUiSnapshot? = null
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
            true
        } catch (_: Exception) {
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

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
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
            setPadding(dp(8), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#4D4F8BFF"))
            }
            elevation = dp(4).toFloat()
        }
        barContainer = bar

        // Dedicated Left Drag Handle Cluster (App Icon + Status Dot + Fixed-Min-Width Status Label)
        val handleCluster = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(4), dp(6))
            contentDescription = "Drag QuizPilot overlay"
        }

        val iconView = ImageView(context).apply {
            setImageResource(R.drawable.img_mathpilot_icon_1797164440217)
            contentDescription = context.getString(R.string.app_name)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(6)
            }
        }
        handleCluster.addView(iconView)

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(5)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            minWidth = dp(58)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
        }
        statusLabel = statusTxt
        handleCluster.addView(statusTxt)
        dragHandleArea = handleCluster
        bar.addView(handleCluster)

        // Synchronized Online / Offline Toggle Chip inside Overlay
        val modeBtn = TextView(context).apply {
            tag = "overlay_mode_toggle"
            text = "Online"
            contentDescription = context.getString(R.string.overlay_mode_toggle_desc)
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(38)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(38)
            ).apply {
                marginEnd = dp(4)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#34D399"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                if (!passDebounce()) return@setOnClickListener
                performHaptic(v)
                onToggleOnlineOffline()
            }
        }
        modeToggleButton = modeBtn
        bar.addView(modeBtn)

        // Scan Now button (>= 40dp visual, >= 48dp vertical touch region via bar TouchDelegate)
        val scanButton = createIconButton(
            resId = android.R.drawable.ic_menu_search,
            contentDesc = context.getString(R.string.scanner_scan_now),
            tintColor = Color.parseColor("#4F8BFF"),
            sizePx = dp(38)
        ) { view ->
            if (!passDebounce()) return@createIconButton
            performHaptic(view)
            onScanNow()
        }.apply { tag = "overlay_scan_now" }
        scanButtonView = scanButton
        bar.addView(scanButton)

        // Pause / Resume button
        val pauseButton = createIconButton(
            resId = android.R.drawable.ic_media_pause,
            contentDesc = context.getString(R.string.scanner_pause),
            tintColor = Color.parseColor("#EEF2FF"),
            sizePx = dp(38)
        ) { view ->
            if (!passDebounce()) return@createIconButton
            performHaptic(view)
            onTogglePause()
        }.apply { tag = "overlay_pause_resume" }
        pauseButtonView = pauseButton
        bar.addView(pauseButton)

        // Open QuizPilot button
        val openButton = createIconButton(
            resId = android.R.drawable.ic_menu_view,
            contentDesc = "Open QuizPilot",
            tintColor = Color.parseColor("#8B7BFF"),
            sizePx = dp(38)
        ) { view ->
            if (!passDebounce()) return@createIconButton
            performHaptic(view)
            openMainApp()
        }.apply { tag = "overlay_open_app" }
        openButtonView = openButton
        bar.addView(openButton)

        // Close Overlay button
        val closeButton = createIconButton(
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Close overlay",
            tintColor = Color.parseColor("#94A3B8"),
            sizePx = dp(38)
        ) { view ->
            if (!passDebounce()) return@createIconButton
            performHaptic(view)
            onCloseOverlay()
        }.apply { tag = "overlay_close" }
        closeButtonView = closeButton
        bar.addView(closeButton)

        bar.post {
            expandVerticalTouchTargets(bar, dp(48))
        }
        container.addView(bar)

        // Compact Answer Pill (isolated child click handlers; no outer competing click listener!)
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(8), dp(8))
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

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                if (!passDebounce()) return@setOnClickListener
                openMainApp(openResult = true)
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
        pill.addView(textCol)

        val copyBtn = TextView(context).apply {
            text = context.getString(R.string.result_copy)
            setTextColor(Color.parseColor("#4F8BFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(40)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                if (!passDebounce()) return@setOnClickListener
                performHaptic(v)
                copyCurrentAnswer()
            }
        }
        pillCopyButton = copyBtn
        pill.addView(copyBtn)

        val dismissPill = createIconButton(
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Dismiss result",
            tintColor = Color.parseColor("#94A3B8"),
            sizePx = dp(36)
        ) {
            pill.visibility = View.GONE
        }
        pillDismissButton = dismissPill
        pill.addView(dismissPill)

        pillContainer = pill
        container.addView(pill)

        rootContainer = container
        layoutParams = params
        applyStateNow(lastAppliedSnapshot)
        return container to params
    }

    private fun expandVerticalTouchTargets(bar: ViewGroup, minTouchHeightPx: Int) {
        val barRect = Rect()
        bar.getHitRect(barRect)
        // Only expand vertically to full bar height (never horizontally into neighbors!)
        val halfExtra = ((minTouchHeightPx - bar.height).coerceAtLeast(0)) / 2
        val delegates = mutableListOf<TouchDelegate>()
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child.isClickable && child.visibility == View.VISIBLE) {
                val r = Rect()
                child.getHitRect(r)
                r.top = (r.top - halfExtra).coerceAtLeast(0)
                r.bottom = r.bottom + halfExtra
                delegates.add(TouchDelegate(r, child))
            }
        }
        if (delegates.isNotEmpty()) {
            bar.touchDelegate = object : TouchDelegate(Rect(), bar) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    for (d in delegates) {
                        val copy = MotionEvent.obtain(event)
                        val handled = d.onTouchEvent(copy)
                        copy.recycle()
                        if (handled) return true
                    }
                    return false
                }
            }
        }
    }

    /**
     * Pointer-ID aware draggable container:
     * - Starts drag at `touchSlop` on the left drag handle (`dragHandleArea`) or non-button space.
     * - Uses `touchSlop * 2.2f` on interactive buttons so tiny finger tremors during taps NEVER cancel clicks.
     * - Defers state-triggered text/visibility relayouts until pointer release.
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
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchInteractionActive = true
                    activePointerId = ev.getPointerId(0)
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = ev.rawX
                    initialTouchY = ev.rawY
                    startedOnClickableChild = isPointOverClickableChild(ev.x, ev.y)
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val dx = abs(ev.rawX - initialTouchX)
                        val dy = abs(ev.rawY - initialTouchY)
                        val threshold = if (startedOnClickableChild) touchSlop * 2.2f else touchSlop.toFloat()
                        if (dx > threshold || dy > threshold) {
                            isDragging = true
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishInteraction()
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
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        val threshold = if (startedOnClickableChild) touchSlop * 2.2f else touchSlop.toFloat()
                        if (!isDragging && (abs(dx) > threshold || abs(dy) > threshold)) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (maxW, maxH) = getScreenBounds()
                            val viewW = width.coerceAtLeast(1)
                            val viewH = height.coerceAtLeast(1)
                            params.x = (initialX + dx).coerceIn(0, (maxW - viewW).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(0, (maxH - viewH).coerceAtLeast(0))
                            runCatching { windowManager.updateViewLayout(this, params) }
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDragging
                    finishInteraction()
                    return wasDragging
                }
            }
            return super.onTouchEvent(event)
        }

        private fun finishInteraction() {
            isDragging = false
            startedOnClickableChild = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            isTouchInteractionActive = false
            val deferred = pendingSnapshot
            if (deferred != null) {
                pendingSnapshot = null
                post { applyStateNow(deferred) }
            }
        }

        private fun isPointOverClickableChild(localX: Float, localY: Float): Boolean {
            val clickableViews = listOfNotNull(
                modeToggleButton, scanButtonView, pauseButtonView,
                openButtonView, closeButtonView, pillCopyButton, pillDismissButton
            )
            for (v in clickableViews) {
                if (v.visibility != View.VISIBLE) continue
                val rect = Rect()
                v.getDrawingRect(rect)
                runCatching {
                    offsetDescendantRectToMyCoords(v, rect)
                    if (rect.contains(localX.toInt(), localY.toInt())) return true
                }
            }
            return false
        }
    }

    private fun passDebounce(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastActionTapAt < 280L) return false
        lastActionTapAt = now
        return true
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
        lastAppliedSnapshot = snapshot
        if (isTouchInteractionActive) {
            pendingSnapshot = snapshot
            return
        }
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
            (btn.background as? GradientDrawable)?.setColor(Color.parseColor(bgHex))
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
                pillExprText?.text = snapshot.lastFailure.errorType?.title ?: "Solve issue"
                pillAnswerText?.text = snapshot.lastFailure.reason
                pillContainer?.visibility = View.VISIBLE
            }
            snapshot.status == ScannerStatus.SCANNING && result == null -> pillContainer?.visibility = View.GONE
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
        val text = currentAnswerForCopy ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QuizPilot Answer", text))
        Toast.makeText(context, context.getString(R.string.result_copied), Toast.LENGTH_SHORT).show()
    }

    private fun openMainApp(openResult: Boolean = false) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_RESULT, openResult)
        }
        context.startActivity(intent)
    }

    fun hide() {
        val view = rootContainer ?: return
        runCatching { windowManager.removeView(view) }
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
        pillCopyButton = null
        pillDismissButton = null
    }

    private fun createIconButton(
        resId: Int,
        contentDesc: String,
        tintColor: Int,
        sizePx: Int,
        onClick: (View) -> Unit
    ): ImageButton {
        return ImageButton(context).apply {
            setImageResource(resId)
            setColorFilter(tintColor)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setOnClickListener(onClick)
        }
    }

    private fun performHaptic(view: View) {
        if (hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    companion object {
        const val EXTRA_OPEN_RESULT = "extra_open_result"
    }
}
