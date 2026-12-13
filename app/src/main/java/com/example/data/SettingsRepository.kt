package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.mathPilotDataStore by preferencesDataStore(name = "mathpilot_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SCAN_INTERVAL = intPreferencesKey("scan_interval_sec")
        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val HAPTIC_ENABLED = booleanPreferencesKey("haptic_enabled")
        val SAVE_HISTORY = booleanPreferencesKey("save_history")
    }

    val settingsFlow: Flow<AppSettings> = context.mathPilotDataStore.data.map { prefs ->
        val themeStr = prefs[Keys.THEME_MODE] ?: ThemeMode.DARK.name
        val theme = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.DARK)
        AppSettings(
            themeMode = theme,
            scanIntervalSeconds = (prefs[Keys.SCAN_INTERVAL] ?: 5).coerceIn(2, 30),
            overlayEnabled = prefs[Keys.OVERLAY_ENABLED] ?: true,
            hapticFeedbackEnabled = prefs[Keys.HAPTIC_ENABLED] ?: true,
            saveHistoryEnabled = prefs[Keys.SAVE_HISTORY] ?: true
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.mathPilotDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setScanIntervalSeconds(seconds: Int) {
        context.mathPilotDataStore.edit { it[Keys.SCAN_INTERVAL] = seconds.coerceIn(2, 30) }
    }

    suspend fun setOverlayEnabled(enabled: Boolean) {
        context.mathPilotDataStore.edit { it[Keys.OVERLAY_ENABLED] = enabled }
    }

    suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        context.mathPilotDataStore.edit { it[Keys.HAPTIC_ENABLED] = enabled }
    }

    suspend fun setSaveHistoryEnabled(enabled: Boolean) {
        context.mathPilotDataStore.edit { it[Keys.SAVE_HISTORY] = enabled }
    }
}
