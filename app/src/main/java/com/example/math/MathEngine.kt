package com.example.math

import kotlin.math.abs

/**
 * Linear expression of the form (coeff * x + constant).
 * Allows exact symbolic evaluation and step generation for both pure arithmetic
 * (coeff == 0) and single-variable linear equations.
 */
internal data class LinearValue(
    val coeff: ExactNumber,
    val constant: ExactNumber,
    val varName: Char? = null
) {
    val isPureNumber: Boolean get() = coeff.isZero()

    operator fun unaryMinus(): LinearValue = LinearValue(-coeff, -constant, varName)

    operator fun plus(other: LinearValue): LinearValue {
        val v = mergeVar(varName, other.varName)
        return LinearValue(coeff + other.coeff, constant + other.constant, v)
    }

    operator fun minus(other: LinearValue): LinearValue {
        val v = mergeVar(varName, other.varName)
        return LinearValue(coeff - other.coeff, constant - other.constant, v)
    }

    operator fun times(other: LinearValue): LinearValue {
        val v = mergeVar(varName, other.varName)
        return when {
            isPureNumber && other.isPureNumber -> LinearValue(ExactNumber.ZERO, constant * other.constant, null)
            isPureNumber -> LinearValue(other.coeff * constant, other.constant * constant, v)
            other.isPureNumber -> LinearValue(coeff * other.constant, constant * other.constant, v)
            else -> throw MathParseException("Non-linear multiplication (e.g. x * x) is not supported")
        }
    }

    operator fun div(other: LinearValue): LinearValue {
        if (!other.isPureNumber) {
            throw MathParseException("Division by a variable is not supported")
        }
        if (other.constant.isZero()) {
            throw ArithmeticException("Division by zero")
        }
        return LinearValue(coeff / other.constant, constant / other.constant, varName)
    }

    fun pow(other: LinearValue): LinearValue {
        if (!isPureNumber || !other.isPureNumber) {
            if (!isPureNumber && other.isPureNumber && abs(other.constant.value - 1.0) < 1e-12) {
                return this
            }
            if (!isPureNumber && other.isPureNumber && abs(other.constant.value) < 1e-12) {
                return LinearValue(ExactNumber.ZERO, ExactNumber.ONE, null)
            }
            throw MathParseException("Variable exponents are not supported")
        }
        return LinearValue(ExactNumber.ZERO, constant.pow(other.constant), null)
    }

    fun format(variable: Char): String {
        val hasCoeff = !coeff.isZero()
        val hasConst = !constant.isZero()
        if (!hasCoeff && !hasConst) return "0"
        val sb = StringBuilder()
        if (hasCoeff) {
            val c = coeff.value
            when {
                abs(c - 1.0) < 1e-12 -> sb.append(variable)
                abs(c + 1.0) < 1e-12 -> sb.append('-').append(variable)
                else -> sb.append(coeff.formatDecimal()).append(variable)
            }
        }
        if (hasConst) {
            if (hasCoeff) {
                if (constant.value >= 0) {
                    sb.append(" + ").append(constant.formatDecimal())
                } else {
                    sb.append(" - ").append((-constant).formatDecimal())
                }
            } else {
                sb.append(constant.formatDecimal())
            }
        }
        return sb.toString()
    }

    companion object {
        private fun mergeVar(a: Char?, b: Char?): Char? {
            if (a != null && b != null && a != b) {
                throw MathParseException("Multiple variables ('$a' and '$b') are not supported")
            }
            return a ?: b
        }
    }
}

/**
 * Deterministic, offline recursive-descent parser and step-by-step solver
 * supporting arithmetic (order of operations, fractions, percentages, exponents,
 * Unicode superscripts, word problems) and single-variable linear equations.
 */
object MathEngine {

    fun solve(
        rawInput: String,
        source: ProblemSource = ProblemSource.MANUAL,
        confidence: Float? = null
    ): MathSolveResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return MathSolveResult.Failure(rawInput, null, "No expression provided.")
        }
        val normalized = try {
            MathNormalizer.normalize(trimmed)
        } catch (e: Exception) {
            return MathSolveResult.Failure(rawInput, null, e.message ?: "Unable to normalize input.")
        }

        val tokens = try {
            MathTokenizer.tokenize(normalized)
        } catch (e: MathParseException) {
            return MathSolveResult.Failure(rawInput, normalized, e.message ?: "Invalid syntax.")
        }

        val eqIndex = tokens.indexOfFirst { it is MathToken.Equals }
        val eqCount = tokens.count { it is MathToken.Equals }
        if (eqCount > 1) {
            return MathSolveResult.Failure(rawInput, normalized, "Multiple '=' signs are not supported.")
        }

        return try {
            if (eqIndex >= 0) {
                solveEquation(rawInput, normalized, tokens, eqIndex, source, confidence)
            } else {
                solveExpression(rawInput, normalized, tokens, source, confidence)
            }
        } catch (e: ArithmeticException) {
            MathSolveResult.Failure(rawInput, normalized, e.message ?: "Math error (e.g. division by zero).")
        } catch (e: MathParseException) {
            MathSolveResult.Failure(rawInput, normalized, e.message ?: "Malformed expression.")
        }
    }

    private fun solveExpression(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult {
        if (tokens.any { it is MathToken.Variable }) {
            return MathSolveResult.Failure(
                rawInput,
                normalized,
                "Expression contains an unassigned variable. Add '= ...' to solve an equation."
            )
        }
        val steps = mutableListOf<String>()
        val parser = RecursiveParser(tokens, steps)
        val value = parser.parseExpression()
        parser.expectEnd()

        val decimal = value.constant.formatDecimal()
        val exactFrac = value.constant.formatExactFractionOrNull()
        val finalSteps = buildList {
            add("Interpreted expression: ${prettyExpr(normalized)}")
            steps.distinct().take(6).forEach { add(it) }
            if (exactFrac != null) {
                add("Result: $exactFrac = $decimal")
            } else {
                add("Result: $decimal")
            }
        }
        val displayAnswer = if (exactFrac != null && normalized.contains('/')) {
            "$exactFrac ($decimal)"
        } else {
            decimal
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = prettyExpr(normalized),
            answer = displayAnswer,
            exactFraction = exactFrac,
            steps = finalSteps,
            confidence = confidence,
            source = source,
            isEquation = false
        )
    }

    private fun solveEquation(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        eqIndex: Int,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult {
        val leftTokens = tokens.subList(0, eqIndex)
        val rightTokens = tokens.subList(eqIndex + 1, tokens.size)
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) {
            return MathSolveResult.Failure(rawInput, normalized, "Equation must have expressions on both sides of '='.")
        }

        val leftSteps = mutableListOf<String>()
        val rightSteps = mutableListOf<String>()
        val leftParser = RecursiveParser(leftTokens, leftSteps)
        val leftVal = leftParser.parseExpression()
        leftParser.expectEnd()

        val rightParser = RecursiveParser(rightTokens, rightSteps)
        val rightVal = rightParser.parseExpression()
        rightParser.expectEnd()

        val variable = leftVal.varName ?: rightVal.varName
        if (variable == null) {
            // Pure numeric equality check
            val equal = (leftVal.constant - rightVal.constant).isZero()
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = prettyExpr(normalized),
                answer = if (equal) "True (${leftVal.constant.formatDecimal()} = ${rightVal.constant.formatDecimal()})"
                else "False (${leftVal.constant.formatDecimal()} ≠ ${rightVal.constant.formatDecimal()})",
                steps = listOf(
                    "Interpreted equation: ${prettyExpr(normalized)}",
                    "Evaluate left side: ${leftVal.constant.formatDecimal()}",
                    "Evaluate right side: ${rightVal.constant.formatDecimal()}"
                ),
                confidence = confidence,
                source = source,
                isEquation = true
            )
        }

        val steps = mutableListOf<String>()
        steps.add("Interpreted equation: ${prettyExpr(normalized)}")
        val simplifiedLeft = leftVal.format(variable)
        val simplifiedRight = rightVal.format(variable)
        if (simplifiedLeft != prettyExpr(normalized.substringBefore('=').trim()) ||
            simplifiedRight != prettyExpr(normalized.substringAfter('=').trim())
        ) {
            steps.add("Expand & simplify both sides: $simplifiedLeft = $simplifiedRight")
        }

        val netCoeff = leftVal.coeff - rightVal.coeff
        val netConst = rightVal.constant - leftVal.constant

        if (netCoeff.isZero()) {
            return if (netConst.isZero()) {
                steps.add("Both sides are identical (0 = 0)")
                MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = prettyExpr(normalized),
                    answer = "Infinite solutions",
                    steps = steps,
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            } else {
                steps.add("Variables cancel leaving 0 = ${netConst.formatDecimal()}")
                MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = prettyExpr(normalized),
                    answer = "No solution",
                    steps = steps,
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
        }

        val coeffStr = when {
            abs(netCoeff.value - 1.0) < 1e-12 -> variable.toString()
            abs(netCoeff.value + 1.0) < 1e-12 -> "-$variable"
            else -> "${netCoeff.formatDecimal()}$variable"
        }
        steps.add("Isolate $variable terms: $coeffStr = ${netConst.formatDecimal()}")

        val solution = netConst / netCoeff
        if (abs(netCoeff.value - 1.0) >= 1e-12) {
            steps.add("Divide both sides by ${netCoeff.formatDecimal()}: $variable = ${netConst.formatDecimal()} ÷ ${netCoeff.formatDecimal()}")
        }
        val decimal = solution.formatDecimal()
        val exactFrac = solution.formatExactFractionOrNull()
        val answerText = if (exactFrac != null) "$variable = $exactFrac ($decimal)" else "$variable = $decimal"
        steps.add("Solution: $answerText")

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = prettyExpr(normalized),
            answer = answerText,
            exactFraction = exactFrac,
            steps = steps,
            confidence = confidence,
            source = source,
            isEquation = true
        )
    }

    private fun prettyExpr(normalized: String): String {
        return normalized
            .replace('*', '×')
            .replace("  ", " ")
            .trim()
    }

    private class RecursiveParser(
        private val tokens: List<MathToken>,
        private val steps: MutableList<String>
    ) {
        private var pos = 0

        fun expectEnd() {
            if (pos < tokens.size) {
                throw MathParseException("Unexpected token near '${describeToken(tokens[pos])}'")
            }
        }

        // expression := term (('+' | '-') term)*
        // Handles percentage addition/subtraction: "150 + 20%" -> 150 + (150 * 0.20)
        fun parseExpression(): LinearValue {
            var left = parseTerm()
            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && (tok.symbol == '+' || tok.symbol == '-')) {
                    pos++
                    val isRightSinglePercent = isNextSinglePercentTerm()
                    val right = parseTerm()
                    val effectiveRight = if (isRightSinglePercent && left.isPureNumber && right.isPureNumber) {
                        val pctAmount = left.constant * right.constant
                        steps.add("Percentage adjustment: ${left.constant.formatDecimal()} ${tok.symbol} ${(right.constant.value * 100).let { ExactNumber.fromDouble(it).formatDecimal() }}% (${pctAmount.formatDecimal()})")
                        LinearValue(ExactNumber.ZERO, pctAmount, null)
                    } else {
                        right
                    }
                    val beforeL = left
                    left = if (tok.symbol == '+') left + effectiveRight else left - effectiveRight
                    if (beforeL.isPureNumber && effectiveRight.isPureNumber && !isRightSinglePercent) {
                        steps.add("Compute ${beforeL.constant.formatDecimal()} ${tok.symbol} ${effectiveRight.constant.formatDecimal()} = ${left.constant.formatDecimal()}")
                    }
                } else {
                    break
                }
            }
            return left
        }

        private fun isNextSinglePercentTerm(): Boolean {
            return pos + 1 < tokens.size &&
                tokens[pos] is MathToken.NumberLit &&
                tokens[pos + 1] is MathToken.Percent &&
                (pos + 2 >= tokens.size || tokens[pos + 2].let {
                    it is MathToken.Operator && (it.symbol == '+' || it.symbol == '-') || it is MathToken.RParen || it is MathToken.Equals
                })
        }

        // term := power (('*' | '/') power)*
        private fun parseTerm(): LinearValue {
            var left = parsePower()
            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && (tok.symbol == '*' || tok.symbol == '/')) {
                    pos++
                    val right = parsePower()
                    val beforeL = left
                    left = if (tok.symbol == '*') left * right else left / right
                    if (beforeL.isPureNumber && right.isPureNumber) {
                        val opSym = if (tok.symbol == '*') '×' else '÷'
                        val resStr = left.constant.formatExactFractionOrNull()?.let {
                            if (tok.symbol == '/' && !beforeL.constant.formatDecimal().contains('.')) "$it (${left.constant.formatDecimal()})"
                            else left.constant.formatDecimal()
                        } ?: left.constant.formatDecimal()
                        steps.add("Compute ${beforeL.constant.formatDecimal()} $opSym ${right.constant.formatDecimal()} = $resStr")
                    }
                } else {
                    break
                }
            }
            return left
        }

        // power := unary ('^' power)? (right-associative)
        private fun parsePower(): LinearValue {
            val base = parseUnary()
            if (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && tok.symbol == '^') {
                    pos++
                    val exp = parsePower()
                    val res = base.pow(exp)
                    if (base.isPureNumber && exp.isPureNumber) {
                        steps.add("Compute ${base.constant.formatDecimal()}^${exp.constant.formatDecimal()} = ${res.constant.formatDecimal()}")
                    }
                    return res
                }
            }
            return base
        }

        // unary := ('+' | '-') unary | postfix
        private fun parseUnary(): LinearValue {
            if (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && tok.symbol == '+') {
                    pos++
                    return parseUnary()
                }
                if (tok is MathToken.Operator && tok.symbol == '-') {
                    pos++
                    return -parseUnary()
                }
            }
            return parsePostfix()
        }

        // postfix := primary ('%')*
        private fun parsePostfix(): LinearValue {
            var value = parsePrimary()
            while (pos < tokens.size && tokens[pos] is MathToken.Percent) {
                pos++
                if (!value.isPureNumber) {
                    throw MathParseException("Percentage cannot be applied to a variable")
                }
                val pct = value.constant / ExactNumber.fromRational(Rational(100L, 1L))
                steps.add("Convert ${value.constant.formatDecimal()}% = ${pct.formatDecimal()}")
                value = LinearValue(ExactNumber.ZERO, pct, null)
            }
            return value
        }

        // primary := NumberLit | Variable | '(' expression ')'
        private fun parsePrimary(): LinearValue {
            if (pos >= tokens.size) {
                throw MathParseException("Unexpected end of expression")
            }
            return when (val tok = tokens[pos]) {
                is MathToken.NumberLit -> {
                    pos++
                    LinearValue(ExactNumber.ZERO, tok.value, null)
                }
                is MathToken.Variable -> {
                    pos++
                    LinearValue(ExactNumber.ONE, ExactNumber.ZERO, tok.name)
                }
                is MathToken.LParen -> {
                    pos++
                    val inner = parseExpression()
                    if (pos >= tokens.size || tokens[pos] !is MathToken.RParen) {
                        throw MathParseException("Missing closing parenthesis ')'")
                    }
                    pos++
                    inner
                }
                else -> throw MathParseException("Unexpected token '${describeToken(tok)}'")
            }
        }

        private fun describeToken(tok: MathToken): String = when (tok) {
            is MathToken.NumberLit -> tok.raw
            is MathToken.Variable -> tok.name.toString()
            is MathToken.Operator -> tok.symbol.toString()
            MathToken.Percent -> "%"
            MathToken.LParen -> "("
            MathToken.RParen -> ")"
            MathToken.Equals -> "="
        }
    }
}
