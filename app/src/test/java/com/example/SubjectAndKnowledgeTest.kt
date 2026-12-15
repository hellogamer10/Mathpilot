package com.example

import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.OnlineKnowledgeClient
import com.example.knowledge.PublicKnowledgeRouter
import com.example.knowledge.QuizErrorType
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SubjectCategory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SubjectAndKnowledgeTest {

    @Before
    fun setUp() {
        HttpClientGateway.resetRequestCounter()
        PublicKnowledgeRouter.clearCache()
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    @Test
    fun `subject and question type classifier detects subjects MCQs and diagram prompts`() {
        val bioMcq = SubjectClassifier.classify(
            """
            Which organelle is the powerhouse of the cell?
            A) Nucleus
            B) Mitochondria
            C) Ribosome
            D) Golgi body
            """.trimIndent()
        )
        assertEquals(SubjectCategory.BIOLOGY, bioMcq.subject)
        assertEquals(QuestionType.MCQ, bioMcq.questionType)
        assertEquals(4, bioMcq.options.size)

        val diagramQ = SubjectClassifier.classify("Find the angle x in the given diagram below.")
        assertEquals(QuestionType.VISUAL_DIAGRAM, diagramQ.questionType)
        assertTrue(diagramQ.requiresVisualDiagram)

        val grammarBlank = SubjectClassifier.classify(
            "He waited ___ hour before the train arrived.\nA) a\nB) an\nC) the"
        )
        assertEquals(SubjectCategory.GRAMMAR, grammarBlank.subject)
        assertEquals(QuestionType.FILL_IN_BLANKS, grammarBlank.questionType)
    }

    @Test
    fun `offline mode solves quantitative physics chemistry CS cleanly with 0 network calls and blocks conceptual non-math`() {
        val chem = QuizSolverCoordinator.solveManual("molar mass of Ca(OH)2", offlineOnlyMode = true)
        assertTrue(chem is MathSolveResult.Success)
        assertEquals(SubjectCategory.CHEMISTRY, (chem as MathSolveResult.Success).subject)
        assertTrue(chem.answer.contains("74.092"))

        val physics = QuizSolverCoordinator.solveManual(
            "Calculate voltage if current = 2 and resistance = 6",
            offlineOnlyMode = true
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.PHYSICS, physics.subject)
        assertEquals("12 V", physics.answer)

        val cs = QuizSolverCoordinator.solveManual("convert 42 to binary", offlineOnlyMode = true) as MathSolveResult.Success
        assertEquals(SubjectCategory.COMPUTER_SCIENCE, cs.subject)
        assertEquals("101010", cs.answer)

        // Strict Part 3: Conceptual Biology & Grammar MUST return OFFLINE_SUBJECT_REQUIRES_ONLINE in Offline mode
        val bioOffline = QuizSolverCoordinator.solveManual(
            """
            Which organelle is the powerhouse of the cell?
            A) Nucleus
            B) Mitochondria
            C) Ribosome
            """.trimIndent(),
            offlineOnlyMode = true
        )
        assertTrue(bioOffline is MathSolveResult.Failure)
        val bioFail = bioOffline as MathSolveResult.Failure
        assertEquals(QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE, bioFail.errorType)
        assertEquals("This subject requires Online mode.", bioFail.reason)

        val grammarOffline = QuizSolverCoordinator.solveManual(
            "She is ___ honest leader.\nA) a\nB) an\nC) the",
            offlineOnlyMode = true
        ) as MathSolveResult.Failure
        assertEquals(QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE, grammarOffline.errorType)

        assertEquals(0, HttpClientGateway.networkRequestCounter.get())
    }

    @Test
    fun `online mode solves biology MCQ and grammar via verified pipeline`() {
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(200, """{"query":{"search":[]},"search":[]}""")
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(404, "{}")
            }
        }

        val bioMcq = QuizSolverCoordinator.solveManual(
            """
            Which organelle is the powerhouse of the cell?
            A) Nucleus
            B) Mitochondria
            C) Ribosome
            """.trimIndent(),
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.BIOLOGY, bioMcq.subject)
        assertEquals("B) Mitochondria", bioMcq.answer)
        assertTrue(!bioMcq.explanation.isNullOrBlank())

        val grammar = QuizSolverCoordinator.solveManual(
            "She is ___ honest leader.\nA) a\nB) an\nC) the",
            offlineOnlyMode = false
        ) as MathSolveResult.Success
        assertEquals(SubjectCategory.GRAMMAR, grammar.subject)
        assertEquals("B) an", grammar.answer)
    }

    @Test
    fun `unlabeled diagram question and offline-only mode never hallucinate or call network`() {
        val diagramRes = QuizSolverCoordinator.solveManual(
            "Find the shaded area in the given figure.",
            offlineOnlyMode = true
        )
        assertTrue(diagramRes is MathSolveResult.Failure)
        assertEquals(QuizErrorType.VISUAL_DIAGRAM_UNREADABLE, (diagramRes as MathSolveResult.Failure).errorType)
        assertTrue(diagramRes.needsManualReview)

        val classified = SubjectClassifier.classify("Who won the obscure 1923 local curling trophy?")
        val onlineBlocked = OnlineKnowledgeClient.lookupQuestion(
            rawInput = "Who won the obscure 1923 local curling trophy?",
            classified = classified,
            source = ProblemSource.MANUAL,
            confidence = null,
            offlineOnlyMode = true
        )
        assertNull(onlineBlocked)
        assertEquals(0, HttpClientGateway.networkRequestCounter.get())
    }
}
