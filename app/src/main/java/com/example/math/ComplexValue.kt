package com.example.math

import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin

/**
 * Deterministic complex number arithmetic (a + bi) supporting expressions,
 * complex roots, powers, and magnitude.
 */
internal data class ComplexValue(
    val re: Double,
    val im: Double
) {
    val isReal: Boolean get() = abs(im) < 1e-10
    val isZero: Boolean get() = abs(re) < 1e-10 && abs(im) < 1e-10

    operator fun unaryMinus(): ComplexValue = ComplexValue(-re, -im)
    operator fun plus(o: ComplexValue): ComplexValue = ComplexValue(re + o.re, im + o.im)
    operator fun minus(o: ComplexValue): ComplexValue = ComplexValue(re - o.re, im - o.im)
    operator fun times(o: ComplexValue): ComplexValue =
        ComplexValue(re * o.re - im * o.im, re * o.im + im * o.re)

    operator fun div(o: ComplexValue): ComplexValue {
        val denom = o.re * o.re + o.im * o.im
        if (denom < 1e-18) throw ArithmeticException("Division by zero")
        return ComplexValue((re * o.re + im * o.im) / denom, (im * o.re - re * o.im) / denom)
    }

    fun absVal(): Double = hypot(re, im)

    fun pow(exp: ComplexValue): ComplexValue {
        if (isZero && exp.isReal && exp.re <= 0.0) throw ArithmeticException("Undefined 0^0 or negative power of 0")
        if (isZero) return ComplexValue(0.0, 0.0)
        if (exp.isReal && abs(exp.re - round(exp.re)) < 1e-10 && abs(exp.re) <= 20.0) {
            val n = round(exp.re).toInt()
            var base = this
            var e = n
            if (e < 0) {
                base = ComplexValue(1.0, 0.0) / base
                e = -e
            }
            var res = ComplexValue(1.0, 0.0)
            repeat(e) { res *= base }
            return res
        }
        val r = absVal()
        val theta = atan2(im, re)
        val lnR = ln(r)
        val mag = kotlin.math.exp(exp.re * lnR - exp.im * theta)
        val ang = exp.re * theta + exp.im * lnR
        return ComplexValue(mag * cos(ang), mag * sin(ang))
    }

    fun format(): String {
        val rClean = if (abs(re) < 1e-10) 0.0 else re
        val iClean = if (abs(im) < 1e-10) 0.0 else im
        if (iClean == 0.0) return formatNum(rClean)
        val imStr = when {
            abs(iClean - 1.0) < 1e-10 -> "i"
            abs(iClean + 1.0) < 1e-10 -> "-i"
            else -> "${formatNum(iClean)}i"
        }
        if (rClean == 0.0) return imStr
        val absImStr = if (abs(abs(iClean) - 1.0) < 1e-10) "i" else "${formatNum(abs(iClean))}i"
        return if (iClean >= 0) "${formatNum(rClean)} + $absImStr" else "${formatNum(rClean)} - $absImStr"
    }

    companion object {
        fun formatNum(v: Double): String {
            if (abs(v) < 1e-10) return "0"
            val r = round(v)
            if (abs(v - r) < 1e-9 && abs(v) < 1e14) return r.toLong().toString()
            if (abs(v) >= 1e9 || (abs(v) > 0 && abs(v) < 1e-5)) {
                return String.format(Locale.US, "%.6g", v)
            }
            val s = String.format(Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')
            return if (s == "-0") "0" else s
        }
    }
}
