package com.example.knowledge

import android.graphics.Rect
import com.example.math.MathCandidate
import com.example.math.MathCandidateExtractor
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SubjectCategory

/**
 * Unified solver coordinator for both manual entry and screen OCR frames:
 * 1. Classifies Subject + Question Type (+ optional manual subject override).
 * 2. Routes mathematical inputs through deterministic [MathEngine].
 * 3. Evaluates quantitative Physics/Chemistry/CS via [ScienceAndCsSolver].
 * 4. Solves academic conceptual/MCQ/grammar questions via [OfflineAcademicKnowledgeBase].
 * 5. Falls back to optional key-free Wikipedia lookup ([OnlineKnowledgeClient]) ONLY when
 *    [offlineOnlyMode] is false.
 * 6. Rejects uncertain/visual-only inputs honestly rather than hallucinating an answer.
 */
object QuizSolverCoordinator {

    fun solveManual(
        rawInput: String,
        source: ProblemSource = ProblemSource.MANUAL,
        confidence: Float? = null,
        selectedSubjectOverride: SubjectCategory = SubjectCategory.AUTO,
        offlineOnlyMode: Boolean = false,
        angleUnitDegrees: Boolean = true
    ): MathSolveResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return MathSolveResult.Failure(rawInput, null, "Enter a math expression or quiz question to solve.")
        }

        val classified = SubjectClassifier.classify(trimmed, selectedSubjectOverride)

        // 1. If diagram/chart/map is explicitly referenced and lacks solvable text/numbers
        if (classified.requiresVisualDiagram &&
            !trimmed.contains('=') &&
            trimmed.count { it.isDigit() } < 2
        ) {
            return MathSolveResult.Failure(
                rawInput = rawInput,
                interpretedExpression = classified.cleanedQuestion,
                reason = "This question refers to an unlabeled diagram, chart, or map that cannot be verified from text alone. Edit with the diagram values or dimensions to calculate.",
                subject = classified.subject,
                questionType = QuestionType.VISUAL_DIAGRAM,
                needsManualReview = true
            )
        }

        // 2. Quantitative Math
        val mathAttempt = MathEngine.solve(
            rawInput = classified.cleanedQuestion,
            source = source,
            confidence = confidence,
            angleUnitDegrees = angleUnitDegrees
        )

        if (mathAttempt is MathSolveResult.Success) {
            val matchedChoice = matchMcqOptionByTextOrValue(mathAttempt.answer, classified.options)
            val resolvedSubject = if (selectedSubjectOverride != SubjectCategory.AUTO) {
                selectedSubjectOverride
            } else if (classified.subject != SubjectCategory.GENERAL_KNOWLEDGE) {
                classified.subject
            } else {
                SubjectCategory.MATHEMATICS
            }
            return mathAttempt.copy(
                rawInput = rawInput,
                answer = matchedChoice?.let { "${it.label}) ${it.text}" } ?: mathAttempt.answer,
                subject = resolvedSubject,
                questionType = classified.questionType
            )
        }

        // 3. Quantitative Physics / Chemistry / CS solver
        ScienceAndCsSolver.trySolve(trimmed, classified, source, confidence)?.let { sci ->
            val matchedChoice = matchMcqOptionByTextOrValue(sci.answer, classified.options)
            return sci.copy(answer = matchedChoice?.let { "${it.label}) ${it.text}" } ?: sci.answer)
        }

        // 4. Built-in Offline Academic Knowledge Base
        OfflineAcademicKnowledgeBase.trySolve(trimmed, classified, source, confidence)?.let { return it }

        // 5. Optional Key-Free Online Wikimedia Research (ONLY if Offline-Only Mode is OFF)
        if (!offlineOnlyMode) {
            OnlineKnowledgeClient.lookupQuestion(
                rawInput = trimmed,
                classified = classified,
                source = source,
                confidence = confidence,
                offlineOnlyMode = false
            )?.let { return it }
        }

        val offlineHint = if (offlineOnlyMode) {
            " Offline-Only Mode is ON—disable it in Settings to search public Wikipedia summaries, or edit/rephrase the question."
        } else {
            " Try rephrasing with clearer keywords or check your connection."
        }
        return MathSolveResult.Failure(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            reason = "Unable to verify an answer for this ${classified.subject.displayName} question without guessing.$offlineHint",
            subject = classified.subject,
            questionType = classified.questionType,
            needsManualReview = true
        )
    }

    /**
     * Full-screen OCR pipeline: first checks high-confidence mathematical expressions/equations,
     * then checks multi-line academic / quiz questions on screen.
     */
    fun solveFromOcrLines(
        lines: List<Pair<String, android.graphics.Rect?>>,
        frameWidth: Int,
        frameHeight: Int,
        lineConfidences: Map<String, Float>?,
        selectedSubjectOverride: SubjectCategory = SubjectCategory.AUTO,
        offlineOnlyMode: Boolean = false,
        angleUnitDegrees: Boolean = true
    ): List<MathCandidate> {
        val mathCandidates = MathCandidateExtractor.extractCandidates(
            lines = lines,
            source = ProblemSource.SCREEN_SCAN,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            lineConfidences = lineConfidences,
            angleUnitDegrees = angleUnitDegrees
        )
        if (mathCandidates.isNotEmpty() &&
            (selectedSubjectOverride == SubjectCategory.AUTO || selectedSubjectOverride == SubjectCategory.MATHEMATICS)
        ) {
            return if (selectedSubjectOverride == SubjectCategory.AUTO) {
                mathCandidates
            } else {
                mathCandidates.map { c ->
                    c.copy(solution = c.solution.copy(subject = selectedSubjectOverride))
                }
            }
        }

        // Assemble primary quiz question block from prominent center-screen lines (ignoring header/footer noise)
        val filteredLines = lines.mapNotNull { (text, box) ->
            val t = text.trim()
            if (t.length < 4) return@mapNotNull null
            if (box != null && frameHeight > 0) {
                val cy = box.centerY().toFloat() / frameHeight.toFloat()
                if (cy < 0.06f || cy > 0.90f) return@mapNotNull null
            }
            t to box
        }

        // Try single-line quantitative science / knowledge prompts
        for ((text, box) in filteredLines) {
            if (text.length < 10) continue
            val conf = lineConfidences?.get(text)
            val solved = solveManual(
                rawInput = text,
                source = ProblemSource.SCREEN_SCAN,
                confidence = conf,
                selectedSubjectOverride = selectedSubjectOverride,
                offlineOnlyMode = offlineOnlyMode,
                angleUnitDegrees = angleUnitDegrees
            )
            if (solved is MathSolveResult.Success) {
                return listOf(MathCandidate(text, solved, 25, box))
            }
        }

        // Try combined multi-line question block (e.g. wrapped quiz question + options)
        if (filteredLines.size >= 2) {
            val combinedBlock = filteredLines
                .sortedBy { it.second?.top ?: 0 }
                .distinctBy { it.first }
                .take(8)
                .joinToString("\n") { it.first }
            val unionBox = filteredLines.firstNotNullOfOrNull { it.second }?.let { first ->
                Rect(first).apply {
                    filteredLines.forEach { (_, b) -> if (b != null) union(b) }
                }
            }
            val solvedBlock = solveManual(
                rawInput = combinedBlock,
                source = ProblemSource.SCREEN_SCAN,
                confidence = lineConfidences?.values?.takeIf { it.isNotEmpty() }?.average()?.toFloat(),
                selectedSubjectOverride = selectedSubjectOverride,
                offlineOnlyMode = offlineOnlyMode,
                angleUnitDegrees = angleUnitDegrees
            )
            if (solvedBlock is MathSolveResult.Success) {
                return listOf(MathCandidate(combinedBlock, solvedBlock, 20, unionBox))
            }
        }

        return mathCandidates
    }

    private fun matchMcqOptionByTextOrValue(answer: String, options: List<QuizOption>): QuizOption? {
        if (options.isEmpty()) return null
        val ansLower = answer.trim().lowercase()
        val rhs = ansLower.substringAfter('=').trim()
        return options.firstOrNull { opt ->
            val o = opt.text.trim().lowercase()
            o == ansLower || o == rhs || ansLower.startsWith("$o ")
        }
    }

}
