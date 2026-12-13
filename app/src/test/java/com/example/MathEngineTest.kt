package com.example

import com.example.math.MathCandidateExtractor
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MathEngineTest {

    @Test
    fun `basic arithmetic and order of operations`() {
        assertSolved("4 + 19", "23")
        assertSolved("25 - 8", "17")
        assertSolved("12 × 14", "168")
        assertSolved("12 x 14", "168")
        assertSolved("144 / 12", "12")
        assertSolved("(5 + 3) × 4", "32")
        assertSolved("2 + 3 * 4 - 6 / 2", "11")
        assertSolved("-5 + 12", "7")
        assertSolved("3.5 * 2.2", "7.7")
    }

    @Test
    fun `fractions mixed fractions percentages ratios and exponents`() {
        val frac = MathEngine.solve("3/4 + 1/2") as MathSolveResult.Success
        assertEquals("5/4 (1.25)", frac.answer)
        assertEquals("5/4", frac.exactFraction)

        assertSolved("1 3/4 + 1/4", "2")
        assertSolved("25% of 200", "50")
        assertSolved("150 + 20%", "180")
        assertSolved("5³", "125")
        assertSolved("2^3^2", "512")
        assertSolved("2^10", "1024")
        assertSolved("½ + ¼", "3/4 (0.75)")
        assertSolved("2:5 = x:20", "x = 8")
        assertSolved("divide 100 in ratio 2:3", "40 : 60")
    }

    @Test
    fun `scientific notation complex numbers and radicals with AST scoping`() {
        assertSolved("1.5e3 * 2", "3000")
        assertSolved("(2 + 3i) * (1 - 4i)", "14 - 5i")
        assertSolved("√25", "5")
        assertSolved("∛125", "5")
        assertSolved("⁴√81", "3")
        assertSolved("√(16 + 9)", "5")
        assertSolved("√16 + 9", "13")
        assertSolved("√(x + 5)", "√(x + 5)")
        assertSolved("(a^2*b^3)^(1/2)", "ab√b")

        val surd = MathEngine.solve("√72") as MathSolveResult.Success
        assertTrue(surd.answer.startsWith("6√2"))

        val rationalised = MathEngine.solve("1/√2") as MathSolveResult.Success
        assertTrue(rationalised.answer.startsWith("√2/2"))
    }

    @Test
    fun `word based arithmetic`() {
        assertSolved("Sum of 12 and 14", "26")
        assertSolved("Difference between 20 and 8", "12")
        assertSolved("Product of 5 and 6", "30")
        assertSolved("Divide 48 by 6", "8")
        assertSolved("Subtract 14 from 20", "6")
        assertSolved("What is 25% of 200?", "50")
    }

    @Test
    fun `linear quadratic cubic simultaneous inequalities absolute value and log exp equations`() {
        assertSolved("2x + 3 = 7", "x = 2")
        assertSolved("3(x - 2) = 9", "x = 5")
        assertSolved("2x + 5 = x + 9", "x = 4")
        assertSolved("-2x + 10 = 4", "x = 3")
        assertSolved("2x + 1 = 2x + 1", "Infinite solutions")
        assertSolved("2x + 1 = 2x + 5", "No solution")

        assertSolved("x^2 = 9", "x = 3, x = -3")
        assertSolved("x^2 - 5x + 6 = 0", "x = 3, x = 2")
        assertSolved("x^3 - 6x^2 + 11x - 6 = 0", "x = 1, x = 3, x = 2")
        assertSolved("2x + y = 5; x - y = 1", "x = 2, y = 1")
        assertSolved("-2x + 4 < 10", "x > -3")
        assertSolved("|2x - 3| = 5", "x = 4 or x = -1")
        assertSolved("log10(x) = 2", "x = 100")
        assertSolved("2^x = 16", "x = 4")
    }

    @Test
    fun `polynomial expansion and factorisation`() {
        assertSolved("(x + 2) * (x + 3)", "x^2 + 5x + 6")
        assertSolved("factor x^2 - 9", "(x - 3)(x + 3)")
    }

    @Test
    fun `geometry coordinate geometry and trigonometry`() {
        assertSolved("distance between (0, 0) and (3, 4)", "5")
        assertSolved("midpoint of (2, 4) and (6, 8)", "(4, 6)")
        assertSolved("triangle angles 50 and 60 find third", "70°")
        assertSolved("hypotenuse of 6 and 8", "10")
        assertSolved("sin(30)", "0.5")
        assertSolved("sin^2(x) + cos^2(x)", "1")

        val trigRad = MathEngine.solve("cos(0)", angleUnitDegrees = false) as MathSolveResult.Success
        assertEquals("1", trigRad.answer)
    }

    @Test
    fun `calculus matrices vectors statistics number theory and sequences`() {
        assertSolved("d/dx(x^3 + 2x)", "3x^2 + 2")
        assertSolved("integrate(3x^2)", "x^3 + C")
        assertSolved("integral from 0 to 2 of x^2 dx", "2.666667")
        assertSolved("lim x->2 (x^2 - 4)/(x - 2)", "4")
        assertSolved("det([[1,2],[3,4]])", "-2")
        assertSolved("dot([1,2,3],[4,5,6])", "32")
        assertSolved("mag([3,4])", "5")
        assertSolved("mean(2, 4, 6, 8)", "5")
        assertSolved("isprime(29)", "Prime")
        assertSolved("primefactors(60)", "2 × 2 × 3 × 5")
        assertSolved("2, 5, 8, 11, ...", "14")
    }

    @Test
    fun `error handling and unsupported math safety`() {
        val divZero = MathEngine.solve("10 / 0")
        assertTrue(divZero is MathSolveResult.Failure)

        val malformed = MathEngine.solve("(5 + 3")
        assertTrue(malformed is MathSolveResult.Failure)

        val multiVar = MathEngine.solve("x + y = 5")
        assertTrue(multiVar is MathSolveResult.Failure)
    }

    @Test
    fun `candidate extractor filters UI clock, dates, unary signs, counters, and selects math`() {
        val lines = listOf(
            "12:45" to null,
            "84%" to null,
            "+ 18" to null,
            "- 5" to null,
            "2026-12-13" to null,
            "3/10" to null,
            "A) 41" to null,
            "https://example.com" to null,
            "Solve: 3(x - 2) = 9" to null,
            "Settings" to null
        )
        val best = MathCandidateExtractor.extractBestCandidate(lines)
        assertEquals("x = 5", best?.solution?.answer)

        val onlyNoise = MathCandidateExtractor.extractBestCandidate(
            listOf(
                "12:45" to null,
                "99%" to null,
                "+ 18" to null,
                "- 5" to null,
                "2026-12-13" to null,
                "3/10" to null,
                "B) 25" to null
            )
        )
        assertNull(onlyNoise)
    }

    @Test
    fun `normalizes blank answer slots on quiz questions`() {
        assertSolved("7 × 8 = ___", "56")
        assertSolved("14 + 27 = [ ]", "41")
        assertSolved("9 × 6 = ☐", "54")
        assertSolved("12 x 4 = ?", "48")
    }

    @Test
    fun `multiplication variants, number words, and multi-term sums solve accurately`() {
        assertSolved("five time twelve", "60")
        assertSolved("5 times 12", "60")
        assertSolved("5 x 12", "60")
        assertSolved("5x12", "60")
        assertSolved("5x 12", "60")
        assertSolved("5 x12", "60")
        assertSolved("5 ✕ 12", "60")
        assertSolved("5 ✖ 12", "60")
        assertSolved("5 x (6 + 6)", "60")
        assertSolved("110+199+6836", "7145")
        assertSolved("one hundred and twenty-five plus seventy-five", "200")
        assertSolved("product of five and twelve", "60")
    }

    @Test
    fun `ignores text before question and preserves high OCR confidence`() {
        val cases = listOf(
            "Question 3: 5 times 12" to "60",
            "Level 2 - five time twelve" to "60",
            "Tap the correct answer: 110+199+6836" to "7145",
            "Please solve 5x 12 right now" to "60",
            "Round 4: What is twenty-four times three?" to "72",
            "Select the right one: 5 × 12 = ?" to "60"
        )
        for ((input, expected) in cases) {
            val candidate = MathCandidateExtractor.extractBestCandidate(listOf(input to null))
            assertTrue("Expected candidate for '$input'", candidate != null)
            assertEquals(expected, candidate!!.solution.answer)
            assertTrue(
                "Expected high confidence >= 0.90 for '$input', got ${candidate.solution.confidence}",
                (candidate.solution.confidence ?: 0f) >= 0.90f
            )
        }
    }

    private fun assertSolved(input: String, expectedAnswer: String) {
        val result = MathEngine.solve(input)
        assertTrue("Expected Success for '$input', got $result", result is MathSolveResult.Success)
        assertEquals(expectedAnswer, (result as MathSolveResult.Success).answer)
    }
}
