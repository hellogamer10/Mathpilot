package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MathPilotApp
import com.example.data.AppSettings
import com.example.data.HistoryEntry
import com.example.data.ThemeMode
import com.example.knowledge.QuizSolverCoordinator
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory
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

    private val _isSolving = MutableStateFlow(false)
    val isSolving: StateFlow<Boolean> = _isSolving.asStateFlow()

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
            _manualError.value = "Enter a math expression or quiz question to solve."
            return
        }
        viewModelScope.launch {
            _isSolving.value = true
            try {
                val curSettings = settings.value
                val dispatcher = if (curSettings.offlineOnlyMode) Dispatchers.Default else Dispatchers.IO
                val result = withContext(dispatcher) {
                    QuizSolverCoordinator.solveManual(
                        rawInput = raw,
                        source = ProblemSource.MANUAL,
                        confidence = null,
                        selectedSubjectOverride = curSettings.selectedSubject,
                        offlineOnlyMode = curSettings.offlineOnlyMode,
                        angleUnitDegrees = curSettings.angleUnitDegrees
                    )
                }
                when (result) {
                    is MathSolveResult.Success -> {
                        _manualError.value = null
                        _activeSolution.value = result
                        scannerRepo.setManualOrCorrectedResult(result)
                        if (curSettings.saveHistoryEnabled) {
                            historyRepo.saveSolution(result)
                        }
                    }
                    is MathSolveResult.Failure -> {
                        _manualError.value = result.reason
                    }
                }
            } finally {
                _isSolving.value = false
            }
        }
    }

    fun correctOcrAndSolve(correctedExpression: String) {
        val trimmed = correctedExpression.trim()
        if (trimmed.isEmpty()) {
            _manualError.value = "Corrected question or expression cannot be empty."
            return
        }
        viewModelScope.launch {
            _isSolving.value = true
            try {
                val curSettings = settings.value
                val prevSource = _activeSolution.value?.source ?: ProblemSource.SCREEN_SCAN
                val dispatcher = if (curSettings.offlineOnlyMode) Dispatchers.Default else Dispatchers.IO
                val result = withContext(dispatcher) {
                    QuizSolverCoordinator.solveManual(
                        rawInput = trimmed,
                        source = prevSource,
                        confidence = 1.0f,
                        selectedSubjectOverride = curSettings.selectedSubject,
                        offlineOnlyMode = curSettings.offlineOnlyMode,
                        angleUnitDegrees = curSettings.angleUnitDegrees
                    )
                }
                when (result) {
                    is MathSolveResult.Success -> {
                        _manualError.value = null
                        _activeSolution.value = result
                        scannerRepo.setManualOrCorrectedResult(result)
                        if (curSettings.saveHistoryEnabled) {
                            historyRepo.saveSolution(result)
                        }
                    }
                    is MathSolveResult.Failure -> {
                        _manualError.value = result.reason
                    }
                }
            } finally {
                _isSolving.value = false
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
            isEquation = entry.interpretedExpression.contains('='),
            subject = entry.subject,
            questionType = entry.questionType,
            explanation = entry.explanation,
            sources = entry.sources,
            isUncertain = entry.isUncertain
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

    fun setOfflineOnlyMode(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setOfflineOnlyMode(enabled) }
    }

    fun setAngleUnitDegrees(degrees: Boolean) {
        viewModelScope.launch { settingsRepo.setAngleUnitDegrees(degrees) }
    }

    fun setSelectedSubject(subject: SubjectCategory) {
        viewModelScope.launch { settingsRepo.setSelectedSubject(subject) }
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
