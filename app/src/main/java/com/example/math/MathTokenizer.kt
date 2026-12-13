package com.example.math

internal enum class InequalityOp(val symbol: String) {
    LT("<"),
    GT(">"),
    LE("<="),
    GE(">=")
}

internal sealed interface MathToken {
    data class NumberLit(val raw: String, val value: ExactNumber) : MathToken
    data class Variable(val name: Char) : MathToken
    data class Constant(val name: String, val value: Double) : MathToken
    data class FunctionName(val name: String) : MathToken
    data object ImaginaryUnit : MathToken
    data class Operator(val symbol: Char) : MathToken // +, -, *, /, ^
    data object Percent : MathToken
    data object Factorial : MathToken
    data object Comma : MathToken
    data object LParen : MathToken
    data object RParen : MathToken
    data object Equals : MathToken
    data class Inequality(val op: InequalityOp) : MathToken
}

internal class MathParseException(message: String) : IllegalArgumentException(message)

/**
 * Converts normalized math strings into a flat stream of [MathToken]s,
 * supporting functions (`sin`, `cos`, `log`, `ln`, `sqrt`, `cbrt`, `root`, `abs`, `gcd`, `lcm`, `nCr`, `nPr`),
 * constants (`pi`, `e`), imaginary unit `i`, scientific notation (`1.5e6`, `2e-3`),
 * factorials (`!`), inequalities (`<=`, `>=`, `<`, `>`), and implicit multiplication.
 */
internal object MathTokenizer {

    private val FUNCTIONS = setOf(
        "sin", "cos", "tan", "csc", "cosec", "sec", "cot",
        "asin", "acos", "atan", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh",
        "sqrt", "cbrt", "root", "abs",
        "log", "log10", "log2", "ln", "exp",
        "floor", "ceil", "round",
        "gcd", "lcm", "ncr", "npr", "comb", "perm", "fact", "mod"
    )

    private val CONSTANTS = mapOf(
        "pi" to Math.PI,
        "tau" to (2.0 * Math.PI),
        "phi" to 1.618033988749895,
        "inf" to Double.POSITIVE_INFINITY
    )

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
                    // Optional scientific notation exponent: 1.5e6, 2.3E-4, 4e+5
                    var hasSciExp = false
                    if (i < len && (normalized[i] == 'e' || normalized[i] == 'E')) {
                        val expStart = i
                        var j = i + 1
                        if (j < len && (normalized[j] == '+' || normalized[j] == '-')) j++
                        val digitStart = j
                        while (j < len && normalized[j].isDigit()) j++
                        if (j > digitStart) {
                            hasSciExp = true
                            i = j
                        } else {
                            i = expStart
                        }
                    }

                    val numStr = normalized.substring(start, i)
                    if (numStr == ".") throw MathParseException("Standalone decimal point")

                    val exact = if (!hasSciExp) {
                        Rational.fromDecimalString(numStr)
                            ?.let { ExactNumber.fromRational(it) }
                            ?: numStr.toDoubleOrNull()?.let { ExactNumber.fromDouble(it) }
                    } else {
                        val d = numStr.toDoubleOrNull()
                        d?.let {
                            if (it == it.toLong().toDouble() && kotlin.math.abs(it) < 1e14 && !numStr.contains('-') && numStr.length <= 12) {
                                ExactNumber.fromRational(Rational(it.toLong(), 1L))
                            } else {
                                ExactNumber.fromDouble(it)
                            }
                        }
                    } ?: throw MathParseException("Invalid number: $numStr")

                    rawTokens.add(MathToken.NumberLit(numStr, exact))
                }

                ch.isLetter() -> {
                    val wordStart = i
                    while (i < len && (normalized[i].isLetter() ||
                            (normalized[i].isDigit() && normalized.substring(wordStart, i).lowercase() in setOf("log", "log1")))
                    ) {
                        i++
                    }
                    // Check combinations like "log10", "log2", or "5C2"/"5P2" parsed earlier
                    val word = normalized.substring(wordStart, i)
                    val lower = word.lowercase()
                    when {
                        lower in FUNCTIONS -> {
                            rawTokens.add(MathToken.FunctionName(canonicalFunctionName(lower)))
                        }
                        lower in CONSTANTS -> {
                            rawTokens.add(MathToken.Constant(lower, CONSTANTS.getValue(lower)))
                        }
                        lower == "e" -> {
                            rawTokens.add(MathToken.Constant("e", Math.E))
                        }
                        lower == "i" -> {
                            rawTokens.add(MathToken.ImaginaryUnit)
                        }
                        word.length == 1 -> {
                            rawTokens.add(MathToken.Variable(lower[0]))
                        }
                        else -> {
                            // Could be implicit variable multiplication (e.g. "ab" or "xy" inside algebraic expressions like "(a^2 b^3)" -> "a", "b")
                            // Reject long prose words (> 4 chars) to avoid parsing English sentences as variables
                            if (word.length <= 4 && word.all { it.isLetter() }) {
                                for (c in lower) {
                                    when (c) {
                                        'e' -> rawTokens.add(MathToken.Constant("e", Math.E))
                                        'i' -> rawTokens.add(MathToken.ImaginaryUnit)
                                        else -> rawTokens.add(MathToken.Variable(c))
                                    }
                                }
                            } else {
                                throw MathParseException("Unsupported function or text: '$word'")
                            }
                        }
                    }
                }

                ch == '+' || ch == '-' || ch == '*' || ch == '/' || ch == '^' -> {
                    rawTokens.add(MathToken.Operator(ch))
                    i++
                }

                ch == '%' -> {
                    rawTokens.add(MathToken.Percent)
                    i++
                }

                ch == '!' -> {
                    if (i + 1 < len && normalized[i + 1] == '=') {
                        throw MathParseException("Inequality '!=' is not directly solvable")
                    }
                    rawTokens.add(MathToken.Factorial)
                    i++
                }

                ch == ',' -> {
                    rawTokens.add(MathToken.Comma)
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

                ch == '<' -> {
                    if (i + 1 < len && normalized[i + 1] == '=') {
                        rawTokens.add(MathToken.Inequality(InequalityOp.LE))
                        i += 2
                    } else {
                        rawTokens.add(MathToken.Inequality(InequalityOp.LT))
                        i++
                    }
                }

                ch == '>' -> {
                    if (i + 1 < len && normalized[i + 1] == '=') {
                        rawTokens.add(MathToken.Inequality(InequalityOp.GE))
                        i += 2
                    } else {
                        rawTokens.add(MathToken.Inequality(InequalityOp.GT))
                        i++
                    }
                }

                else -> throw MathParseException("Unexpected character: '$ch'")
            }
        }

        // Insert implicit multiplication where needed
        val result = ArrayList<MathToken>(rawTokens.size + 6)
        for (idx in rawTokens.indices) {
            val current = rawTokens[idx]
            if (idx > 0) {
                val prev = rawTokens[idx - 1]
                val prevEndsValue = prev is MathToken.NumberLit ||
                    prev is MathToken.Variable ||
                    prev is MathToken.Constant ||
                    prev is MathToken.ImaginaryUnit ||
                    prev is MathToken.RParen ||
                    prev is MathToken.Percent ||
                    prev is MathToken.Factorial

                val currStartsValue = current is MathToken.Variable ||
                    current is MathToken.Constant ||
                    current is MathToken.ImaginaryUnit ||
                    current is MathToken.FunctionName ||
                    current is MathToken.LParen

                val parenOrVarThenNumber = (prev is MathToken.RParen ||
                    prev is MathToken.Variable ||
                    prev is MathToken.Constant ||
                    prev is MathToken.ImaginaryUnit) &&
                    current is MathToken.NumberLit

                val needImplicitMul = (prevEndsValue && currStartsValue) || parenOrVarThenNumber
                // Never insert * between FunctionName and LParen
                if (needImplicitMul && prev !is MathToken.FunctionName) {
                    result.add(MathToken.Operator('*'))
                }
            }
            result.add(current)
        }
        return result
    }

    private fun canonicalFunctionName(lower: String): String = when (lower) {
        "arcsin" -> "asin"
        "arccos" -> "acos"
        "arctan" -> "atan"
        "cosec" -> "csc"
        "comb" -> "ncr"
        "perm" -> "npr"
        else -> lower
    }
}
