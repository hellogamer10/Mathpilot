package com.example.math

import kotlin.math.abs
import kotlin.math.pow

/**
 * Exact rational representation with safe Long arithmetic and GCD reduction.
 * Used when calculations remain rational (fractions, integers, percentages, linear equations)
 * so results like 3/4 + 1/2 preserve both exact "5/4" and decimal "1.25".
 */
internal data class Rational(val num: Long, val den: Long) {
    init {
        require(den != 0L) { "Division by zero" }
    }

    fun toDouble(): Double = num.toDouble() / den.toDouble()

    fun isWhole(): Boolean = den == 1L

    fun isZero(): Boolean = num == 0L

    operator fun unaryMinus(): Rational = create(-num, den)

    operator fun plus(other: Rational): Rational? {
        return try {
            val g = gcd(abs(den), abs(other.den))
            val lcmDen = Math.multiplyExact(den / g, other.den)
            val left = Math.multiplyExact(num, other.den / g)
            val right = Math.multiplyExact(other.num, den / g)
            create(Math.addExact(left, right), lcmDen)
        } catch (_: ArithmeticException) {
            null
        }
    }

    operator fun minus(other: Rational): Rational? = plus(-other)

    operator fun times(other: Rational): Rational? {
        return try {
            val g1 = gcd(abs(num), abs(other.den))
            val g2 = gcd(abs(other.num), abs(den))
            val n = Math.multiplyExact(num / g1, other.num / g2)
            val d = Math.multiplyExact(den / g2, other.den / g1)
            create(n, d)
        } catch (_: ArithmeticException) {
            null
        }
    }

    operator fun div(other: Rational): Rational? {
        if (other.num == 0L) throw ArithmeticException("Division by zero")
        return times(create(other.den, other.num))
    }

    fun formatFraction(): String = if (den == 1L) num.toString() else "$num/$den"

    companion object {
        val ZERO = Rational(0L, 1L)
        val ONE = Rational(1L, 1L)

        fun create(numerator: Long, denominator: Long): Rational {
            if (denominator == 0L) throw ArithmeticException("Division by zero")
            if (numerator == 0L) return ZERO
            var n = numerator
            var d = denominator
            if (d < 0L) {
                n = -n
                d = -d
            }
            val g = gcd(abs(n), d)
            return Rational(n / g, d / g)
        }

        fun fromDecimalString(raw: String): Rational? {
            val dot = raw.indexOf('.')
            if (dot < 0) {
                return raw.toLongOrNull()?.let { Rational(it, 1L) }
            }
            val intPart = raw.substring(0, dot).ifEmpty { "0" }
            val fracPart = raw.substring(dot + 1)
            if (fracPart.length > 9) return null
            val scale = 10.0.pow(fracPart.length).toLong()
            val combinedStr = (if (intPart == "-") "-0" else intPart) + fracPart
            val combined = combinedStr.toLongOrNull() ?: return null
            return create(combined, scale)
        }

        private tailrec fun gcd(a: Long, b: Long): Long {
            return if (b == 0L) (if (a == 0L) 1L else a) else gcd(b, a % b)
        }
    }
}

/**
 * Represents a numeric value that keeps exact Rational precision whenever possible,
 * seamlessly falling back to Double for large numbers or non-integer exponents.
 */
internal data class ExactNumber(
    val value: Double,
    val rational: Rational? = null
) {
    fun isZero(): Boolean = abs(value) < 1e-12

    operator fun unaryMinus(): ExactNumber = ExactNumber(-value, rational?.let { -it })

    operator fun plus(other: ExactNumber): ExactNumber {
        val r = if (rational != null && other.rational != null) rational + other.rational else null
        return ExactNumber(r?.toDouble() ?: (value + other.value), r)
    }

    operator fun minus(other: ExactNumber): ExactNumber {
        val r = if (rational != null && other.rational != null) rational - other.rational else null
        return ExactNumber(r?.toDouble() ?: (value - other.value), r)
    }

    operator fun times(other: ExactNumber): ExactNumber {
        val r = if (rational != null && other.rational != null) rational * other.rational else null
        return ExactNumber(r?.toDouble() ?: (value * other.value), r)
    }

    operator fun div(other: ExactNumber): ExactNumber {
        if (other.isZero()) throw ArithmeticException("Division by zero")
        val r = if (rational != null && other.rational != null) rational / other.rational else null
        return ExactNumber(r?.toDouble() ?: (value / other.value), r)
    }

    fun pow(exponent: ExactNumber): ExactNumber {
        val expDouble = exponent.value
        if (abs(value) < 1e-12 && expDouble <= 0.0) {
            throw ArithmeticException("Undefined zero exponent")
        }
        val r = rational?.let { baseR ->
            val expR = exponent.rational
            if (expR != null && expR.isWhole() && abs(expR.num) <= 12L) {
                integerPow(baseR, expR.num.toInt())
            } else null
        }
        val res = r?.toDouble() ?: value.pow(expDouble)
        if (res.isNaN() || res.isInfinite()) {
            throw ArithmeticException("Result is undefined or out of range")
        }
        return ExactNumber(res, r)
    }

    fun formatDecimal(): String {
        if (abs(value) < 1e-12) return "0"
        val roundedLong = kotlin.math.round(value).toLong()
        if (abs(value - roundedLong.toDouble()) < 1e-10 && abs(value) < 1e15) {
            return roundedLong.toString()
        }
        val formatted = String.format(java.util.Locale.US, "%.8f", value)
            .trimEnd('0')
            .trimEnd('.')
        return if (formatted == "-0") "0" else formatted
    }

    fun formatExactFractionOrNull(): String? {
        val r = rational ?: return null
        if (r.den <= 1L || r.den > 10_000L) return null
        return r.formatFraction()
    }

    companion object {
        val ZERO = ExactNumber(0.0, Rational.ZERO)
        val ONE = ExactNumber(1.0, Rational.ONE)

        fun fromDouble(d: Double): ExactNumber = ExactNumber(d, null)

        fun fromRational(r: Rational): ExactNumber = ExactNumber(r.toDouble(), r)

        private fun integerPow(base: Rational, exp: Int): Rational? {
            return try {
                var effectiveBase = base
                var e = exp
                if (e < 0) {
                    if (effectiveBase.num == 0L) return null
                    effectiveBase = Rational.create(effectiveBase.den, effectiveBase.num)
                    e = -e
                }
                var result = Rational.ONE
                repeat(e) {
                    result = (result * effectiveBase) ?: return null
                }
                result
            } catch (_: ArithmeticException) {
                null
            }
        }
    }
}
