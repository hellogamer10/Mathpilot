package com.example.knowledge

import com.example.math.ComplexValue
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SubjectCategory
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Deterministic offline solvers for quantitative Physics (speed/distance/time,
 * kinematics equations of motion with numerical inputs, unit conversions,
 * Ohm's law, Newton's 2nd law, energy), Chemistry (molar mass, pH), and
 * Computer Science (number base conversions, logic gates).
 *
 * Non-numerical factual/conceptual questions are NOT solved here in Offline mode;
 * they belong to Online Knowledge / AI mode.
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

        // 1. Unit conversions (speed, length, mass, time, temperature, volume)
        solveUnitConversion(rawInput, q, lower, classified, source, confidence)?.let { return it }

        // 2. Computer Science base conversion & logic gates
        solveComputerScience(rawInput, q, lower, classified, source, confidence)?.let { return it }

        // 3. Chemistry molar mass & pH
        solveChemistry(rawInput, q, lower, classified, source, confidence)?.let { return it }

        // 4. Physics numerical formulas, kinematics & speed/distance/time
        solvePhysics(rawInput, q, lower, classified, source, confidence)?.let { return it }

        return null
    }

    private fun solveUnitConversion(
        raw: String,
        q: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        // Temperature conversions: "25 C to F", "100°C to K", "98.6 F to C"
        val tempMatch = Regex("""(-?\d+(?:\.\d+)?)\s*°?\s*([CFK])\s+(?:to|in|into)\s+°?\s*([CFK])\b""", RegexOption.IGNORE_CASE).find(q)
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
                questionType = QuestionType.NUMERICAL,
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

        // General SI / imperial unit conversion: "convert 72 km/h to m/s", "5 km in meters", "2500 g to kg"
        val unitMatch = Regex(
            """(-?\d+(?:\.\d+)?)\s*(km/h|kmph|m/s|mph|km|meters?|m|cm|mm|miles?|mi|ft|feet|inch(?:es)?|kg|g|mg|lb|lbs|hours?|hrs?|hr|h|minutes?|mins?|min|seconds?|sec|s|liters?|litres?|l|ml)\s+(?:to|in|into)\s+(km/h|kmph|m/s|mph|km|meters?|m|cm|mm|miles?|mi|ft|feet|inch(?:es)?|kg|g|mg|lb|lbs|hours?|hrs?|hr|h|minutes?|mins?|min|seconds?|sec|s|liters?|litres?|l|ml)\b""",
            RegexOption.IGNORE_CASE
        ).find(lower) ?: return null

        val value = unitMatch.groupValues[1].toDoubleOrNull() ?: return null
        val fromRaw = unitMatch.groupValues[2].lowercase()
        val toRaw = unitMatch.groupValues[3].lowercase()

        val (fromDim, fromFactor, fromLabel) = normalizeUnit(fromRaw) ?: return null
        val (toDim, toFactor, toLabel) = normalizeUnit(toRaw) ?: return null
        if (fromDim != toDim) return null

        val converted = value * fromFactor / toFactor
        val formatted = ComplexValue.formatNum(converted)
        val subj = if (fromDim == "speed") SubjectCategory.PHYSICS else SubjectCategory.MATHEMATICS
        return MathSolveResult.Success(
            rawInput = raw,
            interpretedExpression = "${ComplexValue.formatNum(value)} $fromLabel → $toLabel",
            answer = "$formatted $toLabel",
            steps = listOf(
                "Identify unit conversion ($fromDim): $fromLabel → $toLabel",
                "Compute ${ComplexValue.formatNum(value)} × ($fromFactor ÷ $toFactor) = $formatted $toLabel"
            ),
            confidence = confidence,
            source = source,
            subject = subj,
            questionType = QuestionType.NUMERICAL,
            verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
        )
    }

    private fun normalizeUnit(u: String): Triple<String, Double, String>? = when (u) {
        "km/h", "kmph" -> Triple("speed", 1.0 / 3.6, "km/h")
        "m/s" -> Triple("speed", 1.0, "m/s")
        "mph" -> Triple("speed", 0.44704, "mph")
        "km" -> Triple("length", 1000.0, "km")
        "m", "meter", "meters" -> Triple("length", 1.0, "m")
        "cm" -> Triple("length", 0.01, "cm")
        "mm" -> Triple("length", 0.001, "mm")
        "mi", "mile", "miles" -> Triple("length", 1609.344, "miles")
        "ft", "feet" -> Triple("length", 0.3048, "ft")
        "inch", "inches" -> Triple("length", 0.0254, "in")
        "kg" -> Triple("mass", 1000.0, "kg")
        "g" -> Triple("mass", 1.0, "g")
        "mg" -> Triple("mass", 0.001, "mg")
        "lb", "lbs" -> Triple("mass", 453.59237, "lb")
        "h", "hr", "hrs", "hour", "hours" -> Triple("time", 3600.0, "hours")
        "min", "mins", "minute", "minutes" -> Triple("time", 60.0, "min")
        "s", "sec", "second", "seconds" -> Triple("time", 1.0, "s")
        "l", "liter", "liters", "litre", "litres" -> Triple("volume", 1000.0, "L")
        "ml" -> Triple("volume", 1.0, "mL")
        else -> null
    }

    private fun solveComputerScience(
        raw: String,
        q: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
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
                questionType = QuestionType.NUMERICAL,
                explanation = "Converted base-2 binary integer to base-10 decimal.",
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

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
                questionType = QuestionType.NUMERICAL,
                explanation = "Base conversion of decimal $n to $target.",
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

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
                questionType = QuestionType.NUMERICAL,
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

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
                questionType = QuestionType.NUMERICAL,
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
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
                    questionType = QuestionType.NUMERICAL,
                    explanation = "Calculated molecular molar mass using IUPAC standard atomic weights.",
                    verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
                )
            }
        }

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
                    questionType = QuestionType.NUMERICAL,
                    verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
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
        // 1. Speed / Distance / Time word problems:
        // e.g. "A car travels 120 km in 2 hours. Find its average speed." -> 60 km/h
        solveSpeedDistanceTime(raw, lower, classified, source, confidence)?.let { return it }

        val getParam = { names: String ->
            Regex("""\b(?:$names)\s*=\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(q)?.groupValues?.get(1)?.toDoubleOrNull()
        }

        // 2. Kinematics numerical equations of motion: u, v, a, t, s
        val u = getParam("u")
        val v = getParam("v|final velocity")
        val a = getParam("a|acceleration")
        val t = getParam("t|time")
        val sDist = getParam("s|displacement|distance")
        if (listOfNotNull(u, v, a, t, sDist).size >= 3 && (lower.contains("motion") || lower.contains("velocity") || lower.contains("acceleration") || lower.contains("displacement"))) {
            // v = u + a*t
            if (v == null && u != null && a != null && t != null && !lower.contains("distance") && !lower.contains("displacement")) {
                val ans = u + a * t
                return MathSolveResult.Success(raw, "v = u + at", "${ComplexValue.formatNum(ans)} m/s", steps = listOf("First equation of motion: v = $u + ($a × $t) = ${ComplexValue.formatNum(ans)} m/s"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
            }
            // s = u*t + 0.5*a*t^2
            if (sDist == null && u != null && a != null && t != null && (lower.contains("distance") || lower.contains("displacement"))) {
                val ans = u * t + 0.5 * a * t * t
                return MathSolveResult.Success(raw, "s = ut + ½at²", "${ComplexValue.formatNum(ans)} m", steps = listOf("Second equation of motion: s = ($u × $t) + 0.5 × $a × $t² = ${ComplexValue.formatNum(ans)} m"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
            }
            // v^2 = u^2 + 2as
            if (v == null && u != null && a != null && sDist != null) {
                val v2 = u * u + 2.0 * a * sDist
                if (v2 >= 0.0) {
                    val ans = sqrt(v2)
                    return MathSolveResult.Success(raw, "v² = u² + 2as", "${ComplexValue.formatNum(ans)} m/s", steps = listOf("Third equation of motion: v² = $u² + 2($a)($sDist) = ${ComplexValue.formatNum(v2)}", "v = √${ComplexValue.formatNum(v2)} = ${ComplexValue.formatNum(ans)} m/s"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
            }
        }

        // 3. Ohm's law V = I * R
        val volt = getParam("v|voltage")
        val iCurr = getParam("i|current")
        val rOhm = getParam("r|resistance")
        if (listOfNotNull(volt, iCurr, rOhm).size == 2 && (lower.contains("ohm") || lower.contains("volt") || lower.contains("current") || lower.contains("resistance") || (volt != null && iCurr != null) || (volt != null && rOhm != null) || (iCurr != null && rOhm != null))) {
            return when {
                volt == null && iCurr != null && rOhm != null -> {
                    val ans = iCurr * rOhm
                    MathSolveResult.Success(raw, "V = I × R", "${ComplexValue.formatNum(ans)} V", steps = listOf("Ohm's Law: V = $iCurr × $rOhm = ${ComplexValue.formatNum(ans)} V"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                iCurr == null && volt != null && rOhm != null && rOhm != 0.0 -> {
                    val ans = volt / rOhm
                    MathSolveResult.Success(raw, "I = V / R", "${ComplexValue.formatNum(ans)} A", steps = listOf("Ohm's Law: I = $volt ÷ $rOhm = ${ComplexValue.formatNum(ans)} A"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                rOhm == null && volt != null && iCurr != null && iCurr != 0.0 -> {
                    val ans = volt / iCurr
                    MathSolveResult.Success(raw, "R = V / I", "${ComplexValue.formatNum(ans)} Ω", steps = listOf("Ohm's Law: R = $volt ÷ $iCurr = ${ComplexValue.formatNum(ans)} Ω"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                else -> null
            }
        }

        // 4. Newton's 2nd Law F = m * a
        val force = getParam("f|force")
        val mass = getParam("m|mass")
        val accel = getParam("a|acceleration")
        if (listOfNotNull(force, mass, accel).size == 2 && (lower.contains("force") || lower.contains("mass") || lower.contains("accel") || lower.contains("newton"))) {
            return when {
                force == null && mass != null && accel != null -> {
                    val ans = mass * accel
                    MathSolveResult.Success(raw, "F = m × a", "${ComplexValue.formatNum(ans)} N", steps = listOf("F = $mass × $accel = ${ComplexValue.formatNum(ans)} N"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                accel == null && force != null && mass != null && mass != 0.0 -> {
                    val ans = force / mass
                    MathSolveResult.Success(raw, "a = F / m", "${ComplexValue.formatNum(ans)} m/s²", steps = listOf("a = $force ÷ $mass = ${ComplexValue.formatNum(ans)} m/s²"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                mass == null && force != null && accel != null && accel != 0.0 -> {
                    val ans = force / accel
                    MathSolveResult.Success(raw, "m = F / a", "${ComplexValue.formatNum(ans)} kg", steps = listOf("m = $force ÷ $accel = ${ComplexValue.formatNum(ans)} kg"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
                }
                else -> null
            }
        }

        // 5. Kinetic Energy KE = 0.5 * m * v^2
        if (lower.contains("kinetic energy") && mass != null) {
            val vel = getParam("v|velocity|speed")
            if (vel != null) {
                val ke = 0.5 * mass * vel * vel
                return MathSolveResult.Success(raw, "KE = ½mv²", "${ComplexValue.formatNum(ke)} J", steps = listOf("KE = 0.5 × $mass × $vel² = ${ComplexValue.formatNum(ke)} J"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
            }
        }

        // 6. Potential Energy PE = m * g * h
        if (lower.contains("potential energy") && mass != null) {
            val h = getParam("h|height")
            val g = getParam("g") ?: 9.8
            if (h != null) {
                val pe = mass * g * h
                return MathSolveResult.Success(raw, "PE = mgh", "${ComplexValue.formatNum(pe)} J", steps = listOf("PE = $mass × $g × $h = ${ComplexValue.formatNum(pe)} J"), confidence = confidence, source = source, subject = SubjectCategory.PHYSICS, questionType = QuestionType.NUMERICAL, verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC)
            }
        }
        return null
    }

    private fun solveSpeedDistanceTime(
        raw: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        // Case 1: distance and time given -> find speed (v = d / t)
        val distRegex = Regex("""(\d+(?:\.\d+)?)\s*(km|kilometers?|kilometres?|meters?|m|miles?|mi)\b""")
        val timeRegex = Regex("""(\d+(?:\.\d+)?)\s*(hours?|hrs?|hr|h|minutes?|mins?|min|seconds?|sec|s)\b""")
        val speedRegex = Regex("""(\d+(?:\.\d+)?)\s*(km/h|kmph|m/s|mph)\b""")

        val distMatch = distRegex.find(lower)
        val timeMatch = timeRegex.find(lower)
        val speedMatch = speedRegex.find(lower)

        if (distMatch != null && timeMatch != null && (lower.contains("speed") || lower.contains("velocity")) && speedMatch == null) {
            val distVal = distMatch.groupValues[1].toDoubleOrNull() ?: return null
            val distUnit = distMatch.groupValues[2]
            val timeVal = timeMatch.groupValues[1].toDoubleOrNull() ?: return null
            val timeUnit = timeMatch.groupValues[2]
            if (timeVal <= 0.0) return null

            val wantsMetersPerSec = lower.contains("m/s")
            val wantsKmPerHr = lower.contains("km/h") || lower.contains("kmph")
            val isKm = distUnit.startsWith("km") || distUnit.startsWith("kilo")
            val isMeters = distUnit == "m" || distUnit.startsWith("meter")
            val isMiles = distUnit.startsWith("mi")
            val isHours = timeUnit.startsWith("h")
            val isMinutes = timeUnit.startsWith("min")
            val isSeconds = timeUnit == "s" || timeUnit.startsWith("sec")

            val (speed, outUnit, steps) = when {
                wantsMetersPerSec -> {
                    val distM = when {
                        isKm -> distVal * 1000.0
                        isMiles -> distVal * 1609.344
                        else -> distVal
                    }
                    val timeS = when {
                        isHours -> timeVal * 3600.0
                        isMinutes -> timeVal * 60.0
                        else -> timeVal
                    }
                    val ans = distM / timeS
                    Triple(
                        ans,
                        "m/s",
                        listOf(
                            "Formula: Average Speed = Distance ÷ Time",
                            "Convert units: ${ComplexValue.formatNum(distM)} m ÷ ${ComplexValue.formatNum(timeS)} s = ${ComplexValue.formatNum(ans)} m/s"
                        )
                    )
                }
                isKm && isHours -> {
                    val ans = distVal / timeVal
                    Triple(
                        ans,
                        "km/h",
                        listOf(
                            "Formula: Average Speed = Distance ÷ Time",
                            "Compute: ${ComplexValue.formatNum(distVal)} km ÷ ${ComplexValue.formatNum(timeVal)} hours = ${ComplexValue.formatNum(ans)} km/h"
                        )
                    )
                }
                isKm && isMinutes && (wantsKmPerHr || !isSeconds) -> {
                    val hours = timeVal / 60.0
                    val ans = distVal / hours
                    Triple(
                        ans,
                        "km/h",
                        listOf(
                            "Convert time: ${ComplexValue.formatNum(timeVal)} min = ${ComplexValue.formatNum(hours)} hours",
                            "Average Speed = ${ComplexValue.formatNum(distVal)} km ÷ ${ComplexValue.formatNum(hours)} h = ${ComplexValue.formatNum(ans)} km/h"
                        )
                    )
                }
                isMeters && isSeconds -> {
                    val ans = distVal / timeVal
                    Triple(
                        ans,
                        "m/s",
                        listOf(
                            "Formula: Average Speed = Distance ÷ Time",
                            "Compute: ${ComplexValue.formatNum(distVal)} m ÷ ${ComplexValue.formatNum(timeVal)} s = ${ComplexValue.formatNum(ans)} m/s"
                        )
                    )
                }
                isMiles && isHours -> {
                    val ans = distVal / timeVal
                    Triple(
                        ans,
                        "mph",
                        listOf(
                            "Formula: Average Speed = Distance ÷ Time",
                            "Compute: ${ComplexValue.formatNum(distVal)} miles ÷ ${ComplexValue.formatNum(timeVal)} hours = ${ComplexValue.formatNum(ans)} mph"
                        )
                    )
                }
                else -> {
                    val distM = when {
                        isKm -> distVal * 1000.0
                        isMiles -> distVal * 1609.344
                        else -> distVal
                    }
                    val timeS = when {
                        isHours -> timeVal * 3600.0
                        isMinutes -> timeVal * 60.0
                        else -> timeVal
                    }
                    val ans = distM / timeS
                    Triple(
                        ans,
                        "m/s",
                        listOf(
                            "Formula: Average Speed = Distance ÷ Time",
                            "Compute: ${ComplexValue.formatNum(distM)} m ÷ ${ComplexValue.formatNum(timeS)} s = ${ComplexValue.formatNum(ans)} m/s"
                        )
                    )
                }
            }

            val ansStr = "${ComplexValue.formatNum(speed)} $outUnit"
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "Speed = ${ComplexValue.formatNum(distVal)} $distUnit ÷ ${ComplexValue.formatNum(timeVal)} $timeUnit",
                answer = ansStr,
                steps = steps,
                confidence = confidence,
                source = source,
                subject = SubjectCategory.PHYSICS,
                questionType = QuestionType.NUMERICAL,
                explanation = "Average speed equals total distance divided by total time.",
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

        // Case 2: speed and time given -> find distance (d = v * t)
        if (speedMatch != null && timeMatch != null && lower.contains("distance") && distMatch == null) {
            val spd = speedMatch.groupValues[1].toDoubleOrNull() ?: return null
            val spdUnit = speedMatch.groupValues[2]
            val tVal = timeMatch.groupValues[1].toDoubleOrNull() ?: return null
            val tUnit = timeMatch.groupValues[2]
            val spdMs = when (spdUnit) {
                "km/h", "kmph" -> spd / 3.6
                "mph" -> spd * 0.44704
                else -> spd
            }
            val tSec = when {
                tUnit.startsWith("h") -> tVal * 3600.0
                tUnit.startsWith("min") -> tVal * 60.0
                else -> tVal
            }
            val distMeters = spdMs * tSec
            val (outVal, outUnit) = when {
                spdUnit.startsWith("km") && tUnit.startsWith("h") -> (spd * tVal) to "km"
                spdUnit == "mph" && tUnit.startsWith("h") -> (spd * tVal) to "miles"
                distMeters >= 1000.0 && spdUnit.startsWith("km") -> (distMeters / 1000.0) to "km"
                else -> distMeters to "m"
            }
            val ansStr = "${ComplexValue.formatNum(outVal)} $outUnit"
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "Distance = ${ComplexValue.formatNum(spd)} $spdUnit × ${ComplexValue.formatNum(tVal)} $tUnit",
                answer = ansStr,
                steps = listOf("Formula: Distance = Speed × Time", "Distance = $ansStr"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.PHYSICS,
                questionType = QuestionType.NUMERICAL,
                explanation = "Distance equals speed multiplied by time.",
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

        // Case 3: distance and speed given -> find time (t = d / v)
        if (distMatch != null && speedMatch != null && lower.contains("time") && timeMatch == null) {
            val dVal = distMatch.groupValues[1].toDoubleOrNull() ?: return null
            val dUnit = distMatch.groupValues[2]
            val sVal = speedMatch.groupValues[1].toDoubleOrNull() ?: return null
            val sUnit = speedMatch.groupValues[2]
            if (sVal <= 0.0) return null

            val dMeters = when {
                dUnit.startsWith("km") || dUnit.startsWith("kilo") -> dVal * 1000.0
                dUnit.startsWith("mi") -> dVal * 1609.344
                else -> dVal
            }
            val sMs = when (sUnit) {
                "km/h", "kmph" -> sVal / 3.6
                "mph" -> sVal * 0.44704
                else -> sVal
            }
            val sec = dMeters / sMs
            val (outVal, outUnit) = if ((dUnit.startsWith("km") || dUnit.startsWith("mi")) && (sUnit.startsWith("km") || sUnit == "mph")) {
                (sec / 3600.0) to "hours"
            } else {
                sec to "s"
            }
            val ansStr = "${ComplexValue.formatNum(outVal)} $outUnit"
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "Time = ${ComplexValue.formatNum(dVal)} $dUnit ÷ ${ComplexValue.formatNum(sVal)} $sUnit",
                answer = ansStr,
                steps = listOf("Formula: Time = Distance ÷ Speed", "Time = $ansStr"),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.PHYSICS,
                questionType = QuestionType.NUMERICAL,
                explanation = "Time equals distance divided by speed.",
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
            )
        }

        return null
    }
}
