package com.example

import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.MathematicalAnswerComparator
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.OcrTextCleaner
import com.example.knowledge.PublicKnowledgeRouter
import com.example.knowledge.QuizErrorType
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.knowledge.VerificationStatus
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccuracyPipelineTest {

    @Before
    fun setUp() {
        HttpClientGateway.resetRequestCounter()
        PublicKnowledgeRouter.clearCache()
        NetworkConnectivityMonitor.testOverrideConnected = true
        HttpClientGateway.testOverrideTransport = emptyOkTransport()
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    private fun emptyOkTransport() = object : HttpTransport {
        override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
            return HttpResponseData(200, """{"query":{"search":[]},"search":[],"results":[],"docs":[]}""")
        }
        override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
            return HttpResponseData(200, "{}")
        }
    }

    @Test
    fun `potential energy and third equation of motion classify as PHYSICS and solve accurately`() {
        val pe = QuizSolverCoordinator.solveManual("What is potential energy?", offlineOnlyMode = false)
        assertTrue(pe is MathSolveResult.Success)
        val peOk = pe as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, peOk.subject)
        assertTrue(peOk.answer.contains("position", ignoreCase = true) || peOk.answer.contains("mgh", ignoreCase = true))

        val eq3 = QuizSolverCoordinator.solveManual("What is the third equation of motion?", offlineOnlyMode = false)
        assertTrue(eq3 is MathSolveResult.Success)
        val eq3Ok = eq3 as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, eq3Ok.subject)
        assertTrue(eq3Ok.answer.contains("v² = u² + 2as"))
    }

    @Test
    fun `photosynthesis gas absorbed returns Carbon dioxide and NOT Nitrogen`() {
        val res = QuizSolverCoordinator.solveManual(
            "Which gas do plants absorb during photosynthesis?",
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.BIOLOGY, res.subject)
        assertTrue(res.answer.contains("Carbon dioxide", ignoreCase = true))
        assertFalse(res.answer.contains("Nitrogen", ignoreCase = true))
    }

    @Test
    fun `speed problem 120 km in 2 hours computes 60 km per h in both offline and online`() {
        val offlineRes = QuizSolverCoordinator.solveManual(
            "A car travels 120 km in 2 hours. Find its average speed.",
            offlineOnlyMode = true
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, offlineRes.subject)
        assertEquals("60 km/h", offlineRes.answer)
        assertEquals(VerificationStatus.LOCAL_DETERMINISTIC, offlineRes.verificationStatus)

        val onlineRes = QuizSolverCoordinator.solveManual(
            "A car travels 120 km in 2 hours. Find its average speed.",
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, onlineRes.subject)
        assertEquals("60 km/h", onlineRes.answer)
    }

    @Test
    fun `grammar noun identification and unit conversions and kinematics work accurately`() {
        val grammarRes = QuizSolverCoordinator.solveManual(
            "Identify the noun in: The cat slept on the mat.",
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.GRAMMAR, grammarRes.subject)
        assertTrue(grammarRes.answer.contains("cat", ignoreCase = true))
        assertTrue(grammarRes.answer.contains("mat", ignoreCase = true))

        val speedConvert = QuizSolverCoordinator.solveManual("72 km/h to m/s", offlineOnlyMode = true) as MathSolveResult.Success
        assertEquals("20 m/s", speedConvert.answer)

        val tempConvert = QuizSolverCoordinator.solveManual("100 C to F", offlineOnlyMode = true) as MathSolveResult.Success
        assertEquals("212°F", tempConvert.answer)

        val kin3 = QuizSolverCoordinator.solveManual(
            "Find final velocity in motion if u = 0, acceleration = 2, displacement = 9",
            offlineOnlyMode = true
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, kin3.subject)
        assertEquals("6 m/s", kin3.answer)
    }

    @Test
    fun `noisy Wikipedia hits like HJ Bunko IPA and math symbols are rejected rather than returned as truth`() {
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return when {
                    url.contains("en.wikipedia.org/w/api.php") -> HttpResponseData(
                        200,
                        """
                        {
                          "query": {
                            "search": [
                              {"title": "HJ Bunko", "snippet": "Light novel imprint"},
                              {"title": "International Phonetic Alphabet", "snippet": "IPA phonetic symbols"},
                              {"title": "List of mathematical symbols", "snippet": "typographical symbols"}
                            ]
                          }
                        }
                        """.trimIndent()
                    )
                    else -> HttpResponseData(200, """{"search":[],"results":[],"docs":[]}""")
                }
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "")
        }

        val res = QuizSolverCoordinator.solveManual(
            "Who composed the obscure midnight sonata in Zephyria archipelago?",
            offlineOnlyMode = false
        )
        assertTrue(res is MathSolveResult.Failure)
        val fail = res as MathSolveResult.Failure
        assertEquals(QuizErrorType.NO_RELIABLE_ANSWER, fail.errorType)
    }

    @Test
    fun `openLibrary literature lookup routes author query cleanly`() {
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return when {
                    url.contains("openlibrary.org/search.json") -> HttpResponseData(
                        200,
                        """
                        {
                          "docs": [
                            {
                              "title": "To Kill a Mockingbird",
                              "author_name": ["Harper Lee"],
                              "first_publish_year": 1960,
                              "key": "/works/OL3140822W"
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> HttpResponseData(200, """{"query":{"search":[]},"search":[],"docs":[]}""")
                }
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "")
        }

        val res = QuizSolverCoordinator.solveManual(
            "Who wrote To Kill a Mockingbird?",
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.LITERATURE, res.subject)
        assertEquals("Harper Lee", res.answer)
        assertTrue(res.sources.any { it.publisher == "Open Library" })
        assertEquals(VerificationStatus.ONLINE_PUBLIC_VERIFIED, res.verificationStatus)
    }

    @Test
    fun `OCR typo cleaner and mathematical comparator preserve meaning and compare equivalents`() {
        val cleaned = OcrTextCleaner.cleanPreservingMeaning("Whlch photosynthesls gas and 12O km with 5 x 12?")
        assertTrue(cleaned.contains("photosynthesis"))
        assertTrue(cleaned.contains("120 km"))
        assertTrue(cleaned.contains("5 × 12"))

        assertEquals(SubjectCategory.PHYSICS, SubjectClassifier.detectSubject("potenial energy"))
        assertTrue(MathematicalAnswerComparator.areEquivalent("x = 5", "5"))
        assertTrue(MathematicalAnswerComparator.areEquivalent("1/2", "0.5"))
        assertTrue(MathematicalAnswerComparator.areEquivalent("60 km/h", "60"))
        assertFalse(MathematicalAnswerComparator.areEquivalent("60", "240"))
    }
}
