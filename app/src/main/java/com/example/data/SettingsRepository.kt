package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.math.SubjectCategory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// Keep DataStore file name stable so upgrading from MathPilot preserves user settings.
private val Context.quizPilotDataStore by preferencesDataStore(name = "mathpilot_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SCAN_INTERVAL = intPreferencesKey("scan_interval_sec")
        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val HAPTIC_ENABLED = booleanPreferencesKey("haptic_enabled")
        val SAVE_HISTORY = booleanPreferencesKey("save_history")
        val AUTO_SELECT_ANSWER = booleanPreferencesKey("auto_select_answer")
        val AUTO_CALC_FROM_START = booleanPreferencesKey("auto_calc_from_start")
        val OFFLINE_ONLY_MODE = booleanPreferencesKey("offline_only_mode")
        val ANGLE_UNIT_DEGREES = booleanPreferencesKey("angle_unit_degrees")
        val SELECTED_SUBJECT = stringPreferencesKey("selected_subject")
    }

    val settingsFlow: Flow<AppSettings> = context.quizPilotDataStore.data.map { prefs ->
        val themeStr = prefs[Keys.THEME_MODE] ?: ThemeMode.DARK.name
        val theme = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.DARK)
        val subjStr = prefs[Keys.SELECTED_SUBJECT] ?: SubjectCategory.AUTO.name
        val subject = runCatching { SubjectCategory.valueOf(subjStr) }.getOrDefault(SubjectCategory.AUTO)
        AppSettings(
            themeMode = theme,
            scanIntervalSeconds = (prefs[Keys.SCAN_INTERVAL] ?: 5).coerceIn(2, 30),
            overlayEnabled = prefs[Keys.OVERLAY_ENABLED] ?: true,
            hapticFeedbackEnabled = prefs[Keys.HAPTIC_ENABLED] ?: true,
            saveHistoryEnabled = prefs[Keys.SAVE_HISTORY] ?: true,
            autoSelectAnswerEnabled = prefs[Keys.AUTO_SELECT_ANSWER] ?: true,
            autoCalculateFromStart = prefs[Keys.AUTO_CALC_FROM_START] ?: true,
            offlineOnlyMode = prefs[Keys.OFFLINE_ONLY_MODE] ?: false,
            angleUnitDegrees = prefs[Keys.ANGLE_UNIT_DEGREES] ?: true,
            selectedSubject = subject
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.quizPilotDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setScanIntervalSeconds(seconds: Int) {
        context.quizPilotDataStore.edit { it[Keys.SCAN_INTERVAL] = seconds.coerceIn(2, 30) }
    }

    suspend fun setOverlayEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.OVERLAY_ENABLED] = enabled }
    }

    suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.HAPTIC_ENABLED] = enabled }
    }

    suspend fun setSaveHistoryEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.SAVE_HISTORY] = enabled }
    }

    suspend fun setAutoSelectAnswerEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_SELECT_ANSWER] = enabled }
    }

    suspend fun setAutoCalculateFromStart(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_CALC_FROM_START] = enabled }
    }

    suspend fun setOfflineOnlyMode(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.OFFLINE_ONLY_MODE] = enabled }
    }

    suspend fun setAngleUnitDegrees(degrees: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.ANGLE_UNIT_DEGREES] = degrees }
    }

    suspend fun setSelectedSubject(subject: SubjectCategory) {
        context.quizPilotDataStore.edit { it[Keys.SELECTED_SUBJECT] = subject.name }
    }
}
