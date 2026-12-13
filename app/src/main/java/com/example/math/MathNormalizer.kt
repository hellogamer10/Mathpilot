package com.example.math

/**
 * Normalizes OCR artifacts, Unicode math characters, English number words,
 * surrounding UI prose/labels, and word-based arithmetic into a canonical
 * expression string ready for tokenization.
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

    private val UNITS = mapOf(
        "zero" to 0L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L,
        "five" to 5L, "six" to 6L, "seven" to 7L, "eight" to 8L, "nine" to 9L,
        "ten" to 10L, "eleven" to 11L, "twelve" to 12L, "thirteen" to 13L,
        "fourteen" to 14L, "fifteen" to 15L, "sixteen" to 16L, "seventeen" to 17L,
        "eighteen" to 18L, "nineteen" to 19L
    )

    private val TENS = mapOf(
        "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L,
        "sixty" to 60L, "seventy" to 70L, "eighty" to 80L, "ninety" to 90L
    )

    private val SCALES = mapOf(
        "hundred" to 100L, "thousand" to 1000L, "million" to 1_000_000L
    )

    private val LEADING_LABEL_REGEX = Regex(
        """^(?:(?:question|problem|quiz|level|round|stage|task|step)\s*(?:#?\d+(?:\s*(?:of|/)\s*\d+)?)?\s*[:.\-–—|]*\s+|(?:no\.?|q\.?)\s*#?\d+(?:\s*(?:of|/)\s*\d+)?\s*[:.\-–—|]*\s+|#\d+\s*[:.\-–—|]*\s+|\d{1,3}[.)]\s+)""",
        RegexOption.IGNORE_CASE
    )

    private val PREFIX_PROSE_REGEX = Regex(
        """^(?:(?:please\s+|can\s+you\s+|now\s+|try\s+to\s+)*(?:what\s+is(?:\s+the)?(?:\s+value\s+of|\s+answer\s+(?:to|for))?|solve(?:\s+this)?(?:\s+for\s+[a-zA-Z])?|calculate|compute|evaluate|simplify|find(?:\s+the)?(?:\s+value\s+of|\s+answer\s+(?:to|for))?|(?:tap|select|choose|pick)(?:\s+the)?(?:\s+correct)?\s+answer(?:\s+for|\s+to)?))\s*:?\s*""",
        RegexOption.IGNORE_CASE
    )

    private val SUM_OF_REGEX = Regex(
        """(?:the\s+)?sum\s+of\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val DIFF_BETWEEN_REGEX = Regex(
        """(?:the\s+)?difference\s+between\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val PRODUCT_OF_REGEX = Regex(
        """(?:the\s+)?product\s+of\s+(.+?)\s+and\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val DIVIDE_BY_REGEX = Regex(
        """divide\s+(.+?)\s+by\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val SUBTRACT_FROM_REGEX = Regex(
        """subtract\s+(.+?)\s+from\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val ADD_TO_REGEX = Regex(
        """add\s+(.+?)\s+(?:and|to)\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val MULTIPLY_BY_REGEX = Regex(
        """multiply\s+(.+?)\s+by\s+(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val PERCENT_OF_REGEX = Regex(
        """(\d+(?:\.\d+)?)\s*%\s+of\s+""",
        RegexOption.IGNORE_CASE
    )

    // Matches embedded linear equations or arithmetic spans inside surrounding UI text
    private val EMBEDDED_EQUATION_REGEX = Regex(
        """(?:[+\-−]?\s*\(?\s*(?:\d+(?:\.\d+)?\s*)?[a-zA-Z]\)?|[+\-−]?\s*\(?\s*\d+(?:\.\d+)?%?\)?)(?:[\s+\-−*/^%().]*?(?:\d+(?:\.\d+)?%?|[a-zA-Z])){0,16}\s*=\s*(?:[+\-−]?\s*\(?\s*(?:\d+(?:\.\d+)?\s*)?[a-zA-Z]\)?|[+\-−]?\s*\(?\s*\d+(?:\.\d+)?%?\)?)(?:[\s+\-−*/^%().]*?(?:\d+(?:\.\d+)?%?|[a-zA-Z])){0,16}"""
    )

    private val EMBEDDED_EXPR_REGEX = Regex(
        """(?<![a-zA-Z0-9.])(?:[+\-]?\s*(?:\(\s*)*\d+(?:\.\d+)?%?(?:\s*\))*)(?:\s*[+\-*/^]\s*(?:\(\s*)*[+\-]?\d+(?:\.\d+)?%?(?:\s*\))*)+(?![a-zA-Z0-9.])"""
    )

    fun normalize(raw: String): String {
        var s = stripLeadingProseAndSlots(raw)
        s = replaceEnglishNumberWords(s)
        s = convertWordPhrases(s)

        // Replace inline word operators (both singular 'time' and plural 'times', plus 'into')
        s = s.replace(Regex("""\bdivided\s+by\b""", RegexOption.IGNORE_CASE), "/")
        s = s.replace(Regex("""\bmultiplied\s+by\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""\btimes\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""(?<=[\d)%])\s+\btime\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " * ")
        s = s.replace(Regex("""(?<=[\d)%])\s+\binto\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " * ")
        s = s.replace(Regex("""(?<=[\d)%])\s+\bover\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " / ")
        s = s.replace(Regex("""\bplus\b""", RegexOption.IGNORE_CASE), "+")
        s = s.replace(Regex("""\bminus\b""", RegexOption.IGNORE_CASE), "-")

        // Replace "25% of 200" -> "(25%)*200"
        s = PERCENT_OF_REGEX.replace(s) { match ->
            "(${match.groupValues[1]}%)*"
        }

        s = normalizeSymbols(s)
        s = normalizeXMultiplication(s)

        // If surrounding non-math prose remains (e.g. text before/after the question), isolate the problem span
        val directTokens = runCatching { MathTokenizer.tokenize(s) }.getOrNull()
        if (directTokens == null) {
            extractEmbeddedMathSpan(s)?.let { extracted ->
                return normalizeXMultiplication(extracted)
            }
        }
        return s
    }

    private fun stripLeadingProseAndSlots(raw: String): String {
        var s = raw.trim()

        // Strip trailing blank answer slots like "= ?", "= ___", "= [ ]", "= ()", "= ☐", or bare "="
        s = s.replace(
            Regex("""\s*=?\s*(?:\?+|_+|\.{2,}|\[[\s?_]*\]|\([\s?_]*\)|[☐□▯◻⬜❓]+)+\s*$"""),
            ""
        ).trim()
        if (s.endsWith("=")) {
            s = s.dropLast(1).trim()
        }

        // Discard text before a colon when that prefix is plain prose/label without math operators
        repeat(2) {
            val colonIdx = s.indexOf(':')
            if (colonIdx > 0 && colonIdx < s.length - 1) {
                val prefix = s.substring(0, colonIdx)
                val suffix = s.substring(colonIdx + 1).trim()
                val looksLikeTime = prefix.all { it.isDigit() } && suffix.take(2).all { it.isDigit() }
                val hasMathOp = prefix.any { it in "+−-×✕✖⨯÷*/^=" }
                if (!looksLikeTime && !hasMathOp && prefix.any { it.isLetter() } && suffix.isNotEmpty()) {
                    s = suffix
                }
            }
        }

        // Repeatedly strip question numbers, level tags, and English prompts before the problem
        repeat(3) {
            val prev = s
            s = LEADING_LABEL_REGEX.replace(s, "").trim()
            s = PREFIX_PROSE_REGEX.replace(s, "").trim()
            if (s == prev) return@repeat
        }

        // Re-check trailing blank slots in case stripping prose exposed a clean ending
        s = s.replace(
            Regex("""\s*=?\s*(?:\?+|_+|\.{2,}|\[[\s?_]*\]|\([\s?_]*\)|[☐□▯◻⬜❓]+)+\s*$"""),
            ""
        ).trim()
        if (s.endsWith("=")) {
            s = s.dropLast(1).trim()
        }
        return s
    }

    private fun normalizeSymbols(s: String): String {
        val sb = StringBuilder(s.length + 8)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '×' || ch == '✕' || ch == '✖' || ch == '⨯' || ch == '＊' ||
                    ch == '·' || ch == '∗' || ch == '•' || ch == '∙' || ch == '⋅' -> sb.append('*')
                ch == '÷' || ch == '∕' || ch == '⁄' -> sb.append('/')
                ch == '−' || ch == '–' || ch == '—' -> sb.append('-')
                ch == '[' || ch == '{' -> sb.append('(')
                ch == ']' || ch == '}' -> sb.append(')')
                ch == ',' -> {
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
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    private fun normalizeXMultiplication(input: String): String {
        var result = input
        // Between a number/closing-paren/% and a digit (works with "5 x 12", "5x12", "5x 12", "5 x12",
        // even when '=' exists elsewhere like "5 x 12 = 60").
        result = result.replace(
            Regex("""(?<=[\d)%])\s*[xX]\s*(?=\d)"""),
            " * "
        )
        if (!result.contains('=')) {
            result = result.replace(
                Regex("""(?<=[\d)%])\s*[xX]\s*(?=[(-])"""),
                " * "
            )
        }
        return result.replace(Regex("""\s+"""), " ").trim()
    }

    private fun extractEmbeddedMathSpan(input: String): String? {
        val candidates = ArrayList<String>()

        EMBEDDED_EQUATION_REGEX.findAll(input).forEach { m ->
            val v = m.value.trim()
            if (v.contains('=')) candidates.add(v)
        }

        EMBEDDED_EXPR_REGEX.findAll(input).forEach { m ->
            val v = m.value.trim()
            if (v.any { it in "+-*/^" }) candidates.add(v)
        }

        return candidates.maxByOrNull { span ->
            var score = span.length
            if (span.contains('=')) score += 40
            score += span.count { it in "+-*/^" } * 15
            score
        }
    }

    internal fun containsEnglishNumberWord(input: String): Boolean {
        val words = input.lowercase().split(Regex("""[^a-z]+""")).filter { it.isNotEmpty() }
        return words.any { UNITS.containsKey(it) || TENS.containsKey(it) || SCALES.containsKey(it) }
    }

    internal fun replaceEnglishNumberWords(input: String): String {
        val tokens = tokenizeWordsAndSymbols(input)
        val out = StringBuilder(input.length)
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            val lower = tok.lowercase()
            val startsNumber = isNumberStartWord(lower, tokens, i)
            if (startsNumber) {
                val parsed = consumeNumberPhrase(tokens, i)
                if (parsed != null) {
                    out.append(parsed.first)
                    i = parsed.second
                    continue
                }
            }
            out.append(tok)
            i++
        }
        return out.toString()
    }

    private fun tokenizeWordsAndSymbols(input: String): List<String> {
        val tokens = ArrayList<String>()
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch.isLetter()) {
                val start = i
                while (i < input.length && (input[i].isLetter() ||
                        (input[i] == '-' && i + 1 < input.length && input[i + 1].isLetter()))
                ) {
                    i++
                }
                val word = input.substring(start, i)
                if (word.contains('-')) {
                    val parts = word.split('-')
                    if (parts.all { isPureNumberWord(it.lowercase()) }) {
                        parts.forEachIndexed { idx, part ->
                            if (idx > 0) tokens.add(" ")
                            tokens.add(part)
                        }
                    } else {
                        tokens.add(word)
                    }
                } else {
                    tokens.add(word)
                }
            } else {
                val start = i
                if (ch.isWhitespace()) {
                    while (i < input.length && input[i].isWhitespace()) i++
                } else {
                    i++
                }
                tokens.add(input.substring(start, i))
            }
        }
        return tokens
    }

    private fun isPureNumberWord(lower: String): Boolean {
        return UNITS.containsKey(lower) || TENS.containsKey(lower) || SCALES.containsKey(lower)
    }

    private fun isNumberStartWord(lower: String, tokens: List<String>, index: Int): Boolean {
        if (isPureNumberWord(lower)) return true
        if (lower == "a" || lower == "an") {
            val next = nextNonSpaceWord(tokens, index + 1)?.lowercase()
            return next != null && SCALES.containsKey(next)
        }
        return false
    }

    private fun nextNonSpaceWord(tokens: List<String>, startIndex: Int): String? {
        var j = startIndex
        while (j < tokens.size && tokens[j].isBlank()) j++
        return if (j < tokens.size) tokens[j] else null
    }

    private fun consumeNumberPhrase(tokens: List<String>, startIndex: Int): Pair<Long, Int>? {
        var total = 0L
        var current = 0L
        var consumedAny = false
        var lastWasScale = false
        var i = startIndex
        var lastValidEnd = startIndex

        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.isBlank()) {
                i++
                continue
            }
            val lower = tok.lowercase()
            when {
                lower == "and" && lastWasScale -> {
                    val lookahead = nextNonSpaceWord(tokens, i + 1)?.lowercase()
                    if (lookahead != null && isPureNumberWord(lookahead)) {
                        i++
                        continue
                    } else {
                        break
                    }
                }
                (lower == "a" || lower == "an") && !consumedAny -> {
                    val lookahead = nextNonSpaceWord(tokens, i + 1)?.lowercase()
                    if (lookahead != null && SCALES.containsKey(lookahead)) {
                        current += 1L
                        consumedAny = true
                        lastWasScale = false
                        i++
                        lastValidEnd = i
                    } else {
                        break
                    }
                }
                UNITS.containsKey(lower) -> {
                    // Stop if two standalone unit words appear back to back like "five twelve"
                    if (consumedAny && !lastWasScale && current < 20L) break
                    current += UNITS.getValue(lower)
                    consumedAny = true
                    lastWasScale = false
                    i++
                    lastValidEnd = i
                }
                TENS.containsKey(lower) -> {
                    if (consumedAny && !lastWasScale && current % 100L != 0L) break
                    current += TENS.getValue(lower)
                    consumedAny = true
                    lastWasScale = false
                    i++
                    lastValidEnd = i
                }
                lower == "hundred" -> {
                    if (!consumedAny) current = 1L
                    current = (if (current == 0L) 1L else current) * 100L
                    consumedAny = true
                    lastWasScale = true
                    i++
                    lastValidEnd = i
                }
                lower == "thousand" || lower == "million" -> {
                    val scale = SCALES.getValue(lower)
                    if (!consumedAny) current = 1L
                    total += (if (current == 0L) 1L else current) * scale
                    current = 0L
                    consumedAny = true
                    lastWasScale = true
                    i++
                    lastValidEnd = i
                }
                else -> break
            }
        }

        if (!consumedAny) return null
        return (total + current) to lastValidEnd
    }

    private fun convertWordPhrases(input: String): String {
        val trimmed = input.trim().trimEnd('.', '?').trim()
        SUM_OF_REGEX.find(trimmed)?.let { m ->
            return "${m.groupValues[1].trim()} + ${m.groupValues[2].trim()}"
        }
        DIFF_BETWEEN_REGEX.find(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) - (${m.groupValues[2].trim()})"
        }
        PRODUCT_OF_REGEX.find(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) * (${m.groupValues[2].trim()})"
        }
        DIVIDE_BY_REGEX.find(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) / (${m.groupValues[2].trim()})"
        }
        SUBTRACT_FROM_REGEX.find(trimmed)?.let { m ->
            return "(${m.groupValues[2].trim()}) - (${m.groupValues[1].trim()})"
        }
        ADD_TO_REGEX.find(trimmed)?.let { m ->
            return "${m.groupValues[1].trim()} + ${m.groupValues[2].trim()}"
        }
        MULTIPLY_BY_REGEX.find(trimmed)?.let { m ->
            return "(${m.groupValues[1].trim()}) * (${m.groupValues[2].trim()})"
        }
        return input
    }
}
