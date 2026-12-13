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
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
 * instead of a second ComposeView/Recomposer to save ~15-25 MB RAM on 2 GB devices.
 *
 * Includes:
 * - Drag-anywhere support across the entire overlay bar + answer pill (intercepts drag
 *   motion above touchSlop without interfering with normal button taps) + safe screen clamping.
 * - QuizPilot icon, live status dot & label, Scan Now, Pause/Resume, Open QuizPilot, Close
 * - Attached compact answer pill showing subject, solved question & answer with Copy & Open.
 */
internal class FloatingOverlayController(
    private val context: Context,
    private val onScanNow: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onCloseOverlay: () -> Unit
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootContainer: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    private var pauseBtn: ImageButton? = null
    private var pillContainer: LinearLayout? = null
    private var pillExprText: TextView? = null
    private var pillAnswerText: TextView? = null

    private var currentAnswerForCopy: String? = null
    private var hapticsEnabled: Boolean = true

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun setHapticsEnabled(enabled: Boolean) {
        hapticsEnabled = enabled
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(): Boolean {
        if (!canDrawOverlays()) return false
        if (rootContainer != null) return true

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

        // Main compact horizontal bar
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#4D4F8BFF"))
            }
            elevation = dp(4).toFloat()
        }

        // 1. QuizPilot Icon (visual drag handle)
        val iconView = ImageView(context).apply {
            setImageResource(R.drawable.img_mathpilot_icon_1797164440217)
            contentDescription = context.getString(R.string.app_name)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                marginEnd = dp(8)
            }
        }
        bar.addView(iconView)

        // 2. Status dot + label
        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4F8BFF"))
            }
        }
        statusDot = dot
        bar.addView(dot)

        val statusTxt = TextView(context).apply {
            text = context.getString(R.string.status_ready)
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
        }
        statusLabel = statusTxt
        bar.addView(statusTxt)

        // 3. Scan Now button
        val scanButton = createIconButton(
            resId = android.R.drawable.ic_menu_search,
            contentDesc = context.getString(R.string.scanner_scan_now),
            tintColor = Color.parseColor("#4F8BFF"),
            sizePx = dp(34)
        ) { view ->
            performHaptic(view)
            onScanNow()
        }
        bar.addView(scanButton)

        // 4. Pause / Resume button
        val pauseButton = createIconButton(
            resId = android.R.drawable.ic_media_pause,
            contentDesc = context.getString(R.string.scanner_pause),
            tintColor = Color.parseColor("#EEF2FF"),
            sizePx = dp(34)
        ) { view ->
            performHaptic(view)
            onTogglePause()
        }
        pauseBtn = pauseButton
        bar.addView(pauseButton)

        // 5. Open QuizPilot button
        val openButton = createIconButton(
            resId = android.R.drawable.ic_menu_view,
            contentDesc = "Open QuizPilot",
            tintColor = Color.parseColor("#8B7BFF"),
            sizePx = dp(34)
        ) { view ->
            performHaptic(view)
            openMainApp()
        }
        bar.addView(openButton)

        // 6. Close Overlay button
        val closeButton = createIconButton(
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Close overlay",
            tintColor = Color.parseColor("#94A3B8"),
            sizePx = dp(34)
        ) { view ->
            performHaptic(view)
            onCloseOverlay()
        }
        bar.addView(closeButton)

        container.addView(bar)

        // Compact Answer Pill (hidden until a question is solved)
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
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
            setOnClickListener { openMainApp(openResult = true) }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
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
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { v ->
                performHaptic(v)
                copyCurrentAnswer()
            }
        }
        pill.addView(copyBtn)

        val dismissPill = createIconButton(
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Dismiss result",
            tintColor = Color.parseColor("#94A3B8"),
            sizePx = dp(28)
        ) {
            pill.visibility = View.GONE
        }
        pill.addView(dismissPill)

        pillContainer = pill
        container.addView(pill)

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
     * Intercepts drag gestures anywhere across the overlay (even if a finger starts on a child button)
     * once pointer travel exceeds [ViewConfiguration.getScaledTouchSlop], while preserving normal taps.
     */
    private inner class DraggableOverlayContainer(
        ctx: Context,
        private val params: WindowManager.LayoutParams
    ) : LinearLayout(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = ev.rawX
                    initialTouchY = ev.rawY
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - initialTouchX).toInt()
                    val dy = (ev.rawY - initialTouchY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        isDragging = true
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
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
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDragging
                    isDragging = false
                    return wasDragging
                }
            }
            return super.onTouchEvent(event)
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

    fun getOverlayBoundsOnScreen(): Rect? {
        val view = rootContainer ?: return null
        if (view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    fun getOverlayBoundsInBitmap(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Rect? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return null
        val screenRect = getOverlayBoundsOnScreen() ?: return null
        val scaleX = bitmapWidth.toFloat() / screenWidth.toFloat()
        val scaleY = bitmapHeight.toFloat() / screenHeight.toFloat()
        val pad = 8
        return Rect(
            ((screenRect.left * scaleX).toInt() - pad).coerceAtLeast(0),
            ((screenRect.top * scaleY).toInt() - pad).coerceAtLeast(0),
            ((screenRect.right * scaleX).toInt() + pad).coerceAtMost(bitmapWidth),
            ((screenRect.bottom * scaleY).toInt() + pad).coerceAtMost(bitmapHeight)
        )
    }

    fun updateState(snapshot: ScannerUiSnapshot) {
        val label = when (snapshot.status) {
            ScannerStatus.READY -> context.getString(R.string.status_ready)
            ScannerStatus.REQUESTING_PERMISSION -> context.getString(R.string.status_requesting)
            ScannerStatus.SCANNING -> snapshot.lastSelectedAnswer?.let { "Tap: $it" }
                ?: context.getString(R.string.status_scanning)
            ScannerStatus.RECOGNISING -> context.getString(R.string.status_recognising)
            ScannerStatus.SOLVING -> context.getString(R.string.status_solving)
            ScannerStatus.RESULT_FOUND -> context.getString(R.string.status_result_found)
            ScannerStatus.NO_QUESTION_DETECTED -> "No question"
            ScannerStatus.RECOGNITION_FAILED -> "Scan err"
            ScannerStatus.PAUSED -> context.getString(R.string.status_paused)
        }
        statusLabel?.text = label

        val dotColor = when (snapshot.status) {
            ScannerStatus.SCANNING, ScannerStatus.RECOGNISING, ScannerStatus.SOLVING -> "#4F8BFF"
            ScannerStatus.RESULT_FOUND -> "#34D399"
            ScannerStatus.PAUSED -> "#FBBF24"
            ScannerStatus.RECOGNITION_FAILED -> "#F87171"
            else -> "#94A3B8"
        }
        (statusDot?.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))

        pauseBtn?.setImageResource(
            if (snapshot.isPaused) android.R.drawable.ic_media_play
            else android.R.drawable.ic_media_pause
        )
        pauseBtn?.contentDescription = context.getString(
            if (snapshot.isPaused) R.string.scanner_resume else R.string.scanner_pause
        )

        val result = snapshot.latestResult
        if (snapshot.status == ScannerStatus.RESULT_FOUND && result != null) {
            showAnswerPill(result)
        } else if (snapshot.status == ScannerStatus.SCANNING && result == null) {
            pillContainer?.visibility = View.GONE
        }
    }

    private fun showAnswerPill(result: MathSolveResult.Success) {
        currentAnswerForCopy = result.answer
        val subjTag = if (result.subject != SubjectCategory.MATHEMATICS && result.subject != SubjectCategory.AUTO) {
            "[${result.subject.displayName}] "
        } else ""
        pillExprText?.text = "$subjTag${result.interpretedExpression}"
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
        statusDot = null
        statusLabel = null
        pauseBtn = null
        pillContainer = null
        pillExprText = null
        pillAnswerText = null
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
