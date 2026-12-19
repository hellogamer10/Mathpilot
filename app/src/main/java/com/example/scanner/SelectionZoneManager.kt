package com.example.scanner

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Selection restriction mode for the floating Select Area tool.
 */
enum class SelectionMode(val displayLabel: String) {
    NONE("Off"),
    PERMANENT("Permanent"),
    TEMPORARY("Temporary")
}

/**
 * Represents ONE full rectangular OCR selection zone stored in normalized screen ratios [0f..1f]
 * so display density, overlay movement, and orientation changes keep coordinates aligned.
 */
data class SelectionZone(
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float,
    val mode: SelectionMode,
    val ownerQuestionFingerprint: String? = null,
    val updatedAtMillis: Long = System.currentTimeMillis()
) {
    fun normalizedClamped(): SelectionZone {
        val l = min(leftRatio, rightRatio).coerceIn(0f, 1f)
        val r = max(leftRatio, rightRatio).coerceIn(0f, 1f)
        val t = min(topRatio, bottomRatio).coerceIn(0f, 1f)
        val b = max(topRatio, bottomRatio).coerceIn(0f, 1f)
        return copy(leftRatio = l, topRatio = t, rightRatio = r, bottomRatio = b)
    }

    fun isValid(minSpanRatio: Float = 0.03f): Boolean {
        if (mode == SelectionMode.NONE) return false
        val n = normalizedClamped()
        return (n.rightRatio - n.leftRatio) >= minSpanRatio &&
            (n.bottomRatio - n.topRatio) >= minSpanRatio
    }

    fun toBitmapRect(bitmapWidth: Int, bitmapHeight: Int): Rect {
        val n = normalizedClamped()
        val l = (n.leftRatio * bitmapWidth).roundToInt().coerceIn(0, (bitmapWidth - 1).coerceAtLeast(0))
        val t = (n.topRatio * bitmapHeight).roundToInt().coerceIn(0, (bitmapHeight - 1).coerceAtLeast(0))
        val r = (n.rightRatio * bitmapWidth).roundToInt().coerceIn((l + 1).coerceAtMost(bitmapWidth.coerceAtLeast(1)), bitmapWidth.coerceAtLeast(1))
        val b = (n.bottomRatio * bitmapHeight).roundToInt().coerceIn((t + 1).coerceAtMost(bitmapHeight.coerceAtLeast(1)), bitmapHeight.coerceAtLeast(1))
        return Rect(l, t, r, b)
    }

    fun toScreenRectF(screenWidth: Int, screenHeight: Int): RectF {
        val n = normalizedClamped()
        return RectF(
            n.leftRatio * screenWidth,
            n.topRatio * screenHeight,
            n.rightRatio * screenWidth,
            n.bottomRatio * screenHeight
        )
    }

    fun identityKey(): String {
        if (mode == SelectionMode.NONE) return "FULL"
        val n = normalizedClamped()
        return "${mode.name}:${pct(n.leftRatio)}_${pct(n.topRatio)}_${pct(n.rightRatio)}_${pct(n.bottomRatio)}"
    }

    fun overlaps(other: Rect, screenWidth: Int, screenHeight: Int): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        val s = toScreenRectF(screenWidth, screenHeight)
        return RectF.intersects(s, RectF(other))
    }

    private fun pct(v: Float): Int = (v * 100f).roundToInt()
}

sealed interface SelectButtonPressOutcome {
    /** No active zone — open interactive drawing mode so user can draw one rectangle. */
    data object OpenDrawMode : SelectButtonPressOutcome

    /** First press while a zone is active — warns user a second press clears, or opens edit via popup. */
    data class FirstPressArmed(val mode: SelectionMode) : SelectButtonPressOutcome

    /** Second press on Select Area button within window — clears and deactivates active zone. */
    data class ClearedZone(val previousMode: SelectionMode) : SelectButtonPressOutcome
}

data class OverlayUiPrefs(
    val lastX: Int = Int.MIN_VALUE,
    val lastY: Int = Int.MIN_VALUE,
    val isCollapsed: Boolean = false
)

/**
 * Single source of truth for QuizPilot's Select Area rectangle (Permanent green / Temporary red)
 * and persisted overlay position/collapsed state.
 *
 * Rules enforced:
 * - Permanent (GREEN corners): stays active across question changes; clears ONLY on explicit
 *   double-press of the Select Area button (or explicit clearZone()).
 * - Temporary (RED corners): stays active during current question (survives OCR refresh, overlay
 *   movement, identical question re-scan); auto-clears ONLY when a genuinely new question fingerprint
 *   arrives, or on double-press of the Select Area button.
 */
object SelectionZoneManager {

    const val PREFS_NAME = "quizpilot_overlay_state"
    const val ANSWER_NOT_HERE_MESSAGE = "Answer not here"
    const val DOUBLE_PRESS_WINDOW_MS = 1800L

    private const val KEY_MODE = "sel_mode"
    private const val KEY_LEFT = "sel_left"
    private const val KEY_TOP = "sel_top"
    private const val KEY_RIGHT = "sel_right"
    private const val KEY_BOTTOM = "sel_bottom"
    private const val KEY_OWNER_FP = "sel_owner_fp"
    private const val KEY_OVERLAY_X = "overlay_x"
    private const val KEY_OVERLAY_Y = "overlay_y"
    private const val KEY_COLLAPSED = "overlay_collapsed"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastSelectButtonPressMs: Long = -1L

    private val _activeZone = MutableStateFlow<SelectionZone?>(null)
    val activeZone: StateFlow<SelectionZone?> = _activeZone.asStateFlow()

    private val _isDrawModeActive = MutableStateFlow(false)
    val isDrawModeActive: StateFlow<Boolean> = _isDrawModeActive.asStateFlow()

    private val _isEditModeActive = MutableStateFlow(false)
    val isEditModeActive: StateFlow<Boolean> = _isEditModeActive.asStateFlow()

    private val _overlayPrefs = MutableStateFlow(OverlayUiPrefs())
    val overlayPrefs: StateFlow<OverlayUiPrefs> = _overlayPrefs.asStateFlow()

    fun attach(context: Context) {
        val ctx = context.applicationContext
        if (appContext != null) return
        appContext = ctx
        loadFromPrefs(ctx)
    }

    fun getCurrentZone(): SelectionZone? = _activeZone.value?.takeIf { it.isValid() }

    fun setZoneFromScreenRect(
        rect: RectF,
        screenWidth: Int,
        screenHeight: Int,
        mode: SelectionMode,
        ownerQuestionFingerprint: String? = null
    ): SelectionZone? {
        if (mode == SelectionMode.NONE || screenWidth <= 0 || screenHeight <= 0) {
            clearZone()
            return null
        }
        val zone = SelectionZone(
            leftRatio = (min(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            topRatio = (min(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            rightRatio = (max(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            bottomRatio = (max(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            mode = mode,
            ownerQuestionFingerprint = if (mode == SelectionMode.TEMPORARY) ownerQuestionFingerprint else null,
            updatedAtMillis = System.currentTimeMillis()
        ).normalizedClamped()

        if (!zone.isValid()) return null
        _activeZone.value = zone
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        lastSelectButtonPressMs = -1L
        persistZone(zone)
        return zone
    }

    fun setZoneDirect(zone: SelectionZone?) {
        if (zone == null || !zone.isValid()) {
            clearZone()
            return
        }
        val normalized = zone.normalizedClamped().copy(
            ownerQuestionFingerprint = if (zone.mode == SelectionMode.TEMPORARY) zone.ownerQuestionFingerprint else null,
            updatedAtMillis = System.currentTimeMillis()
        )
        _activeZone.value = normalized
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        persistZone(normalized)
    }

    fun updateZoneRect(rect: RectF, screenWidth: Int, screenHeight: Int): SelectionZone? {
        val current = _activeZone.value ?: return null
        if (screenWidth <= 0 || screenHeight <= 0) return current
        val updated = current.copy(
            leftRatio = (min(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            topRatio = (min(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            rightRatio = (max(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            bottomRatio = (max(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            updatedAtMillis = System.currentTimeMillis()
        ).normalizedClamped()
        if (!updated.isValid()) return current
        _activeZone.value = updated
        persistZone(updated)
        return updated
    }

    fun updateMode(mode: SelectionMode, currentQuestionFingerprint: String? = null) {
        val current = _activeZone.value ?: return
        if (mode == SelectionMode.NONE) {
            clearZone()
            return
        }
        val updated = current.copy(
            mode = mode,
            ownerQuestionFingerprint = if (mode == SelectionMode.TEMPORARY) {
                currentQuestionFingerprint ?: current.ownerQuestionFingerprint
            } else null,
            updatedAtMillis = System.currentTimeMillis()
        )
        _activeZone.value = updated
        persistZone(updated)
    }

    fun enterDrawMode() {
        _isEditModeActive.value = false
        _isDrawModeActive.value = true
    }

    fun enterEditMode() {
        if (getCurrentZone() == null) {
            enterDrawMode()
            return
        }
        _isDrawModeActive.value = false
        _isEditModeActive.value = true
    }

    fun exitInteractiveModes() {
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
    }

    /**
     * Explicit button-based press handler:
     * - No active zone: opens single-rectangle draw mode.
     * - Active zone, 1st press: arms clearing (caller can show toast "Press Area again to clear").
     * - Active zone, 2nd press within [DOUBLE_PRESS_WINDOW_MS]: clears & deactivates the zone.
     *
     * NOTE: Only presses of the Select Area button call this — never screen double-taps.
     */
    fun onSelectAreaButtonPressed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SelectButtonPressOutcome {
        val current = getCurrentZone()
        if (current == null) {
            lastSelectButtonPressMs = -1L
            enterDrawMode()
            return SelectButtonPressOutcome.OpenDrawMode
        }
        val prev = lastSelectButtonPressMs
        if (prev >= 0L && abs(nowElapsedMs - prev) <= DOUBLE_PRESS_WINDOW_MS) {
            val prevMode = current.mode
            clearZone()
            return SelectButtonPressOutcome.ClearedZone(prevMode)
        }
        lastSelectButtonPressMs = nowElapsedMs
        return SelectButtonPressOutcome.FirstPressArmed(current.mode)
    }

    fun clearZone() {
        _activeZone.value = null
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        lastSelectButtonPressMs = -1L
        persistZone(null)
    }

    /**
     * Called when a question fingerprint is detected inside the OCR pipeline.
     * - PERMANENT zone: NEVER auto-cleared.
     * - TEMPORARY zone: binds to the first detected question fingerprint; auto-clears ONLY when
     *   a genuinely DIFFERENT non-blank fingerprint arrives.
     *
     * Returns true if a Temporary zone was automatically cleared.
     */
    fun onQuestionFingerprintDetected(newFingerprint: String?): Boolean {
        val current = getCurrentZone() ?: return false
        if (current.mode != SelectionMode.TEMPORARY) return false
        val fp = newFingerprint?.takeIf { it.isNotBlank() } ?: return false
        val owner = current.ownerQuestionFingerprint?.takeIf { it.isNotBlank() }
        if (owner == null) {
            val bound = current.copy(ownerQuestionFingerprint = fp)
            _activeZone.value = bound
            persistZone(bound)
            return false
        }
        if (owner != fp) {
            clearZone()
            return true
        }
        return false
    }

    fun saveOverlayPosition(x: Int, y: Int) {
        val updated = _overlayPrefs.value.copy(lastX = x, lastY = y)
        _overlayPrefs.value = updated
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putInt(KEY_OVERLAY_X, x)
            ?.putInt(KEY_OVERLAY_Y, y)
            ?.apply()
    }

    fun saveOverlayCollapsed(collapsed: Boolean) {
        val updated = _overlayPrefs.value.copy(isCollapsed = collapsed)
        _overlayPrefs.value = updated
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putBoolean(KEY_COLLAPSED, collapsed)
            ?.apply()
    }

    private fun loadFromPrefs(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val x = prefs.getInt(KEY_OVERLAY_X, Int.MIN_VALUE)
        val y = prefs.getInt(KEY_OVERLAY_Y, Int.MIN_VALUE)
        val collapsed = prefs.getBoolean(KEY_COLLAPSED, false)
        _overlayPrefs.value = OverlayUiPrefs(lastX = x, lastY = y, isCollapsed = collapsed)

        val modeName = prefs.getString(KEY_MODE, SelectionMode.NONE.name) ?: SelectionMode.NONE.name
        val mode = runCatching { SelectionMode.valueOf(modeName) }.getOrDefault(SelectionMode.NONE)
        if (mode != SelectionMode.NONE) {
            val loaded = SelectionZone(
                leftRatio = prefs.getFloat(KEY_LEFT, 0f),
                topRatio = prefs.getFloat(KEY_TOP, 0f),
                rightRatio = prefs.getFloat(KEY_RIGHT, 0f),
                bottomRatio = prefs.getFloat(KEY_BOTTOM, 0f),
                mode = mode,
                ownerQuestionFingerprint = prefs.getString(KEY_OWNER_FP, null)
            ).normalizedClamped()
            if (loaded.isValid()) {
                _activeZone.value = loaded
            }
        }
    }

    private fun persistZone(zone: SelectionZone?) {
        val editor = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit() ?: return
        if (zone == null || !zone.isValid()) {
            editor.putString(KEY_MODE, SelectionMode.NONE.name)
                .remove(KEY_LEFT)
                .remove(KEY_TOP)
                .remove(KEY_RIGHT)
                .remove(KEY_BOTTOM)
                .remove(KEY_OWNER_FP)
                .apply()
        } else {
            editor.putString(KEY_MODE, zone.mode.name)
                .putFloat(KEY_LEFT, zone.leftRatio)
                .putFloat(KEY_TOP, zone.topRatio)
                .putFloat(KEY_RIGHT, zone.rightRatio)
                .putFloat(KEY_BOTTOM, zone.bottomRatio)
                .putString(KEY_OWNER_FP, zone.ownerQuestionFingerprint)
                .apply()
        }
    }

    fun resetForTest() {
        _activeZone.value = null
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        _overlayPrefs.value = OverlayUiPrefs()
        lastSelectButtonPressMs = -1L
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
    }
}
