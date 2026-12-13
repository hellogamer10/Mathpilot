package com.example.math

/**
 * Source of a solved mathematical problem.
 */
enum class ProblemSource {
    SCREEN_SCAN,
    MANUAL
}

/**
 * Immutable result returned by [MathEngine.solve].
 */
sealed interface MathSolveResult {
    data class Success(
        val rawInput: String,
        val interpretedExpression: String,
        val answer: String,
        val exactFraction: String? = null,
        val steps: List<String>,
        val confidence: Float? = null,
        val source: ProblemSource = ProblemSource.MANUAL,
        val isEquation: Boolean = false
    ) : MathSolveResult

    data class Failure(
        val rawInput: String,
        val interpretedExpression: String?,
        val reason: String
    ) : MathSolveResult
}
