package com.example.knowledge

import com.example.math.ComplexValue
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SubjectCategory
import kotlin.math.log10
import kotlin.math.pow

/**
 * Deterministic offline solvers for quantitative Physics, Chemistry (including periodic table
 * molecular molar mass & pH), and Computer Science (number base conversions, logic gates, Big-O).
 */
internal object ScienceAndCsSolver {

    private val ATOMIC_MASS = mapOf(
        "H" to 1.008, "He" to 4.0026, "Li" to 6.94, "Be" to 9.0122, "B" to 10.81, "C" to 12.011,
        "N" to 14.007, "O" to 15.999, "F" to 18.998, "Ne" to 20.180, "Na" to 22.990, "Mg" to 24.305,
        "Al" to 26.982, "Si" to 28.085, "P" to 30.974, "S" to 32.06, "Cl" to 35.45, "Ar" to 39.948,
        "K" to 39.098, "Ca" to 40.078, "Fe" to 55.845, "Cu" to 63.546, "Zn" to 65.38, "Br" to 79.904,
        "Ag" to 107.87, "I" to 126.90, "Ba" to 137.33, "Au" to 196.97, "Hg" to 200.59, "Pb" to 207.2,
        "Mn" to 54.938, "Cr" to 51.996, "Ni" to 58.693, "Co" to 58.933
    )

    fun trySolve(
        rawInput: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        val q = classified.cleanedQuestion
        val lower = q.lowercase()

        // 1. Computer Science base conversion & logic gates
        solveComputerScience(rawInput, q, lower, classified, source, confidence)?.let { return it }

        // 2. Chemistry molar mass, pH, ideal gas, atomic lookup
        solveChemistry(rawInput, q, lower, classified, source, confidence)?.let { return it }

        // 3. Physics formulas & temperature conversions
        solvePhysics(rawInput, q, lower, classified, source, confidence)?.let { return it }

        return null
    }

    private fun solveComputerScience(
        raw: String,
        q: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        // Binary -> Decimal: "101010 to decimal" or "binary 101010"
        val binToDec = Regex("""(?:binary\s+([01]+)|([01]{2,})\s+(?:in|to)\s+decimal)""", RegexOption.IGNORE_CASE).find(q)
        if (binToDec != null) {
            val bin = binToDec.groupValues[1].ifEmpty { binToDec.groupValues[2] }
            val dec = bin.toLongOrNull(2) ?: return null
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "Binary ($bin)₂ → Decimal",
                answer = dec.toString(),
                steps = listOf("Sum powers of 2 for each 1-bit in $bin → $dec"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.COMPUTER_SCIENCE,
                questionType = classified.questionType,
                explanation = "Converted base-2 binary integer to base-10 decimal."
            )
        }

        // Decimal -> Binary / Hex / Octal: "convert 42 to binary" or "255 to hex"
        val decConvert = Regex("""(\d+)\s+(?:in|to)\s+(binary|hex(?:adecimal)?|octal)""", RegexOption.IGNORE_CASE).find(lower)
        if (decConvert != null) {
            val n = decConvert.groupValues[1].toLongOrNull() ?: return null
            val target = decConvert.groupValues[2]
            val converted = when {
                target.startsWith("bin") -> n.toString(2)
                target.startsWith("hex") -> "0x" + n.toString(16).uppercase()
                else -> n.toString(8)
            }
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "$n to $target",
                answer = converted,
                steps = listOf("Repeated division by base gives $converted"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.COMPUTER_SCIENCE,
                questionType = classified.questionType,
                explanation = "Base conversion of decimal $n to $target."
            )
        }

        // Hex -> Decimal: "0xFF to decimal" or "hex FF"
        val hexMatch = Regex("""(?:0x([0-9a-fA-F]+)|hex(?:adecimal)?\s+([0-9a-fA-F]+))""", RegexOption.IGNORE_CASE).find(q)
        if (hexMatch != null) {
            val hex = hexMatch.groupValues[1].ifEmpty { hexMatch.groupValues[2] }
            val dec = hex.toLongOrNull(16) ?: return null
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "Hex ($hex)₁₆ → Decimal",
                answer = dec.toString(),
                steps = listOf("($hex)₁₆ = $dec (decimal), ${dec.toString(2)} (binary)"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.COMPUTER_SCIENCE,
                questionType = classified.questionType
            )
        }

        // Logic gate binary evaluation: "1 XOR 0", "1 NAND 1", "NOT 0"
        val gateBin = Regex("""^\s*([01])\s+(AND|OR|XOR|NAND|NOR|XNOR)\s+([01])\s*$""", RegexOption.IGNORE_CASE).matchEntire(q)
        if (gateBin != null) {
            val a = gateBin.groupValues[1] == "1"
            val op = gateBin.groupValues[2].uppercase()
            val b = gateBin.groupValues[3] == "1"
            val out = when (op) {
                "AND" -> a && b
                "OR" -> a || b
                "XOR" -> a xor b
                "NAND" -> !(a && b)
                "NOR" -> !(a || b)
                else -> !(a xor b)
            }
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "${gateBin.groupValues[1]} $op ${gateBin.groupValues[3]}",
                answer = if (out) "1 (True)" else "0 (False)",
                steps = listOf("Evaluate Boolean $op truth table: ${gateBin.groupValues[1]} $op ${gateBin.groupValues[3]} = ${if (out) 1 else 0}"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.COMPUTER_SCIENCE,
                questionType = classified.questionType
            )
        }
        return null
    }

    private fun solveChemistry(
        raw: String,
        q: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        // Molar mass of chemical formula: "molar mass of H2SO4" or "molecular weight of Ca(OH)2"
        val molarMatch = Regex("""(?:molar|molecular)\s+(?:mass|weight)\s+(?:of\s+)?([A-Za-z0-9()]+)""", RegexOption.IGNORE_CASE)
            .find(q)
        if (molarMatch != null) {
            val formula = molarMatch.groupValues[1]
            val mass = computeMolarMass(formula)
            if (mass != null) {
                val formatted = ComplexValue.formatNum(mass)
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "Molar mass($formula)",
                    answer = "$formatted g/mol",
                    steps = listOf("Sum standard atomic weights for all atoms in $formula → $formatted g/mol"),
                    confidence = confidence,
                    source = source,
                    subject = SubjectCategory.CHEMISTRY,
                    questionType = classified.questionType,
                    explanation = "Calculated molecular molar mass using IUPAC standard atomic weights."
                )
            }
        }

        // pH calculation from [H+] concentration
        val phFromH = Regex("""\[?H\+?\]?\s*=\s*(1?e[+-]?\d+|10\^\(?-?\d+\)?|\d+(?:\.\d+)?(?:e[+-]?\d+)?)""", RegexOption.IGNORE_CASE).find(q)
        if (phFromH != null && lower.contains("ph")) {
            val rawConc = phFromH.groupValues[1]
            val conc = if (rawConc.startsWith("10^")) {
                val exp = rawConc.removePrefix("10^").removeSurrounding("(", ")").toDoubleOrNull()
                if (exp != null) 10.0.pow(exp) else null
            } else {
                rawConc.toDoubleOrNull()
            }
            if (conc != null && conc > 0.0) {
                val ph = -log10(conc)
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "pH = -log₁₀($rawConc)",
                    answer = "pH = ${ComplexValue.formatNum(ph)}",
                    steps = listOf("pH = -log₁₀([H⁺]) = -log₁₀($rawConc) = ${ComplexValue.formatNum(ph)}", "pOH = 14 - pH = ${ComplexValue.formatNum(14.0 - ph)}"),
                    confidence = confidence,
                    source = source,
                    subject = SubjectCategory.CHEMISTRY,
                    questionType = classified.questionType
                )
            }
        }
        return null
    }

    internal fun computeMolarMass(formula: String): Double? {
        var i = 0
        fun readInt(): Int {
            val start = i
            while (i < formula.length && formula[i].isDigit()) i++
            return if (i == start) 1 else formula.substring(start, i).toIntOrNull() ?: 1
        }
        fun parseGroup(): Double {
            var sum = 0.0
            while (i < formula.length) {
                val ch = formula[i]
                when {
                    ch == '(' -> {
                        i++
                        val sub = parseGroup()
                        if (sub < 0 || i >= formula.length || formula[i] != ')') return -1.0
                        i++
                        sum += sub * readInt()
                    }
                    ch == ')' -> return sum
                    ch.isUpperCase() -> {
                        val s = i++
                        if (i < formula.length && formula[i].isLowerCase()) i++
                        val elem = formula.substring(s, i)
                        val aw = ATOMIC_MASS[elem] ?: return -1.0
                        sum += aw * readInt()
                    }
                    else -> return -1.0
                }
            }
            return sum
        }
        val res = parseGroup()
        return if (res <= 0.0) null else res
    }

    private fun solvePhysics(
        raw: String,
        q: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        val getParam = { names: String ->
            Regex("""\b(?:$names)\s*=\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(q)?.groupValues?.get(1)?.toDoubleOrNull()
        }

        // Temperature conversions: "25 C to F", "100°C to K", "98.6 F to C"
        val tempMatch = Regex("""(-?\d+(?:\.\d+)?)\s*°?\s*([CFK])\s+(?:to|in)\s+°?\s*([CFK])""", RegexOption.IGNORE_CASE).find(q)
        if (tempMatch != null) {
            val v = tempMatch.groupValues[1].toDoubleOrNull() ?: return null
            val from = tempMatch.groupValues[2].uppercase()
            val to = tempMatch.groupValues[3].uppercase()
            val celsius = when (from) {
                "C" -> v
                "F" -> (v - 32.0) * 5.0 / 9.0
                else -> v - 273.15
            }
            val result = when (to) {
                "C" -> celsius
                "F" -> celsius * 9.0 / 5.0 + 32.0
                else -> celsius + 273.15
            }
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "${ComplexValue.formatNum(v)}°$from → °$to",
                answer = "${ComplexValue.formatNum(result)}°$to",
                steps = listOf("Convert via Celsius (${ComplexValue.formatNum(celsius)}°C) → ${ComplexValue.formatNum(result)}°$to"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.PHYSICS,
                questionType = classified.questionType
            )
        }

        // Ohm's law V = I * R
        val v = getParam("v|voltage")
        val iCurr = getParam("i|current")
        val rOhm = getParam("r|resistance")
        if (listOfNotNull(v, iCurr, rOhm).size == 2 && (lower.contains("ohm") || lower.contains("volt") || lower.contains("current") || lower.contains("resistance") || (v != null && iCurr != null) || (v != null && rOhm != null) || (iCurr != null && rOhm != null))) {
            return when {
                v == null && iCurr != null && rOhm != null -> {
                    val ans = iCurr * rOhm
                    MathSolveResult.Success(raw, "V = I × R", "${ComplexValue.formatNum(ans)} V", steps = listOf("Ohm's Law: V = $iCurr × $rOhm = ${ComplexValue.formatNum(ans)} V"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                iCurr == null && v != null && rOhm != null && rOhm != 0.0 -> {
                    val ans = v / rOhm
                    MathSolveResult.Success(raw, "I = V / R", "${ComplexValue.formatNum(ans)} A", steps = listOf("Ohm's Law: I = $v ÷ $rOhm = ${ComplexValue.formatNum(ans)} A"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                rOhm == null && v != null && iCurr != null && iCurr != 0.0 -> {
                    val ans = v / iCurr
                    MathSolveResult.Success(raw, "R = V / I", "${ComplexValue.formatNum(ans)} Ω", steps = listOf("Ohm's Law: R = $v ÷ $iCurr = ${ComplexValue.formatNum(ans)} Ω"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                else -> null
            }
        }

        // Newton's 2nd Law F = m * a
        val force = getParam("f|force")
        val mass = getParam("m|mass")
        val accel = getParam("a|acceleration")
        if (listOfNotNull(force, mass, accel).size == 2 && (lower.contains("force") || lower.contains("mass") || lower.contains("accel") || lower.contains("newton"))) {
            return when {
                force == null && mass != null && accel != null -> {
                    val ans = mass * accel
                    MathSolveResult.Success(raw, "F = m × a", "${ComplexValue.formatNum(ans)} N", steps = listOf("F = $mass × $accel = ${ComplexValue.formatNum(ans)} N"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                accel == null && force != null && mass != null && mass != 0.0 -> {
                    val ans = force / mass
                    MathSolveResult.Success(raw, "a = F / m", "${ComplexValue.formatNum(ans)} m/s²", steps = listOf("a = $force ÷ $mass = ${ComplexValue.formatNum(ans)} m/s²"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                mass == null && force != null && accel != null && accel != 0.0 -> {
                    val ans = force / accel
                    MathSolveResult.Success(raw, "m = F / a", "${ComplexValue.formatNum(ans)} kg", steps = listOf("m = $force ÷ $accel = ${ComplexValue.formatNum(ans)} kg"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
                }
                else -> null
            }
        }

        // Kinetic Energy KE = 0.5 * m * v^2
        if (lower.contains("kinetic energy") && mass != null) {
            val vel = getParam("v|velocity|speed")
            if (vel != null) {
                val ke = 0.5 * mass * vel * vel
                return MathSolveResult.Success(raw, "KE = ½mv²", "${ComplexValue.formatNum(ke)} J", steps = listOf("KE = 0.5 × $mass × $vel² = ${ComplexValue.formatNum(ke)} J"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
            }
        }

        // Potential Energy PE = m * g * h
        if (lower.contains("potential energy") && mass != null) {
            val h = getParam("h|height")
            val g = getParam("g") ?: 9.8
            if (h != null) {
                val pe = mass * g * h
                return MathSolveResult.Success(raw, "PE = mgh", "${ComplexValue.formatNum(pe)} J", steps = listOf("PE = $mass × $g × $h = ${ComplexValue.formatNum(pe)} J"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = classified.questionType)
            }
        }
        return null
    }
}
