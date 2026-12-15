package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppSettings
import com.example.data.HistoryRepository
import com.example.knowledge.AiProviderId
import com.example.knowledge.AiProviderManager
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.ProviderHealthStatus
import com.example.knowledge.PublicKnowledgeRouter
import com.example.knowledge.QuestionFingerprint
import com.example.knowledge.QuestionLifecycleState
import com.example.knowledge.QuizErrorType
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SolveDeduplicator
import com.example.knowledge.SubjectClassifier
import com.example.knowledge.VerificationStatus
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import com.example.security.SecureKeyStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeduplicationAndQuotaTest {

    private lateinit var context: Context
    private lateinit var historyRepo: HistoryRepository
    private lateinit var keyStore: SecureKeyStore
    private lateinit var aiManager: AiProviderManager

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        historyRepo = HistoryRepository(context)
        historyRepo.clearQuestionCache()
        keyStore = SecureKeyStore(context)
        AiProviderId.entries.forEach { keyStore.removeKey(it) }
        aiManager = AiProviderManager(keyStore)
        HttpClientGateway.resetRequestCounter()
        PublicKnowledgeRouter.clearCache()
        SolveDeduplicator.clearActiveForTest()
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    @Test
    fun `canonical fingerprint deduplicates minor jitter and concurrent single-flight collapses calls`() = runBlocking {
        val fp1 = QuestionFingerprint.computeRaw("What is   potential energy ?")
        val fp2 = QuestionFingerprint.computeRaw("what is potential energy!")
        val fp3 = QuestionFingerprint.computeRaw("What is kinetic energy?")
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fp3)

        val execCount = AtomicInteger(0)
        val results = (1..5).map {
            async {
                SolveDeduplicator.runSingleFlight(fp1, "ONLINE") {
                    Thread.sleep(40)
                    execCount.incrementAndGet()
                    QuizSolverCoordinator.solveManual("5 * 12", offlineOnlyMode = true)
                }
            }
        }.awaitAll()

        assertEquals(1, execCount.get())
        assertTrue(results.all { it is MathSolveResult.Success && it.answer == "60" })
    }

    @Test
    fun `persistent question cache prevents repeat network requests and never auto-retries failed screens unless forceFresh`() = runBlocking {
        val callCount = AtomicInteger(0)
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                callCount.incrementAndGet()
                return HttpResponseData(200, """{"query":{"search":[]},"search":[],"results":[],"docs":[]}""")
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                callCount.incrementAndGet()
                return HttpResponseData(404, "{}")
            }
        }

        val first = QuizSolverCoordinator.solveQuestion(
            rawInput = "Which gas do plants absorb during photosynthesis?",
            offlineOnlyMode = false,
            historyRepository = historyRepo,
            context = context
        ) as MathSolveResult.Success
        val callsAfterFirst = callCount.get()
        assertFalse(first.fromCache)
        assertTrue(historyRepo.observeCacheCount().first() >= 1)

        // Second identical call reuses persistent cache -> ZERO new network calls!
        val second = QuizSolverCoordinator.solveQuestion(
            rawInput = "Which gas do plants absorb during photosynthesis?",
            offlineOnlyMode = false,
            historyRepository = historyRepo,
            context = context
        ) as MathSolveResult.Success
        assertTrue(second.fromCache)
        assertEquals(callsAfterFirst, callCount.get())

        // Failed screen should cache FAILED and NOT hit network again on repeat scan
        val unknownQ = "Who won the 1919 hidden valley tournament?"
        val fail1 = QuizSolverCoordinator.solveQuestion(
            rawInput = unknownQ,
            offlineOnlyMode = false,
            historyRepository = historyRepo,
            context = context
        )
        assertTrue(fail1 is MathSolveResult.Failure)
        val callsAfterFail1 = callCount.get()

        val fail2 = QuizSolverCoordinator.solveQuestion(
            rawInput = unknownQ,
            offlineOnlyMode = false,
            historyRepository = historyRepo,
            context = context
        )
        assertTrue(fail2 is MathSolveResult.Failure)
        assertEquals(callsAfterFail1, callCount.get())

        // forceFresh invalidates FAILED cache and re-evaluates
        QuizSolverCoordinator.solveQuestion(
            rawInput = unknownQ,
            offlineOnlyMode = false,
            historyRepository = historyRepo,
            context = context,
            forceFresh = true
        )
        assertTrue(callCount.get() > callsAfterFail1)

        historyRepo.clearQuestionCache()
        assertEquals(0, historyRepo.observeCacheCount().first())
    }

    @Test
    fun `online disconnected returns NO_INTERNET with zero network calls and online math caps verification at 1 call`() = runBlocking {
        NetworkConnectivityMonitor.testOverrideConnected = false
        val disconnected = QuizSolverCoordinator.solveQuestion(
            rawInput = "What is potential energy?",
            offlineOnlyMode = false,
            context = context
        ) as MathSolveResult.Failure
        assertEquals(QuizErrorType.NO_INTERNET, disconnected.errorType)
        assertEquals(0, HttpClientGateway.networkRequestCounter.get())

        // Connected Online Math with Wolfram enabled returning a WRONG answer:
        // must make at most 1 online verification call, flag DISAGREEMENT_UNCERTAIN, and preserve local exact math answer!
        NetworkConnectivityMonitor.testOverrideConnected = true
        HttpClientGateway.resetRequestCounter()
        keyStore.saveKey(AiProviderId.WOLFRAM_ALPHA, "DEMO-APPID-123456")
        val settings = AppSettings(offlineOnlyMode = false, wolframEnabled = true)

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(200, "999")
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(404, "")
            }
        }

        val mathChecked = QuizSolverCoordinator.solveQuestion(
            rawInput = "5 * 12",
            offlineOnlyMode = false,
            settings = settings,
            context = context,
            aiProviderManager = aiManager
        ) as MathSolveResult.Success
        assertEquals(1, HttpClientGateway.networkRequestCounter.get())
        assertEquals("60", mathChecked.answer)
        assertTrue(mathChecked.isUncertain)
        assertEquals(VerificationStatus.DISAGREEMENT_UNCERTAIN, mathChecked.verificationStatus)
    }

    @Test
    fun `openRouter blocks paid models before completion call and handles 429 rate limit cooldown cleanly`() = runBlocking {
        keyStore.saveKey(AiProviderId.OPENROUTER, "sk-or-v1-testsecretkey999")
        var completionCalled = false
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(
                    200,
                    """
                    {
                      "data": [
                        {
                          "id": "meta-llama/llama-3.3-70b-instruct:free",
                          "name": "Llama 3.3 70B Free",
                          "pricing": {"prompt": "0", "completion": "0", "request": "0"}
                        },
                        {
                          "id": "openai/gpt-4o",
                          "name": "GPT-4o Paid",
                          "pricing": {"prompt": "0.000005", "completion": "0.000015"}
                        }
                      ]
                    }
                    """.trimIndent()
                )
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                completionCalled = true
                return HttpResponseData(
                    429,
                    """{"error":{"message":"rate limit reached"}}""",
                    mapOf("Retry-After" to "120")
                )
            }
        }

        // Paid model MUST be blocked BEFORE hitting chat/completions!
        val paidSettings = AppSettings(
            offlineOnlyMode = false,
            openRouterEnabled = true,
            openRouterModel = "openai/gpt-4o",
            providerPriorityOrder = "OPENROUTER"
        )
        val blocked = aiManager.queryPrimaryConfiguredAi(
            rawInput = "Explain photosynthesis briefly",
            classified = SubjectClassifier.classify("Explain photosynthesis briefly"),
            settings = paidSettings,
            source = com.example.math.ProblemSource.MANUAL,
            confidence = null
        ) as MathSolveResult.Failure
        assertFalse(completionCalled)
        assertEquals(QuizErrorType.PAID_MODEL_BLOCKED, blocked.errorType)

        // Switching to verified :free model proceeds -> receives 429 -> enters cooldown without retry loop
        aiManager.clearHealth(AiProviderId.OPENROUTER)
        val freeSettings = paidSettings.copy(openRouterModel = "meta-llama/llama-3.3-70b-instruct:free")
        val limited = aiManager.queryPrimaryConfiguredAi(
            rawInput = "Explain photosynthesis briefly",
            classified = SubjectClassifier.classify("Explain photosynthesis briefly"),
            settings = freeSettings,
            source = com.example.math.ProblemSource.MANUAL,
            confidence = null
        ) as MathSolveResult.Failure
        assertTrue(completionCalled)
        assertEquals(QuizErrorType.RATE_LIMIT_EXCEEDED, limited.errorType)
        assertNull(aiManager.getNextEligibleAiProvider(freeSettings))
        aiManager.refreshStates(freeSettings)
        val state = aiManager.providerStates.value.first { it.id == AiProviderId.OPENROUTER }
        assertEquals(ProviderHealthStatus.RATE_LIMITED, state.health)
        assertNotNull(state.cooldownUntilMillis)
    }

    @Test
    fun `secureKeyStore masks secrets in UI and redacts them from logs and errors`() {
        val rawSecret = "AIzaSyD9876543210SecretKeyValue"
        keyStore.saveKey(AiProviderId.GEMINI, rawSecret)
        val masked = keyStore.getMaskedKey(AiProviderId.GEMINI)
        assertTrue(masked.startsWith("AIza"))
        assertTrue(masked.endsWith("alue"))
        assertFalse(masked.contains("9876543210Secret"))

        val redacted = keyStore.redactSecrets("Request failed with key=$rawSecret at host")
        assertFalse(redacted.contains(rawSecret))
        assertTrue(redacted.contains("REDACTED"))
    }
}
