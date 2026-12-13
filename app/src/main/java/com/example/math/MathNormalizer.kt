package com.example.math

/**
 * Normalizes OCR artifacts, Unicode math characters, and common English word arithmetic
 * into a canonical expression string ready for tokenization.
 */
internal object MathNormalizer {

    private val SUPERSCRIPT_MAP = mapOf(
        '⁰' to '0', '¹' to '1', '²' to '2', '³' to '3', '⁴' to '4',
        '⁵' to '5', '⁶' to '6', '⁷' to '7', '⁸' to '8', '⁹' to '9',
        '⁻' to '-', '⁺' to '+'
    )

    private val UNICODE_FRACTIONS = mapOf(
        '½' to "(1/2)", '⅓' to "(1/3)", '⅔' to "(2/3)",
        '¼' to "(1/4)", '¾' to "(3/4)", '⅕' to "(1/5)",
        '⅖' to "(2/5)", '⅗' to "(3/5)", '⅘' to "(4/5)",
        '⅙' to "(1/6)", '⅚' to "(5/6)", '⅛' to "(1/8)",
        '⅜' to "(3/8)", '⅝' to "(5/8)", '⅞' to "(7/8)"
    )

    private val PREFIX_NOISE = Regex(
        """^(?:what\s+is|solve(?:\s+for\s+[a-zA-Z])?|calculate|evaluate|simplify|find(?:\s+the)?(?:\s+value\s+of)?)\s*:?\s*""",
        RegexOption.IGNORE_CASE
    )

    private val SUM_OF_REGEX = Regex(
        """^(?:the\s+)?sum\s+of\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val DIFF_BETWEEN_REGEX = Regex(
        """^(?:the\s+)?difference\s+between\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val PRODUCT_OF_REGEX = Regex(
        """^(?:the\s+)?product\s+of\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val DIVIDE_BY_REGEX = Regex(
        """^divide\s+(.+?)\s+by\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val SUBTRACT_FROM_REGEX = Regex(
        """^subtract\s+(.+?)\s+from\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val ADD_TO_REGEX = Regex(
        """^add\s+(.+?)\s+(?:and|to)\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val MULTIPLY_BY_REGEX = Regex(
        """^multiply\s+(.+?)\s+by\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val PERCENT_OF_REGEX = Regex(
        """(\d+(?:\.\d+)?)\s*%\s+of\s+""",
        RegexOption.IGNORE_CASE
    )

    fun normalize(raw: String): String {
        var s = raw.trim()
        // Strip leading question numbering like "1)" or "Q1." if followed by math
        s = s.replace(Regex("""^(?:Q?\d+[.)]\s+)(?=[0-9(a-zA-Z-])"""), "")
        s = PREFIX_NOISE.replace(s, "").trim()
        // Strip trailing blank answer slots like "= ?", "= ___", "= [ ]", "= ()", "= ☐", or bare "="
        s = s.replace(
            Regex("""\s*=?\s*(?:\?+|_+|\.{2,}|\[[\s?_]*\]|\([\s?_]*\)|[☐□▯◻⬜❓]+)+\s*$"""),
            ""
        ).trim()
        if (s.endsWith("=")) {
            s = s.dropLast(1).trim()
        }

        // Convert word arithmetic before symbol replacements
        s = convertWordPhrases(s)

        // Replace inline word operators
        s = s.replace(Regex("""\bdivided\s+by\b""", RegexOption.IGNORE_CASE), "/")
        s = s.replace(Regex("""\bmultiplied\s+by\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""\btimes\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""\bplus\b""", RegexOption.IGNORE_CASE), "+")
        s = s.replace(Regex("""\bminus\b""", RegexOption.IGNORE_CASE), "-")

        // Replace "25% of 200" -> "(25/100)*200" (using % token or explicit multiplication)
        s = PERCENT_OF_REGEX.replace(s) { match ->
            "(${match.groupValues[1]}%)*"
        }

        val sb = StringBuilder(s.length + 8)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '×' || ch == '·' || ch == '∗' || ch == '•' || ch == '∙' || ch == '⋅' -> sb.append('*')
                ch == '÷' || ch == '∕' || ch == '⁄' -> sb.append('/')
                ch == '−' || ch == '–' || ch == '—' -> sb.append('-')
                ch == '[' || ch == '{' -> sb.append('(')
                ch == ']' || ch == '}' -> sb.append(')')
                ch == ',' -> {
                    // Remove thousands separators like 1,000 when flanked by digits
                    val prevDigit = i > 0 && s[i - 1].isDigit()
                    val nextDigit = i + 3 < s.length && s[i + 1].isDigit() && s[i + 2].isDigit() && s[i + 3].isDigit()
                    if (!prevDigit || !nextDigit) {
                        sb.append(ch)
                    }
                }
                UNICODE_FRACTIONS.containsKey(ch) -> {
                    sb.append(UNICODE_FRACTIONS[ch])
                }
                SUPERSCRIPT_MAP.containsKey(ch) -> {
                    val expDigits = StringBuilder()
                    while (i < s.length && SUPERSCRIPT_MAP.containsKey(s[i])) {
                        expDigits.append(SUPERSCRIPT_MAP[s[i]])
                        i++
                    }
                    sb.append("^(").append(expDigits).append(')')
                    continue
                }
                else -> sb.append(ch)
            }
            i++
        }

        // Convert 'x' or 'X' between digits/closing-paren and digits/opening-paren (without '=') into '*'
        // Example: "12 x 14" -> "12 * 14", while keeping "2x + 3 = 7" as variable 'x'.
        var result = sb.toString().replace(Regex("""\s+"""), " ").trim()
        if (!result.contains('=')) {
            result = result.replace(
                Regex("""(?<=[\d)%])\s+[xX]\s+(?=[\d(-])"""),
                " * "
            )
            // Also handle tight "12x14" when no '=' is present and both sides are digits
            result = result.replace(
                Regex("""(?<=\d)[xX](?=\d)"""),
                "*"
            )
        }
        return result
    }

    private fun convertWordPhrases(input: String): String {
        val trimmed = input.trim().trimEnd('.')
        SUM_OF_REGEX.matchEntire(trimmed)?.let { m ->
            return "${m.groupValues[1].trim()} + ${m.groupValues[2].trim()}"
        }
        DIFF_BETWEEN_REGEX.matchEntire(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) - (${m.groupValues[2].trim()})"
        }
        PRODUCT_OF_REGEX.matchEntire(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) * (${m.groupValues[2].trim()})"
        }
        DIVIDE_BY_REGEX.matchEntire(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) / (${m.groupValues[2].trim()})"
        }
        SUBTRACT_FROM_REGEX.matchEntire(trimmed)?.let { m ->
            return "(${m.groupValues[2].trim()}) - (${m.groupValues[1].trim()})"
        }
        ADD_TO_REGEX.matchEntire(trimmed)?.let { m ->
            return "${m.groupValues[1].trim()} + ${m.groupValues[2].trim()}"
        }
        MULTIPLY_BY_REGEX.matchEntire(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) * (${m.groupValues[2].trim()})"
        }
        return input
    }
}
