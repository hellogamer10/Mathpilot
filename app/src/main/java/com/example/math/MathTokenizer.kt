package com.example.math

internal sealed interface MathToken {
    data class NumberLit(val raw: String, val value: ExactNumber) : MathToken
    data class Variable(val name: Char) : MathToken
    data class Operator(val symbol: Char) : MathToken // +, -, *, /, ^
    data object Percent : MathToken
    data object LParen : MathToken
    data object RParen : MathToken
    data object Equals : MathToken
}

internal class MathParseException(message: String) : IllegalArgumentException(message)

/**
 * Converts normalized math strings into a flat stream of [MathToken]s,
 * inserting explicit multiplication tokens where implicit multiplication is used
 * (e.g., `2x`, `3(x - 2)`, `(2)(3)`, `5(4)`).
 */
internal object MathTokenizer {

    fun tokenize(normalized: String): List<MathToken> {
        if (normalized.isBlank()) throw MathParseException("Expression is empty")
        val rawTokens = ArrayList<MathToken>(normalized.length)
        var i = 0
        val len = normalized.length
        while (i < len) {
            val ch = normalized[i]
            when {
                ch.isWhitespace() -> i++
                ch.isDigit() || ch == '.' -> {
                    val start = i
                    var dotCount = 0
                    while (i < len && (normalized[i].isDigit() || normalized[i] == '.')) {
                        if (normalized[i] == '.') dotCount++
                        if (dotCount > 1) throw MathParseException("Invalid decimal number")
                        i++
                    }
                    val numStr = normalized.substring(start, i)
                    if (numStr == ".") throw MathParseException("Standalone decimal point")
                    val exact = Rational.fromDecimalString(numStr)
                        ?.let { ExactNumber.fromRational(it) }
                        ?: numStr.toDoubleOrNull()?.let { ExactNumber.fromDouble(it) }
                        ?: throw MathParseException("Invalid number: $numStr")
                    rawTokens.add(MathToken.NumberLit(numStr, exact))
                }
                ch.isLetter() -> {
                    // Reject multi-letter unknown identifiers (e.g., "sin", "log", "hello")
                    if (i + 1 < len && normalized[i + 1].isLetter()) {
                        val wordStart = i
                        while (i < len && normalized[i].isLetter()) i++
                        val word = normalized.substring(wordStart, i)
                        throw MathParseException("Unsupported function or text: '$word'")
                    }
                    rawTokens.add(MathToken.Variable(ch.lowercaseChar()))
                    i++
                }
                ch == '+' || ch == '-' || ch == '*' || ch == '/' || ch == '^' -> {
                    rawTokens.add(MathToken.Operator(ch))
                    i++
                }
                ch == '%' -> {
                    rawTokens.add(MathToken.Percent)
                    i++
                }
                ch == '(' -> {
                    rawTokens.add(MathToken.LParen)
                    i++
                }
                ch == ')' -> {
                    rawTokens.add(MathToken.RParen)
                    i++
                }
                ch == '=' -> {
                    rawTokens.add(MathToken.Equals)
                    i++
                }
                else -> throw MathParseException("Unexpected character: '$ch'")
            }
        }

        // Insert implicit multiplication where needed:
        // NumberLit / Variable / RParen / Percent followed by Variable or LParen,
        // or RParen / Variable followed by NumberLit.
        val result = ArrayList<MathToken>(rawTokens.size + 4)
        for (idx in rawTokens.indices) {
            val current = rawTokens[idx]
            if (idx > 0) {
                val prev = rawTokens[idx - 1]
                val prevEndsValue = prev is MathToken.NumberLit ||
                    prev is MathToken.Variable ||
                    prev is MathToken.RParen ||
                    prev is MathToken.Percent
                val currStartsValue = current is MathToken.Variable ||
                    current is MathToken.LParen
                val parenThenNumber = (prev is MathToken.RParen || prev is MathToken.Variable) &&
                    current is MathToken.NumberLit
                if ((prevEndsValue && currStartsValue) || parenThenNumber) {
                    result.add(MathToken.Operator('*'))
                }
            }
            result.add(current)
        }
        return result
    }
}
