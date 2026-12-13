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
    fun `fractions percentages and exponents`() {
        val frac = MathEngine.solve("3/4 + 1/2") as MathSolveResult.Success
        assertEquals("5/4 (1.25)", frac.answer)
        assertEquals("5/4", frac.exactFraction)

        assertSolved("25% of 200", "50")
        assertSolved("150 + 20%", "180")
        assertSolved("5³", "125")
        assertSolved("2^3^2", "512")
        assertSolved("½ + ¼", "3/4 (0.75)")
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
    fun `linear equation solver`() {
        assertSolved("2x + 3 = 7", "x = 2")
        assertSolved("3(x - 2) = 9", "x = 5")
        assertSolved("2x + 5 = x + 9", "x = 4")
        assertSolved("-2x + 10 = 4", "x = 3")
        assertSolved("2x + 1 = 2x + 1", "Infinite solutions")
        assertSolved("2x + 1 = 2x + 5", "No solution")
    }

    @Test
    fun `error handling and unsupported math safety`() {
        val divZero = MathEngine.solve("10 / 0")
        assertTrue(divZero is MathSolveResult.Failure)

        val malformed = MathEngine.solve("(5 + 3")
        assertTrue(malformed is MathSolveResult.Failure)

        val quadratic = MathEngine.solve("x^2 = 9")
        assertTrue(quadratic is MathSolveResult.Failure)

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

    private fun assertSolved(input: String, expectedAnswer: String) {
        val result = MathEngine.solve(input)
        assertTrue("Expected Success for '$input', got $result", result is MathSolveResult.Success)
        assertEquals(expectedAnswer, (result as MathSolveResult.Success).answer)
    }
}
