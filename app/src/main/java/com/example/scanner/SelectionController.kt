package com.example.scanner

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * Independent controller responsible strictly for OCR selection rectangle state:
 * - Selected rectangle geometry (normalized ratios [0f..1f])
 * - Permanent (GREEN #22C55E) vs Temporary (RED #EF4444) mode rules
 * - Persistence and restoration across restarts, orientation, and density changes
 * - Draw/edit mode state
 *
 * Strictly decoupled from overlay position/visibility and OCR/screen-analysis execution.
 */
object SelectionController {

    val activeZone: StateFlow<SelectionZone?> get() = SelectionZoneManager.activeZone
    val isDrawModeActive: StateFlow<Boolean> get() = SelectionZoneManager.isDrawModeActive
    val isEditModeActive: StateFlow<Boolean> get() = SelectionZoneManager.isEditModeActive

    fun attach(context: Context) {
        SelectionZoneManager.attach(context)
    }

    fun getCurrentZone(): SelectionZone? = SelectionZoneManager.getCurrentZone()

    fun snapshot(screenMetrics: ScreenMetricsSnapshot): SelectionBoundsSnapshot {
        val zone = getCurrentZone()
        val drawMode = SelectionZoneManager.isDrawModeActive.value
        val editMode = SelectionZoneManager.isEditModeActive.value
        val normRect = zone?.normalizedClamped()?.let {
            RectF(it.leftRatio, it.topRatio, it.rightRatio, it.bottomRatio)
        }
        val screenRect = zone?.toScreenRectF(screenMetrics.rawWidthPx, screenMetrics.rawHeightPx)?.let { r ->
            Rect(
                r.left.roundToInt(),
                r.top.roundToInt(),
                r.right.roundToInt(),
                r.bottom.roundToInt()
            )
        }
        val snap = SelectionBoundsSnapshot(
            mode = zone?.mode ?: SelectionMode.NONE,
            normalizedRect = normRect,
            screenRect = screenRect,
            isDrawMode = drawMode,
            isEditMode = editMode
        )
        CoordinateDiagnosticsState.updateSelectionBounds(snap)
        return snap
    }

    fun setSelectionFromScreenRect(
        rect: RectF,
        screenWidth: Int,
        screenHeight: Int,
        mode: SelectionMode,
        ownerQuestionFingerprint: String? = null
    ): SelectionZone? {
        val saved = SelectionZoneManager.setZoneFromScreenRect(
            rect = rect,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            mode = mode,
            ownerQuestionFingerprint = ownerQuestionFingerprint
        )
        publishDiagnostics(screenWidth, screenHeight)
        return saved
    }

    fun updateSelectionRect(rect: RectF, screenWidth: Int, screenHeight: Int): SelectionZone? {
        val updated = SelectionZoneManager.updateZoneRect(rect, screenWidth, screenHeight)
        publishDiagnostics(screenWidth, screenHeight)
        return updated
    }

    fun onSelectButtonPressed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SelectButtonPressOutcome {
        return SelectionZoneManager.onSelectAreaButtonPressed(nowElapsedMs)
    }

    fun enterEditMode() {
        SelectionZoneManager.enterEditMode()
    }

    fun exitInteractiveModes() {
        SelectionZoneManager.exitInteractiveModes()
    }

    fun clearSelection(screenWidth: Int = 0, screenHeight: Int = 0) {
        SelectionZoneManager.clearZone()
        if (screenWidth > 0 && screenHeight > 0) {
            publishDiagnostics(screenWidth, screenHeight)
        } else {
            CoordinateDiagnosticsState.updateSelectionBounds(SelectionBoundsSnapshot())
        }
    }

    fun onQuestionFingerprintDetected(newFingerprint: String?): Boolean {
        return SelectionZoneManager.onQuestionFingerprintDetected(newFingerprint)
    }

    private fun publishDiagnostics(screenWidth: Int, screenHeight: Int) {
        val current = CoordinateDiagnosticsState.state.value.screenMetrics
        val metrics = if (screenWidth > 0 && screenHeight > 0) {
            current.copy(rawWidthPx = screenWidth, rawHeightPx = screenHeight)
        } else {
            current
        }
        snapshot(metrics)
    }
}
