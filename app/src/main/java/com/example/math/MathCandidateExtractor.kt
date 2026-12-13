package com.example.math

import android.graphics.Rect

data class MathCandidate(
    val rawText: String,
    val solution: MathSolveResult.Success,
    val score: Int,
    val boundingBox: Rect? = null
)

/**
 * Extracts and ranks valid mathematical expressions/equations from raw OCR text lines.
 * Ignores common screen UI noise (clock times like 12:34, battery percentages, URLs, etc.).
 */
object MathCandidateExtractor {

    private val TIME_PATTERN = Regex("""^\d{1,2}:\d{2}(?::\d{2})?(?:\s*[APap][Mm])?$""")
    private val URL_PATTERN = Regex("""https?://|www\.|\.com|\.org|\.net""", RegexOption.IGNORE_CASE)
    private val DATE_SLASH_PATTERN = Regex("""^\d{1,2}/\d{1,2}/\d{2,4}$""")
    private val WORD_MATH_TRIGGER = Regex(
        """\b(sum of|difference between|product of|divide\s+.+\s+by|subtract\s+.+\s+from|add\s+.+\s+(?:and|to)|multiply\s+.+\s+by|percent of|%\s+of)\b""",
        RegexOption.IGNORE_CASE
    )
    private val MATH_OPERATOR_TRIGGER = Regex("""[+\-−×÷*/^=²³⁴⁵⁶⁷⁸⁹½¼¾]""")
    private val HAS_DIGIT = Regex("""\d""")

    fun extractBestCandidate(
        lines: List<Pair<String, Rect?>>,
        source: ProblemSource = ProblemSource.SCREEN_SCAN
    ): MathCandidate? {
        return extractCandidates(lines, source).firstOrNull()
    }

    fun extractCandidates(
        lines: List<Pair<String, Rect?>>,
        source: ProblemSource = ProblemSource.SCREEN_SCAN
    ): List<MathCandidate> {
        val candidates = mutableListOf<MathCandidate>()
        for ((rawLine, box) in lines) {
            val cleaned = rawLine.trim()
            if (cleaned.length < 3 || cleaned.length > 140) continue
            if (!HAS_DIGIT.containsMatchIn(cleaned)) continue
            if (TIME_PATTERN.matches(cleaned)) continue
            if (DATE_SLASH_PATTERN.matches(cleaned)) continue
            if (URL_PATTERN.containsMatchIn(cleaned)) continue

            val hasOp = MATH_OPERATOR_TRIGGER.containsMatchIn(cleaned)
            val hasWordMath = WORD_MATH_TRIGGER.containsMatchIn(cleaned)
            if (!hasOp && !hasWordMath) continue

            // Avoid matching bare standalone negative numbers or battery badges like "-12" or "85%"
            if (!hasWordMath && Regex("""^[+-]?\d+(?:\.\d+)?%?$""").matches(cleaned)) continue

            val solved = MathEngine.solve(cleaned, source = source, confidence = estimateConfidence(cleaned))
            if (solved is MathSolveResult.Success) {
                var score = 10
                if (solved.isEquation) score += 25
                if (hasWordMath) score += 20
                if (cleaned.contains('(') || cleaned.contains('^') || cleaned.contains('%')) score += 10
                if (solved.steps.size >= 3) score += 10
                // Prefer cleaner, shorter math lines over noisy prose
                if (cleaned.count { it.isLetter() } <= 6 || hasWordMath) score += 15
                candidates.add(MathCandidate(cleaned, solved, score, box))
            }
        }
        return candidates.sortedByDescending { it.score }
    }

    private fun estimateConfidence(line: String): Float {
        val noiseChars = line.count { !it.isDigit() && !it.isWhitespace() && it !in "+-−×÷*/^=().,%xXyYzZ²³⁴" }
        return (0.96f - (noiseChars * 0.04f)).coerceIn(0.55f, 0.98f)
    }
}
