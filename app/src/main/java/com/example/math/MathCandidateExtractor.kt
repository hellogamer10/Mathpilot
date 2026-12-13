package com.example.math

import android.graphics.Rect

data class MathCandidate(
    val rawText: String,
    val solution: MathSolveResult.Success,
    val score: Int,
    val boundingBox: Rect? = null
)

/**
 * Extracts and ranks valid mathematical expressions/equations/geometry/calculus problems
 * from raw OCR text lines while suppressing UI telemetry (clocks, dates, percentages, counters).
 */
object MathCandidateExtractor {

    private val TIME_PATTERN = Regex("""^\d{1,2}:\d{2}(?::\d{2})?(?:\s*[APap][Mm])?$""")
    private val URL_PATTERN = Regex("""https?://|www\.|\.com|\.org|\.net""", RegexOption.IGNORE_CASE)
    private val DATE_SLASH_PATTERN = Regex("""^\d{1,2}/\d{1,2}/\d{2,4}$""")
    private val DATE_DASH_PATTERN = Regex("""^(?:\d{4}-\d{1,2}-\d{1,2}|\d{1,2}-\d{1,2}-\d{2,4})$""")
    private val VERSION_PATTERN = Regex("""^v?\d+(?:\.\d+){2,}$""", RegexOption.IGNORE_CASE)
    private val CHOICE_BADGE_SINGLE_NUMBER = Regex("""^\(?[A-Da-d]\s*[.):\]]?\s*[+\-−]?\d+(?:\.\d+)?%?$""")
    private val BARE_FRACTION_COUNTER = Regex("""^(\d{1,2})\s*/\s*(\d{1,3})$""")
    private val UI_LABEL_NOISE = Regex(
        """\b(score|level|lives|timer|battery|progress|pts|xp|coins)\b""",
        RegexOption.IGNORE_CASE
    )
    private val QUESTION_CUE_PATTERN = Regex(
        """(?:=|<|>|≤|≥|\?|_|☐|□|\bsolve\b|\bwhat\s+is\b|\bcalculate\b|\bfind\b|\bevaluate\b|\bsimplify\b|\bfactor\b|\bexpand\b)""",
        RegexOption.IGNORE_CASE
    )
    private val WORD_MATH_TRIGGER = Regex(
        """\b(sum of|difference between|product of|divide\s+.+\s+by|subtract\s+.+\s+from|add\s+.+\s+(?:and|to)|multiply\s+.+\s+by|percent of|%\s+of|times?|plus|minus|divided by|multiplied by|into|hypotenuse|area|perimeter|circumference|volume|surface area|distance|midpoint|slope|integral|derivative|limit|mean|median|mode|variance|ratio|proportion|squared|cubed)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ADVANCED_FUNC_TRIGGER = Regex(
        """(?:[√∛∜∫πτ≤≥!|]|d/d[a-z]|\b(?:sin|cos|tan|csc|cosec|sec|cot|asin|acos|atan|log|log10|log2|ln|sqrt|cbrt|det|dot|cross|gcd|lcm|lim|isprime|fib|mod)\b)""",
        RegexOption.IGNORE_CASE
    )
    private val MATH_OPERATOR_TRIGGER = Regex("""[+\-−–×✕✖⨯＊÷*/^=<>≤≥²³⁴⁵⁶⁷⁸⁹½¼¾√∛∜∫!|]|(?<=[\d)%])\s*[xX]\s*(?=[(\d-])""")
    private val HAS_DIGIT = Regex("""\d""")

    fun extractBestCandidate(
        lines: List<Pair<String, Rect?>>,
        source: ProblemSource = ProblemSource.SCREEN_SCAN,
        frameWidth: Int = 0,
        frameHeight: Int = 0,
        angleUnitDegrees: Boolean = true
    ): MathCandidate? {
        return extractCandidates(lines, source, frameWidth, frameHeight, null, angleUnitDegrees).firstOrNull()
    }

    fun extractCandidates(
        lines: List<Pair<String, Rect?>>,
        source: ProblemSource = ProblemSource.SCREEN_SCAN,
        frameWidth: Int = 0,
        frameHeight: Int = 0,
        lineConfidences: Map<String, Float>? = null,
        angleUnitDegrees: Boolean = true
    ): List<MathCandidate> {
        val candidates = mutableListOf<MathCandidate>()
        val seenNormalized = HashSet<String>()

        for ((rawLine, box) in lines) {
            val cleaned = rawLine.trim()
            if (cleaned.length < 3 || cleaned.length > 220) continue
            val hasDigits = HAS_DIGIT.containsMatchIn(cleaned)
            val hasWordNumbers = MathNormalizer.containsEnglishNumberWord(cleaned)
            val hasAdvancedTrigger = ADVANCED_FUNC_TRIGGER.containsMatchIn(cleaned)
            if (!hasDigits && !hasWordNumbers && !hasAdvancedTrigger) continue

            if (TIME_PATTERN.matches(cleaned)) continue
            if (DATE_SLASH_PATTERN.matches(cleaned)) continue
            if (DATE_DASH_PATTERN.matches(cleaned)) continue
            if (VERSION_PATTERN.matches(cleaned)) continue
            if (URL_PATTERN.containsMatchIn(cleaned)) continue
            if (CHOICE_BADGE_SINGLE_NUMBER.matches(cleaned)) continue

            val hasOp = MATH_OPERATOR_TRIGGER.containsMatchIn(cleaned)
            val hasWordMath = WORD_MATH_TRIGGER.containsMatchIn(cleaned)
            if (!hasOp && !hasWordMath && !hasAdvancedTrigger) continue

            if (!hasWordMath && !hasAdvancedTrigger && Regex("""^[+\-−]?\s*\d+(?:\.\d+)?%?$""").matches(cleaned)) continue

            if (source == ProblemSource.SCREEN_SCAN && !QUESTION_CUE_PATTERN.containsMatchIn(cleaned)) {
                val fracMatch = BARE_FRACTION_COUNTER.matchEntire(cleaned)
                if (fracMatch != null) {
                    val num = fracMatch.groupValues[1].toIntOrNull() ?: 0
                    val den = fracMatch.groupValues[2].toIntOrNull() ?: 0
                    if (den in 2..100 && num in 1..den) continue
                }
            }

            val mlKitConfidence = lineConfidences?.get(rawLine)
            val normalizedPreview = runCatching { MathNormalizer.normalize(cleaned, angleUnitDegrees) }.getOrDefault(cleaned)
            if (!hasWordMath && !hasAdvancedTrigger && !hasSubstantiveMath(normalizedPreview)) continue

            val confidence = estimateConfidence(normalizedPreview, mlKitConfidence)
            val solved = MathEngine.solve(
                rawInput = cleaned,
                source = source,
                confidence = confidence,
                angleUnitDegrees = angleUnitDegrees
            )
            if (solved is MathSolveResult.Success) {
                var score = 10
                if (QUESTION_CUE_PATTERN.containsMatchIn(cleaned)) score += 30
                if (solved.isEquation) score += 25
                if (hasWordMath || hasAdvancedTrigger) score += 20
                if (normalizedPreview.contains('(') || normalizedPreview.contains('^') || normalizedPreview.contains('%')) score += 10
                if (solved.steps.size >= 3) score += 10
                if (normalizedPreview.count { it.isLetter() } <= 8 || hasWordMath || hasAdvancedTrigger) score += 15
                if (UI_LABEL_NOISE.containsMatchIn(cleaned) && !QUESTION_CUE_PATTERN.containsMatchIn(cleaned)) {
                    score -= 40
                }

                if (box != null && frameHeight > 0) {
                    val heightBonus = ((box.height().toFloat() / frameHeight.toFloat()) * 320f)
                        .toInt()
                        .coerceIn(0, 32)
                    score += heightBonus

                    val centerYFrac = box.centerY().toFloat() / frameHeight.toFloat()
                    if (centerYFrac in 0.10f..0.78f) {
                        score += 15
                    } else if (centerYFrac < 0.06f || centerYFrac > 0.90f) {
                        score -= 25
                    }
                }

                val dedupKey = "${solved.interpretedExpression}=${solved.answer}"
                if (seenNormalized.add(dedupKey)) {
                    candidates.add(MathCandidate(cleaned, solved, score, box))
                }
            }
        }
        return candidates.sortedByDescending { it.score }
    }

    private fun hasSubstantiveMath(normalized: String): Boolean {
        if (normalized.contains('=') || normalized.contains('<') || normalized.contains('>') || normalized.contains(':')) {
            return true
        }
        val tokens = runCatching { MathTokenizer.tokenize(normalized) }.getOrNull() ?: return false
        val numCount = tokens.count { it is MathToken.NumberLit || it is MathToken.Constant }
        val fnCount = tokens.count { it is MathToken.FunctionName }
        val factCount = tokens.count { it is MathToken.Factorial }
        val varCount = tokens.count { it is MathToken.Variable }
        return numCount >= 2 || fnCount >= 1 || factCount >= 1 || (varCount >= 1 && numCount >= 1)
    }

    private fun estimateConfidence(normalizedProblem: String, mlKitConfidence: Float?): Float {
        val noiseChars = normalizedProblem.count {
            !it.isDigit() && !it.isWhitespace() && !it.isLetter() && it !in "+-−×÷*/^=().,%<>|!"
        }
        val structuralConf = (0.97f - (noiseChars * 0.03f)).coerceIn(0.70f, 0.99f)
        return if (mlKitConfidence != null && mlKitConfidence > 0.05f) {
            ((mlKitConfidence * 0.65f) + (structuralConf * 0.35f)).coerceIn(0.65f, 0.99f)
        } else {
            structuralConf
        }
    }
}
