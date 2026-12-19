package com.example.scanner

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Independent persistence and state store strictly for the floating overlay's own visual
 * position and collapsed state.
 *
 * Completely decoupled from [SelectionController] / [SelectionZoneManager]:
 * moving or collapsing the overlay NEVER reads, writes, or modifies selection coordinates,
 * and modifying the selection rectangle NEVER reads, writes, or moves the overlay.
 *
 * Continues using existing SharedPreferences keys (`overlay_x`, `overlay_y`, `overlay_collapsed`)
 * inside `quizpilot_overlay_state` so existing user positions migrate seamlessly without data loss.
 */
object OverlayPositionStore {

    const val PREFS_NAME = "quizpilot_overlay_state"
    private const val KEY_OVERLAY_X = "overlay_x"
    private const val KEY_OVERLAY_Y = "overlay_y"
    private const val KEY_COLLAPSED = "overlay_collapsed"

    @Volatile
    private var appContext: Context? = null

    private val _prefs = MutableStateFlow(OverlayUiPrefs())
    val prefs: StateFlow<OverlayUiPrefs> = _prefs.asStateFlow()

    fun attach(context: Context) {
        val ctx = context.applicationContext
        if (appContext != null) return
        appContext = ctx
        loadFromPrefs(ctx)
    }

    fun getCurrent(): OverlayUiPrefs = _prefs.value

    fun savePosition(x: Int, y: Int) {
        val updated = _prefs.value.copy(lastX = x, lastY = y)
        _prefs.value = updated
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putInt(KEY_OVERLAY_X, x)
            ?.putInt(KEY_OVERLAY_Y, y)
            ?.apply()
    }

    fun saveCollapsed(collapsed: Boolean) {
        val updated = _prefs.value.copy(isCollapsed = collapsed)
        _prefs.value = updated
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putBoolean(KEY_COLLAPSED, collapsed)
            ?.apply()
    }

    private fun loadFromPrefs(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val x = sp.getInt(KEY_OVERLAY_X, Int.MIN_VALUE)
        val y = sp.getInt(KEY_OVERLAY_Y, Int.MIN_VALUE)
        val collapsed = sp.getBoolean(KEY_COLLAPSED, false)
        _prefs.value = OverlayUiPrefs(lastX = x, lastY = y, isCollapsed = collapsed)
    }

    fun resetForTest() {
        _prefs.value = OverlayUiPrefs()
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.remove(KEY_OVERLAY_X)
            ?.remove(KEY_OVERLAY_Y)
            ?.remove(KEY_COLLAPSED)
            ?.apply()
    }
}
