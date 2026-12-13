package com.example.scanner

import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ScannerStatus {
    READY,
    REQUESTING_PERMISSION,
    SCANNING,
    RECOGNISING,
    SOLVING,
    RESULT_FOUND,
    NO_QUESTION_DETECTED,
    RECOGNITION_FAILED,
    PAUSED
}

data class ScannerUiSnapshot(
    val status: ScannerStatus = ScannerStatus.READY,
    val isCaptureActive: Boolean = false,
    val isPaused: Boolean = false,
    val isOverlayVisible: Boolean = false,
    val latestResult: MathSolveResult.Success? = null,
    val detectedHighlights: List<String> = emptyList(),
    val statusDetail: String? = null,
    val lastSelectedAnswer: String? = null,
    val lastScanAtMillis: Long? = null
)

/**
 * Shared in-memory session state between [ScreenCaptureService], [FloatingOverlayController],
 * and the Compose UI. Holds zero bitmaps or screenshots.
 */
class ScannerSessionRepository {
    private val _snapshot = MutableStateFlow(ScannerUiSnapshot())
    val snapshot: StateFlow<ScannerUiSnapshot> = _snapshot.asStateFlow()

    @Volatile
    var isAppInForeground: Boolean = false

    fun updateStatus(status: ScannerStatus, detail: String? = null) {
        _snapshot.update {
            it.copy(
                status = status,
                statusDetail = detail
            )
        }
    }

    fun setCaptureActive(active: Boolean, paused: Boolean = false) {
        _snapshot.update {
            it.copy(
                isCaptureActive = active,
                isPaused = paused,
                lastSelectedAnswer = if (!active) null else it.lastSelectedAnswer,
                status = when {
                    !active -> ScannerStatus.READY
                    paused -> ScannerStatus.PAUSED
                    else -> ScannerStatus.SCANNING
                }
            )
        }
    }

    fun setOverlayVisible(visible: Boolean) {
        _snapshot.update { it.copy(isOverlayVisible = visible) }
    }

    fun publishSolution(
        result: MathSolveResult.Success,
        highlights: List<String>,
        statusDetail: String? = null
    ) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = result,
                detectedHighlights = highlights.take(4),
                statusDetail = statusDetail,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun resetForNextCalculation(selectedAnswer: String) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.SCANNING,
                latestResult = null,
                detectedHighlights = emptyList(),
                lastSelectedAnswer = selectedAnswer,
                statusDetail = "Selected \"$selectedAnswer\" — calculating next from start...",
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishSelectedOnly(selectedAnswer: String) {
        _snapshot.update {
            it.copy(
                lastSelectedAnswer = selectedAnswer,
                statusDetail = "Selected \"$selectedAnswer\" on screen."
            )
        }
    }

    fun publishNoQuestionFound() {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.NO_QUESTION_DETECTED,
                detectedHighlights = emptyList(),
                statusDetail = "No math expression detected on screen.",
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishFailure(reason: String) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RECOGNITION_FAILED,
                statusDetail = reason,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun setManualOrCorrectedResult(result: MathSolveResult.Success) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = result,
                statusDetail = null,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun trimTransientState() {
        _snapshot.update {
            it.copy(detectedHighlights = emptyList())
        }
    }
}
