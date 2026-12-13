package com.example.math

/**
 * Normalizes OCR artifacts, Unicode math characters, English number words,
 * radicals (`√`, `∛`, `⁴√`), stacked/mixed fractions, absolute value bars `|...|`,
 * trigonometry/logarithm/calculus prefixes, surrounding UI prose/labels, and word-based arithmetic
 * into canonical strings ready for symbolic or numerical evaluation.
 */
internal object MathNormalizer {

    private val SUPERSCRIPT_MAP = mapOf(
        '⁰' to '0', '¹' to '1', '²' to '2', '³' to '3', '⁴' to '4',
        '⁵' to '5', '⁶' to '6', '⁷' to '7', '⁸' to '8', '⁹' to '9',
        '⁻' to '-', '⁺' to '+'
    )

    private val SUBSCRIPT_MAP = mapOf(
        '₀' to '0', '₁' to '1', '₂' to '2', '₃' to '3', '₄' to '4',
        '₅' to '5', '₆' to '6', '₇' to '7', '₈' to '8', '₉' to '9'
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
        """^(?:(?:please\s+|can\s+you\s+|now\s+|try\s+to\s+)*(?:what\s+is(?:\s+the)?(?:\s+value\s+of|\s+answer\s+(?:to|for))?|solve(?:\s+this)?(?:\s+for\s+[a-zA-Z])?|calculate|compute|evaluate|simplify|rationali[sz]e|expand|factori[sz]e|factor|find(?:\s+the)?(?:\s+(?:value|roots?|solution|derivative|integral|limit|determinant|area|volume|perimeter|circumference)\s+of|\s+answer\s+(?:to|for))?|(?:tap|select|choose|pick)(?:\s+the)?(?:\s+correct)?\s+answer(?:\s+for|\s+to)?))\s*:?\s*""",
        RegexOption.IGNORE_CASE
    )

    private val SUM_OF_REGEX = Regex("""^(?:the\s+)?sum\s+of\s+(.+?)\s+and\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val DIFF_BETWEEN_REGEX = Regex("""^(?:the\s+)?difference\s+between\s+(.+?)\s+and\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val PRODUCT_OF_REGEX = Regex("""^(?:the\s+)?product\s+of\s+(.+?)\s+and\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val DIVIDE_BY_REGEX = Regex("""^divide\s+(.+?)\s+by\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val SUBTRACT_FROM_REGEX = Regex("""^subtract\s+(.+?)\s+from\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val ADD_TO_REGEX = Regex("""^add\s+(.+?)\s+(?:and|to)\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val MULTIPLY_BY_REGEX = Regex("""^multiply\s+(.+?)\s+by\s+(.+?)$""", RegexOption.IGNORE_CASE)
    private val PERCENT_OF_REGEX = Regex("""(\d+(?:\.\d+)?)\s*%\s+of\s+""", RegexOption.IGNORE_CASE)

    // Embedded equations/inequalities or arithmetic spans inside surrounding UI text
    private val EMBEDDED_EQUATION_REGEX = Regex(
        """(?:[+\-−|]?\s*\(?\s*(?:sqrt|cbrt|sin|cos|tan|log|ln)?\s*(?:\d+(?:\.\d+)?\s*)?[a-zA-Z0-9]\)?|[+\-−]?\s*\(?\s*\d+(?:\.\d+)?%?\)?)(?:[\s+\-−*/^%().|]*?(?:\d+(?:\.\d+)?%?|[a-zA-Z])){0,20}\s*(?:<=|>=|<|>|=)\s*(?:[+\-−|]?\s*\(?\s*(?:\d+(?:\.\d+)?\s*)?[a-zA-Z0-9]\)?|[+\-−]?\s*\(?\s*\d+(?:\.\d+)?%?\)?)(?:[\s+\-−*/^%().|]*?(?:\d+(?:\.\d+)?%?|[a-zA-Z])){0,20}"""
    )

    private val EMBEDDED_EXPR_REGEX = Regex(
        """(?<![a-zA-Z0-9.])(?:[+\-]?\s*(?:\(\s*)*\d+(?:\.\d+)?%?(?:\s*\))*)(?:\s*[+\-*/^]\s*(?:\(\s*)*[+\-]?\d+(?:\.\d+)?%?(?:\s*\))*)+(?![a-zA-Z0-9.])"""
    )

    fun stripLeadingProseAndSlotsOnly(raw: String): String = stripLeadingProseAndSlots(raw)

    fun normalize(raw: String, angleUnitDegrees: Boolean = true): String {
        var s = stripLeadingProseAndSlots(raw)
        s = replaceEnglishNumberWords(s)
        s = convertWordPhrases(s)

        // Replace inline word operators
        s = s.replace(Regex("""\bdivided\s+by\b""", RegexOption.IGNORE_CASE), "/")
        s = s.replace(Regex("""\bmultiplied\s+by\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""\btimes\b""", RegexOption.IGNORE_CASE), "*")
        s = s.replace(Regex("""(?<=[\d)%])\s+\btime\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " * ")
        s = s.replace(Regex("""(?<=[\d)%])\s+\binto\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " * ")
        s = s.replace(Regex("""(?<=[\d)%])\s+\bover\b\s+(?=[(\d-])""", RegexOption.IGNORE_CASE), " / ")
        s = s.replace(Regex("""\bplus\b""", RegexOption.IGNORE_CASE), "+")
        s = s.replace(Regex("""\bminus\b""", RegexOption.IGNORE_CASE), "-")
        s = s.replace(Regex("""\bsquared\b""", RegexOption.IGNORE_CASE), "^2")
        s = s.replace(Regex("""\bcubed\b""", RegexOption.IGNORE_CASE), "^3")

        // Combinatorics inline notation: 5C2 -> nCr(5,2), 5P2 -> nPr(5,2)
        s = s.replace(Regex("""\b(\d+)\s*[Cc]\s*(\d+)\b"""), "nCr($1,$2)")
        s = s.replace(Regex("""\b(\d+)\s*[Pp]\s*(\d+)\b"""), "nPr($1,$2)")

        // Replace "25% of 200" -> "(25%)*200"
        s = PERCENT_OF_REGEX.replace(s) { match ->
            "(${match.groupValues[1]}%)*"
        }

        // Convert mixed fractions: "1 3/4" -> "(1+3/4)", "-1 3/4" -> "-(1+3/4)"
        s = normalizeMixedFractions(s)

        // Expand Unicode radicals with exact AST scoping (`√(a+b)` vs `√a+b`, `⁴√81`, `∛125`)
        s = normalizeRadicals(s)

        // Normalize degree notation e.g. 30° -> (30*pi/180) only inside explicit symbol normalization if rad-mode,
        // or keep marker; easier: normalize 30° -> (30*(pi/180)) when passed inside trig, wait:
        // If angleUnitDegrees == true, sin(30) and sin(30°) BOTH mean 30 degrees!
        // If angleUnitDegrees == false, sin(30°) must STILL mean 30 degrees (`30*pi/180`), while sin(pi/6) means radians!
        s = normalizeSymbols(s, angleUnitDegrees)
        s = normalizeAbsoluteBars(s)
        s = normalizeFunctionShorthands(s)
        s = normalizeXMultiplication(s)

        // Preserve simultaneous equations separated by ';', '\n', or 'and'
        if (s.count { it == '=' } >= 2 &&
            (s.contains(';') || s.contains('\n') || Regex("""\s+\band\b\s+""", RegexOption.IGNORE_CASE).containsMatchIn(s))
        ) {
            val parts = s.split(';', '\n')
                .flatMap { it.split(Regex("""\s+\band\b\s+""", RegexOption.IGNORE_CASE)) }
                .map { it.trim() }
                .filter { it.contains('=') }
            if (parts.size in 2..3) {
                return parts.joinToString("; ") { eq -> normalize(eq, angleUnitDegrees) }
            }
        }

        // If surrounding non-math prose remains, isolate embedded equation or expression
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

        // Discard prose label before colon if not a ratio (e.g. "2:3") or time ("12:45")
        repeat(2) {
            val colonIdx = s.indexOf(':')
            if (colonIdx > 0 && colonIdx < s.length - 1) {
                val prefix = s.substring(0, colonIdx)
                val suffix = s.substring(colonIdx + 1).trim()
                val looksLikeTimeOrRatio = prefix.trim().all { it.isDigit() } && suffix.take(2).all { it.isDigit() }
                val hasMathOp = prefix.any { it in "+−-×✕✖⨯÷*/^=" }
                if (!looksLikeTimeOrRatio && !hasMathOp && prefix.any { it.isLetter() } && suffix.isNotEmpty()) {
                    // Preserve geometry/sequence prefixes handled separately if needed, else strip prose labels
                    val lowerPrefix = prefix.trim().lowercase()
                    if (lowerPrefix !in setOf("ratio", "ap", "gp")) {
                        s = suffix
                    }
                }
            }
        }

        repeat(3) {
            val prev = s
            s = LEADING_LABEL_REGEX.replace(s, "").trim()
            s = PREFIX_PROSE_REGEX.replace(s, "").trim()
            if (s == prev) return@repeat
        }

        s = s.replace(
            Regex("""\s*=?\s*(?:\?+|_+|\.{2,}|\[[\s?_]*\]|\([\s?_]*\)|[☐□▯◻⬜❓]+)+\s*$"""),
            ""
        ).trim()
        if (s.endsWith("=")) {
            s = s.dropLast(1).trim()
        }
        return s
    }

    private fun normalizeMixedFractions(input: String): String {
        val mixedRegex = Regex("""(?<![\d./^a-zA-Z])(-?)(\d+)\s+(\d+)\s*/\s*(\d+)(?![\d./a-zA-Z])""")
        return mixedRegex.replace(input) { m ->
            val sign = m.groupValues[1]
            val whole = m.groupValues[2]
            val num = m.groupValues[3]
            val den = m.groupValues[4]
            if (sign == "-") "-($whole+$num/$den)" else "($whole+$num/$den)"
        }
    }

    /**
     * Converts Unicode radicals with exact precedence:
     * - `√(x + 5)` -> `sqrt(x + 5)`
     * - `√a + b` -> `sqrt(a) + b`
     * - `∛125` -> `cbrt(125)`
     * - `⁴√81` or `4√81` -> `root(4, 81)`
     */
    internal fun normalizeRadicals(input: String): String {
        var s = input
            .replace("∛", "cbrt_sym ")
            .replace("∜", "root4_sym ")

        // Detect superscript nth-root prefix e.g. ⁴√81 or ³√27
        val superRoot = Regex("""([⁰¹²³⁴⁵⁶⁷⁸⁹]+)\s*√""")
        s = superRoot.replace(s) { m ->
            val digits = m.groupValues[1].map { SUPERSCRIPT_MAP[it] ?: it }.joinToString("")
            "root${digits}_sym "
        }
        s = s.replace("√", "sqrt_sym ")

        // Replace markers in-place with proper argument grouping
        val markerRegex = Regex("""(sqrt_sym|cbrt_sym|root(\d+)_sym)\s*""")
        var idx = 0
        val out = StringBuilder(s.length + 16)
        while (idx < s.length) {
            val match = markerRegex.find(s, idx)
            if (match == null || match.range.first != idx) {
                if (match == null) {
                    out.append(s, idx, s.length)
                    break
                } else {
                    out.append(s, idx, match.range.first)
                    idx = match.range.first
                    continue
                }
            }
            val kind = match.groupValues[1]
            val rootN = match.groupValues[2]
            var pos = match.range.last + 1
            while (pos < s.length && s[pos].isWhitespace()) pos++

            val (arg, nextPos) = extractRadicalOperand(s, pos)
            when {
                kind == "sqrt_sym" -> out.append("sqrt(").append(arg).append(')')
                kind == "cbrt_sym" -> out.append("cbrt(").append(arg).append(')')
                rootN.isNotEmpty() -> out.append("root(").append(rootN).append(',').append(arg).append(')')
                else -> out.append("sqrt(").append(arg).append(')')
            }
            idx = nextPos
        }
        return out.toString()
    }

    private fun extractRadicalOperand(s: String, start: Int): Pair<String, Int> {
        if (start >= s.length) return "" to start
        if (s[start] == '(' || s[start] == '[' || s[start] == '{') {
            val open = s[start]
            val close = when (open) {
                '(' -> ')'
                '[' -> ']'
                else -> '}'
            }
            var depth = 0
            var i = start
            while (i < s.length) {
                val c = s[i]
                if (c == '(' || c == '[' || c == '{') depth++
                else if (c == ')' || c == ']' || c == '}') {
                    depth--
                    if (depth == 0 && (c == close || depth == 0)) {
                        return s.substring(start + 1, i) to (i + 1)
                    }
                }
                i++
            }
            return s.substring(start + 1) to s.length
        }

        // Single atomic operand: optional unary minus + digits(.digits)? OR single letter (not spanning "+ b")
        var i = start
        if (s[i] == '-' || s[i] == '−') i++
        if (i < s.length && (s[i].isDigit() || s[i] == '.')) {
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            return s.substring(start, i) to i
        }
        if (i < s.length && s[i].isLetter()) {
            i++
            return s.substring(start, i) to i
        }
        return s.substring(start, (start + 1).coerceAtMost(s.length)) to (start + 1).coerceAtMost(s.length)
    }

    private fun normalizeSymbols(s: String, angleUnitDegrees: Boolean): String {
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
                ch == 'π' -> sb.append("pi")
                ch == 'τ' -> sb.append("tau")
                ch == '≤' -> sb.append("<=")
                ch == '≥' -> sb.append(">=")
                ch == '°' -> {
                    // Explicit degree symbol inside radian mode multiplies by pi/180
                    if (!angleUnitDegrees) {
                        sb.append("*(pi/180)")
                    }
                }
                ch == ',' -> {
                    // Preserve commas inside function arguments like root(4, 81) or gcd(48, 18), strip thousands separators like 1,000
                    val prevDigit = i > 0 && s[i - 1].isDigit()
                    val nextThreeDigits = i + 3 < s.length &&
                        s[i + 1].isDigit() && s[i + 2].isDigit() && s[i + 3].isDigit() &&
                        (i + 4 >= s.length || !s[i + 4].isDigit())
                    val looksLikeFunctionArg = hasOpenFunctionParenBefore(sb)
                    if (prevDigit && nextThreeDigits && !looksLikeFunctionArg) {
                        // thousands separator -> omit comma
                    } else {
                        sb.append(',')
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
                SUBSCRIPT_MAP.containsKey(ch) -> {
                    val subDigits = StringBuilder()
                    while (i < s.length && SUBSCRIPT_MAP.containsKey(s[i])) {
                        subDigits.append(SUBSCRIPT_MAP[s[i]])
                        i++
                    }
                    sb.append(subDigits)
                    continue
                }
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    private fun hasOpenFunctionParenBefore(sb: StringBuilder): Boolean {
        var depth = 0
        for (j in sb.length - 1 downTo 0) {
            when (sb[j]) {
                ')' -> depth++
                '(' -> {
                    if (depth == 0) {
                        return j > 0 && sb[j - 1].isLetter()
                    }
                    depth--
                }
            }
        }
        return false
    }

    private fun normalizeAbsoluteBars(input: String): String {
        if (!input.contains('|')) return input
        val pipeCount = input.count { it == '|' }
        if (pipeCount % 2 != 0) return input
        val out = StringBuilder(input.length + 8)
        var open = true
        for (ch in input) {
            if (ch == '|') {
                if (open) out.append("abs(") else out.append(')')
                open = !open
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    /**
     * Converts trig power shorthand like `sin^2(x)` -> `(sin(x))^2`,
     * and argumentless trig like `sin 30` -> `sin(30)` or `log 100` -> `log(100)`.
     */
    private fun normalizeFunctionShorthands(input: String): String {
        var s = input
        // sin^2(x) -> (sin(x))^2
        val trigPow = Regex("""\b(sin|cos|tan|csc|cosec|sec|cot)\^(\d+)\s*\(([^()]+)\)""", RegexOption.IGNORE_CASE)
        s = trigPow.replace(s) { m ->
            "(${m.groupValues[1].lowercase()}(${m.groupValues[3]}))^${m.groupValues[2]}"
        }
        // sin 30 -> sin(30), sqrt 25 -> sqrt(25), ln 5 -> ln(5)
        val bareFnArg = Regex("""\b(sin|cos|tan|csc|cosec|sec|cot|asin|acos|atan|sqrt|cbrt|log10|log2|log|ln)\s+(-?\d+(?:\.\d+)?|pi|[a-zA-Z])\b(?!\s*\()""", RegexOption.IGNORE_CASE)
        s = bareFnArg.replace(s) { m ->
            "${m.groupValues[1].lowercase()}(${m.groupValues[2]})"
        }
        // Handle "mod": "17 mod 5" -> "mod(17, 5)"
        val modInfix = Regex("""(-?\d+(?:\.\d+)?)\s+\bmod\b\s+(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        s = modInfix.replace(s) { m ->
            "mod(${m.groupValues[1]},${m.groupValues[2]})"
        }
        return s
    }

    private fun normalizeXMultiplication(input: String): String {
        var result = input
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
