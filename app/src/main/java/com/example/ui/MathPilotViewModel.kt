package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MathPilotApp
import com.example.data.AppSettings
import com.example.data.HistoryEntry
import com.example.data.ThemeMode
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MathPilotViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as MathPilotApp
    private val settingsRepo = app.settingsRepository
    private val historyRepo = app.historyRepository
    private val scannerRepo = app.scannerSessionRepository

    val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val scannerSnapshot: StateFlow<ScannerUiSnapshot> = scannerRepo.snapshot

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val historyEntries: StateFlow<List<HistoryEntry>> = historyRepo
        .observeHistory(_searchQuery)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _manualInput = MutableStateFlow("")
    val manualInput: StateFlow<String> = _manualInput.asStateFlow()

    private val _manualError = MutableStateFlow<String?>(null)
    val manualError: StateFlow<String?> = _manualError.asStateFlow()

    private val _activeSolution = MutableStateFlow<MathSolveResult.Success?>(null)
    val activeSolution: StateFlow<MathSolveResult.Success?> = _activeSolution.asStateFlow()

    init {
        viewModelScope.launch {
            scannerRepo.snapshot.collect { snap ->
                if (snap.latestResult != null) {
                    _activeSolution.value = snap.latestResult
                }
            }
        }
    }

    fun updateManualInput(value: String) {
        _manualInput.value = value
        if (_manualError.value != null) _manualError.value = null
    }

    fun appendToken(token: String) {
        _manualInput.value += token
        if (_manualError.value != null) _manualError.value = null
    }

    fun solveManualExpression(inputOverride: String? = null) {
        val raw = (inputOverride ?: _manualInput.value).trim()
        if (raw.isEmpty()) {
            _manualError.value = "Enter an expression or equation to solve."
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                MathEngine.solve(raw, source = ProblemSource.MANUAL, confidence = null)
            }
            when (result) {
                is MathSolveResult.Success -> {
                    _manualError.value = null
                    _activeSolution.value = result
                    scannerRepo.setManualOrCorrectedResult(result)
                    if (settings.value.saveHistoryEnabled) {
                        historyRepo.saveSolution(result)
                    }
                }
                is MathSolveResult.Failure -> {
                    _manualError.value = result.reason
                }
            }
        }
    }

    fun correctOcrAndSolve(correctedExpression: String) {
        val trimmed = correctedExpression.trim()
        if (trimmed.isEmpty()) {
            _manualError.value = "Corrected expression cannot be empty."
            return
        }
        viewModelScope.launch {
            val prevSource = _activeSolution.value?.source ?: ProblemSource.SCREEN_SCAN
            val result = withContext(Dispatchers.Default) {
                MathEngine.solve(trimmed, source = prevSource, confidence = 1.0f)
            }
            when (result) {
                is MathSolveResult.Success -> {
                    _manualError.value = null
                    _activeSolution.value = result
                    scannerRepo.setManualOrCorrectedResult(result)
                    if (settings.value.saveHistoryEnabled) {
                        historyRepo.saveSolution(result)
                    }
                }
                is MathSolveResult.Failure -> {
                    _manualError.value = result.reason
                }
            }
        }
    }

    fun selectHistoryEntry(entry: HistoryEntry) {
        val solution = MathSolveResult.Success(
            rawInput = entry.question,
            interpretedExpression = entry.interpretedExpression,
            answer = entry.answer,
            exactFraction = entry.exactFraction,
            steps = entry.steps,
            confidence = entry.confidence,
            source = entry.source,
            isEquation = entry.interpretedExpression.contains('=')
        )
        _activeSolution.value = solution
        _manualInput.value = entry.question
        _manualError.value = null
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun deleteHistoryEntry(id: Long) {
        viewModelScope.launch { historyRepo.deleteEntry(id) }
    }

    fun clearAllHistory() {
        viewModelScope.launch { historyRepo.clearAll() }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    }

    fun setScanIntervalSeconds(seconds: Int) {
        viewModelScope.launch { settingsRepo.setScanIntervalSeconds(seconds) }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setOverlayEnabled(enabled) }
    }

    fun setHapticFeedbackEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setHapticFeedbackEnabled(enabled) }
    }

    fun setSaveHistoryEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setSaveHistoryEnabled(enabled) }
    }

    fun setAutoSelectAnswerEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoSelectAnswerEnabled(enabled) }
    }

    fun setAutoCalculateFromStart(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoCalculateFromStart(enabled) }
    }

    fun setAppInForeground(inForeground: Boolean) {
        scannerRepo.isAppInForeground = inForeground
    }

    fun onPermissionRequestStarted() {
        scannerRepo.updateStatus(ScannerStatus.REQUESTING_PERMISSION)
    }

    fun onPermissionDenied() {
        scannerRepo.publishFailure("Screen capture permission was cancelled.")
    }
}
