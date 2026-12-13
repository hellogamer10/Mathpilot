package com.example.data

import com.example.math.SubjectCategory

enum class ThemeMode {
    DARK,
    LIGHT,
    SYSTEM
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val scanIntervalSeconds: Int = 5,
    val overlayEnabled: Boolean = true,
    val hapticFeedbackEnabled: Boolean = true,
    val saveHistoryEnabled: Boolean = true,
    val autoSelectAnswerEnabled: Boolean = true,
    val autoCalculateFromStart: Boolean = true,
    val offlineOnlyMode: Boolean = false,
    val angleUnitDegrees: Boolean = true,
    val selectedSubject: SubjectCategory = SubjectCategory.AUTO
)
