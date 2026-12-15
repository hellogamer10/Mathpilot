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

data class TargetAnswerSpec(
    val exactStrings: Set<String>,
    val numericValue: Double?,
    val booleanText: String?
)

/**
 * Matches a solved [MathSolveResult.Success] against on-screen OCR tokens/lines
 * (such as multiple-choice answer buttons, True/False, or text/numeric options) or Accessibility node texts,
 * excluding the question's own bounding box and QuizPilot's floating overlay bounds.
 */
object AnswerOptionFinder {

    private val OPTION_PREFIX = Regex("""^(?:\(?[A-Da-d]\s*[.):\]]\s*|[A-Da-d]\s+(?=[+\-−]?\d))""")
    private val NUMERIC_PREFIX = Regex("""^[1-4]\)\s+""")
    private val EQUALS_PREFIX = Regex("""^=\s*""")
    private val SURROUNDING_BRACKETS = Regex("""^[\[(\{]|[\])\}.,]$""")
    private val SIMPLE_NUMBER = Regex("""^[+-]?\d+(?:\.\d+)?$""")
    private val SIMPLE_FRACTION = Regex("""^([+-]?\d+)\s*/\s*(\d+)$""")
    private val MIXED_FRACTION = Regex("""^([+-]?\d+)\s+(\d+)\s*/\s*(\d+)$""")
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

        // Revalidate aspect ratio to reject stale frames after orientation/screen rotation
        val bitmapAspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()
        val screenAspect = screenWidth.toFloat() / screenHeight.toFloat()
        if (abs(bitmapAspect - screenAspect) > 0.18f) {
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

            val screenX = (box.centerX() * scaleX).coerceIn(0f, screenWidth.toFloat())
            val screenY = (box.centerY() * scaleY).coerceIn(0f, screenHeight.toFloat())
            if (screenX < 4f || screenX > screenWidth - 4f || screenY < 4f || screenY > screenHeight - 4f) {
                continue
            }
            if (overlayScreenRect != null) {
                val expandedOverlay = Rect(
                    overlayScreenRect.left - 10,
                    overlayScreenRect.top - 10,
                    overlayScreenRect.right + 10,
                    overlayScreenRect.bottom + 10
                )
                if (expandedOverlay.contains(screenX.toInt(), screenY.toInt())) {
                    continue
                }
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
            val relHeight = box.height().toFloat() / bitmapHeight.toFloat()
            if (relHeight in 0.014f..0.18f) score += 15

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

    fun buildTargetSpec(solution: MathSolveResult.Success): TargetAnswerSpec? {
        var ans = solution.answer.trim()
        // If formatted as "B) Mitochondria", allow matching both "B) Mitochondria" and "Mitochondria"
        val optionStripped = OPTION_PREFIX.replace(ans, "").trim()

        if (optionStripped.startsWith("True", ignoreCase = true) || ans.startsWith("True", ignoreCase = true)) {
            return TargetAnswerSpec(setOf("true"), null, "true")
        }
        if (optionStripped.startsWith("False", ignoreCase = true) || ans.startsWith("False", ignoreCase = true)) {
            return TargetAnswerSpec(setOf("false"), null, "false")
        }
        if (ans.equals("Infinite solutions", ignoreCase = true) ||
            ans.equals("No solution", ignoreCase = true)
        ) {
            return TargetAnswerSpec(setOf(ans.lowercase()), null, null)
        }

        val exactStrings = HashSet<String>()
        exactStrings.add(normalizeCompareString(ans))
        if (optionStripped.isNotEmpty() && optionStripped != ans) {
            exactStrings.add(normalizeCompareString(optionStripped))
            ans = optionStripped
        }

        val rhs = SIMPLE_VAR_VALUE.matchEntire(ans)?.groupValues?.get(1)?.trim() ?: ans
        if (rhs != ans) {
            exactStrings.add(normalizeCompareString(ans))
        }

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

        return TargetAnswerSpec(exactStrings, numericValue, null)
    }

    fun matchesTarget(rawToken: String, target: TargetAnswerSpec): Boolean {
        var cleaned = rawToken.trim()
        if (cleaned.isEmpty() || cleaned.length > 72) return false

        val normalizedFull = normalizeCompareString(cleaned)
        if (target.exactStrings.contains(normalizedFull)) return true

        cleaned = cleaned
            .replace('−', '-')
            .replace('–', '-')
            .replace('—', '-')
            .replace(",", "")
            .trim()

        cleaned = OPTION_PREFIX.replace(cleaned, "").trim()
        cleaned = NUMERIC_PREFIX.replace(cleaned, "").trim()
        cleaned = EQUALS_PREFIX.replace(cleaned, "").trim()
        while (cleaned.length > 1 && SURROUNDING_BRACKETS.containsMatchIn(cleaned.take(1))) {
            cleaned = cleaned.drop(1).trim()
        }
        while (cleaned.length > 1 && SURROUNDING_BRACKETS.containsMatchIn(cleaned.takeLast(1))) {
            cleaned = cleaned.dropLast(1).trim()
        }
        if (cleaned.isEmpty()) return false

        if (target.booleanText != null) {
            return cleaned.equals(target.booleanText, ignoreCase = true)
        }

        val normalizedCmp = normalizeCompareString(cleaned)
        if (target.exactStrings.contains(normalizedCmp)) {
            return true
        }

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
        val trimmed = text.trim()
        MIXED_FRACTION.matchEntire(trimmed)?.let { mixed ->
            val whole = mixed.groupValues[1].toLongOrNull() ?: return null
            val num = mixed.groupValues[2].toLongOrNull() ?: return null
            val den = mixed.groupValues[3].toLongOrNull() ?: return null
            if (den == 0L) return null
            val sign = if (whole < 0L || trimmed.startsWith("-")) -1L else 1L
            val absWhole = abs(whole)
            return ExactNumber.fromRational(Rational(sign * (absWhole * den + num), den)).value
        }

        val compact = trimmed.replace(" ", "")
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
        val pad = max(2, questionBox.height() / 16)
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
        return interArea.toFloat() / boxArea.toFloat() > 0.25f
    }
}
