package com.example.scanner

import android.graphics.Rect
import com.example.math.ExactNumber
import com.example.math.MathSolveResult
import com.example.math.Rational
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrBoxedText(
    val text: String,
    val boundingBox: Rect?,
    val isStandaloneElement: Boolean = false
)

data class AnswerMatch(
    val matchedText: String,
    val captureRect: Rect,
    val screenX: Float,
    val screenY: Float,
    val score: Int
)

/**
 * Matches a solved [MathSolveResult.Success] against on-screen OCR tokens/lines
 * (such as multiple-choice answer buttons), excluding the question's own bounding box
 * and MathPilot's floating overlay bounds.
 */
object AnswerOptionFinder {

    private val OPTION_PREFIX = Regex("""^\(?[A-Da-d]\s*[.):\]]\s*""")
    private val NUMERIC_PREFIX = Regex("""^[1-4]\)\s+""")
    private val EQUALS_PREFIX = Regex("""^=\s*""")
    private val SIMPLE_NUMBER = Regex("""^[+-]?\d+(?:\.\d+)?$""")
    private val SIMPLE_FRACTION = Regex("""^([+-]?\d+)\s*/\s*(\d+)$""")
    private val SIMPLE_VAR_VALUE = Regex("""^[a-zA-Z]\s*=\s*(.+)$""")

    fun findBestAnswerOption(
        solution: MathSolveResult.Success,
        questionBox: Rect?,
        tokens: List<OcrBoxedText>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        overlayScreenRect: Rect? = null
    ): AnswerMatch? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) {
            return null
        }

        val target = buildTargetSpec(solution) ?: return null
        val scaleX = screenWidth.toFloat() / bitmapWidth.toFloat()
        val scaleY = screenHeight.toFloat() / bitmapHeight.toFloat()

        var bestMatch: AnswerMatch? = null

        for (token in tokens) {
            val box = token.boundingBox ?: continue
            if (box.width() <= 2 || box.height() <= 2) continue
            if (isOverlappingQuestion(box, questionBox)) continue

            val screenX = box.centerX() * scaleX
            val screenY = box.centerY() * scaleY
            if (overlayScreenRect != null &&
                overlayScreenRect.contains(screenX.toInt(), screenY.toInt())
            ) {
                continue
            }

            if (!matchesTarget(token.text, target)) continue

            var score = 10
            if (token.isStandaloneElement) score += 25
            if (questionBox != null) {
                if (box.top >= questionBox.bottom - (questionBox.height() / 4)) {
                    score += 30
                } else if (box.bottom <= questionBox.top) {
                    score -= 10
                }
            }
            // Prefer reasonable clickable button text height (not tiny edge badges)
            val relHeight = box.height().toFloat() / bitmapHeight.toFloat()
            if (relHeight in 0.018f..0.16f) score += 15

            val candidate = AnswerMatch(
                matchedText = token.text.trim(),
                captureRect = box,
                screenX = screenX,
                screenY = screenY,
                score = score
            )
            if (bestMatch == null || candidate.score > bestMatch.score) {
                bestMatch = candidate
            }
        }

        return bestMatch
    }

    private data class TargetSpec(
        val exactStrings: Set<String>,
        val numericValue: Double?,
        val booleanText: String?
    )

    private fun buildTargetSpec(solution: MathSolveResult.Success): TargetSpec? {
        val ans = solution.answer.trim()
        if (ans.startsWith("True", ignoreCase = true)) {
            return TargetSpec(setOf("true"), null, "true")
        }
        if (ans.startsWith("False", ignoreCase = true)) {
            return TargetSpec(setOf("false"), null, "false")
        }
        if (ans.equals("Infinite solutions", ignoreCase = true) ||
            ans.equals("No solution", ignoreCase = true)
        ) {
            return TargetSpec(setOf(ans.lowercase()), null, null)
        }

        val exactStrings = HashSet<String>()
        // Strip leading "x = " for equations so both "x = 5" and "5" can match option buttons
        val rhs = SIMPLE_VAR_VALUE.matchEntire(ans)?.groupValues?.get(1)?.trim() ?: ans
        if (rhs != ans) {
            exactStrings.add(normalizeCompareString(ans))
        }

        // Handle "5/4 (1.25)" style answers
        val parenSplit = Regex("""^(.+?)\s*\(([^)]+)\)$""").matchEntire(rhs)
        val primaryPart = parenSplit?.groupValues?.get(1)?.trim() ?: rhs
        val secondaryPart = parenSplit?.groupValues?.get(2)?.trim()

        exactStrings.add(normalizeCompareString(primaryPart))
        if (secondaryPart != null) {
            exactStrings.add(normalizeCompareString(secondaryPart))
        }
        solution.exactFraction?.let { frac ->
            exactStrings.add(normalizeCompareString(frac))
        }

        val numericValue = parseSimpleValue(secondaryPart ?: primaryPart)
            ?: parseSimpleValue(primaryPart)

        return TargetSpec(exactStrings, numericValue, null)
    }

    private fun matchesTarget(rawToken: String, target: TargetSpec): Boolean {
        var cleaned = rawToken.trim()
        if (cleaned.isEmpty() || cleaned.length > 48) return false

        cleaned = cleaned
            .replace('−', '-')
            .replace('–', '-')
            .replace('—', '-')
            .replace(",", "")
            .trim()

        cleaned = OPTION_PREFIX.replace(cleaned, "").trim()
        cleaned = NUMERIC_PREFIX.replace(cleaned, "").trim()
        cleaned = EQUALS_PREFIX.replace(cleaned, "").trim()
        if (cleaned.isEmpty()) return false

        if (target.booleanText != null) {
            return cleaned.equals(target.booleanText, ignoreCase = true)
        }

        val normalizedCmp = normalizeCompareString(cleaned)
        if (target.exactStrings.contains(normalizedCmp)) {
            return true
        }

        // For equation options like "x = 5" when normalizedCmp has var=
        val varMatch = SIMPLE_VAR_VALUE.matchEntire(cleaned)
        if (varMatch != null) {
            val rhsClean = varMatch.groupValues[1].trim()
            if (target.exactStrings.contains(normalizeCompareString(rhsClean))) return true
            val rhsVal = parseSimpleValue(rhsClean)
            if (rhsVal != null && target.numericValue != null &&
                abs(rhsVal - target.numericValue) < 1e-6
            ) {
                return true
            }
        }

        val candidateVal = parseSimpleValue(cleaned) ?: return false
        val targetVal = target.numericValue ?: return false
        return abs(candidateVal - targetVal) < 1e-6
    }

    private fun parseSimpleValue(text: String): Double? {
        val compact = text.replace(" ", "")
        if (SIMPLE_NUMBER.matches(compact)) {
            return compact.toDoubleOrNull()
        }
        val frac = SIMPLE_FRACTION.matchEntire(compact)
        if (frac != null) {
            val num = frac.groupValues[1].toLongOrNull() ?: return null
            val den = frac.groupValues[2].toLongOrNull() ?: return null
            if (den == 0L) return null
            return ExactNumber.fromRational(Rational(num, den)).value
        }
        return null
    }

    private fun normalizeCompareString(s: String): String {
        return s.replace(" ", "").lowercase()
    }

    private fun isOverlappingQuestion(box: Rect, questionBox: Rect?): Boolean {
        if (questionBox == null) return false
        val pad = max(4, questionBox.height() / 8)
        val expanded = Rect(
            questionBox.left - pad,
            questionBox.top - pad,
            questionBox.right + pad,
            questionBox.bottom + pad
        )
        if (expanded.contains(box.centerX(), box.centerY())) return true
        val interLeft = max(expanded.left, box.left)
        val interTop = max(expanded.top, box.top)
        val interRight = min(expanded.right, box.right)
        val interBottom = min(expanded.bottom, box.bottom)
        if (interLeft >= interRight || interTop >= interBottom) return false
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val boxArea = (box.width().toLong() * box.height().toLong()).coerceAtLeast(1L)
        return interArea.toFloat() / boxArea.toFloat() > 0.2f
    }
}
