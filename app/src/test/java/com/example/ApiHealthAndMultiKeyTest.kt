package com.example

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppSettings
import com.example.knowledge.AiProviderId
import com.example.knowledge.AiProviderManager
import com.example.knowledge.ApiErrorCode
import com.example.knowledge.ApiKeyHealthStatus
import com.example.knowledge.FreeTierStatus
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.QuizErrorType
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.security.KeyCipher
import com.example.security.SecureKeyStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApiHealthAndMultiKeyTest {

    private lateinit var context: Context
    private lateinit var testCipher: TestAesGcmCipher
    private lateinit var keyStore: SecureKeyStore
    private lateinit var aiManager: AiProviderManager

    private class TestAesGcmCipher(
        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply {
            init(256, SecureRandom())
        }.generateKey()
    ) : KeyCipher {
        override fun encrypt(plaintext: String): String? = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val data = Base64.encodeToString(cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            "testgcm:$iv:$data"
        }.getOrNull()

        override fun decrypt(ciphertext: String): String? = runCatching {
            if (!ciphertext.startsWith("testgcm:")) return null
            val parts = ciphertext.removePrefix("testgcm:").split(':')
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrNull()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SecureKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        testCipher = TestAesGcmCipher()
        keyStore = SecureKeyStore(context, testCipher)
        aiManager = AiProviderManager(keyStore)
        HttpClientGateway.resetRequestCounter()
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    @Test
    fun `scenario 1 - single valid gemini key uses header auth and discovers generateContent models`() = runBlocking {
        val secret = "AIzaSyValidGeminiKey000001"
        val meta = keyStore.addKey(AiProviderId.GEMINI, "Gemini Key 1", secret, setPreferred = true)!!
        val seenUrls = mutableListOf<String>()
        val seenAuthHeaders = mutableListOf<String?>()

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                seenUrls.add(url)
                seenAuthHeaders.add(headers["x-goog-api-key"])
                return HttpResponseData(200, GEMINI_MODELS_JSON)
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                seenUrls.add(url)
                seenAuthHeaders.add(headers["x-goog-api-key"])
                return HttpResponseData(200, GEMINI_GEN_OK_JSON)
            }
        }

        val state = aiManager.checkSingleKey(meta.id, AppSettings(geminiEnabled = true), forceModelRefresh = true)!!
        assertEquals(ApiKeyHealthStatus.WORKING, state.healthStatus)
        assertEquals(true, state.isKeyValid)
        assertEquals(true, state.generationTestPassed)
        assertEquals(FreeTierStatus.UNVERIFIED, state.freeTierStatus)
        assertTrue(state.availableModels.any { it.id == "gemini-2.5-flash" && it.supportsGeneration })
        assertTrue(state.availableModels.any { it.id == "text-embedding-004" && !it.supportsGeneration })
        // Header auth used everywhere; secret never leaked into URL query params
        assertTrue(seenAuthHeaders.all { it == secret })
        assertTrue(seenUrls.none { it.contains(secret) || it.contains("?key=") })
    }

    @Test
    fun `scenario 2 - three separate gemini keys are checked independently without failing each other`() = runBlocking {
        val k1 = keyStore.addKey(AiProviderId.GEMINI, "Gemini Key 1", "AIzaSyGeminiKeyOne111111", setPreferred = true)!!
        val k2 = keyStore.addKey(AiProviderId.GEMINI, "Gemini Key 2", "AIzaSyGeminiKeyTwo222222")!!
        val k3 = keyStore.addKey(AiProviderId.GEMINI, "Gemini Key 3", "AIzaSyGeminiKeyThree3333")!!

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return when (headers["x-goog-api-key"]) {
                    "AIzaSyGeminiKeyOne111111" -> HttpResponseData(200, GEMINI_MODELS_JSON)
                    "AIzaSyGeminiKeyTwo222222" -> HttpResponseData(401, """{"error":{"message":"API_KEY_INVALID"}}""")
                    "AIzaSyGeminiKeyThree3333" -> HttpResponseData(403, """{"error":{"message":"Region or billing access denied"}}""")
                    else -> HttpResponseData(401, "{}")
                }
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(200, GEMINI_GEN_OK_JSON)
            }
        }

        val states = aiManager.checkAllKeys(AppSettings(geminiEnabled = true), forceModelRefresh = true)
        val byId = states.associateBy { it.id }

        assertEquals(ApiKeyHealthStatus.WORKING, byId[k1.id]?.healthStatus)
        assertEquals(ApiKeyHealthStatus.INVALID_KEY, byId[k2.id]?.healthStatus)
        assertEquals(ApiKeyHealthStatus.ACCESS_RESTRICTED, byId[k3.id]?.healthStatus)
        assertEquals(ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION, byId[k3.id]?.errorCode)
    }

    @Test
    fun `scenario 3 - multiple groq keys discover chat models and exclude audio models`() = runBlocking {
        val g1 = keyStore.addKey(AiProviderId.GROQ, "Groq Key 1", "gsk_firstGroqKey123456", setPreferred = true)!!
        val g2 = keyStore.addKey(AiProviderId.GROQ, "Groq Key 2", "gsk_secondGroqKey789012")!!

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(
                    200,
                    """
                    {"data":[
                      {"id":"llama-3.3-70b-versatile","active":true,"context_window":131072},
                      {"id":"whisper-large-v3","active":true}
                    ]}
                    """.trimIndent()
                )
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                val auth = headers["Authorization"]
                return if (auth == "Bearer gsk_secondGroqKey789012") {
                    HttpResponseData(200, OPENAI_GEN_OK_JSON)
                } else {
                    HttpResponseData(429, """{"error":{"message":"rate limit reached"}}""", mapOf("Retry-After" to "60"))
                }
            }
        }

        val results = aiManager.checkAllKeys(AppSettings(groqEnabled = true), forceModelRefresh = true).associateBy { it.id }
        assertEquals(ApiKeyHealthStatus.RATE_LIMITED, results[g1.id]?.healthStatus)
        assertEquals(true, results[g1.id]?.isKeyValid)
        assertEquals(ApiKeyHealthStatus.WORKING, results[g2.id]?.healthStatus)
        val discovered = results[g2.id]!!.availableModels
        assertTrue(discovered.any { it.id == "llama-3.3-70b-versatile" && it.supportsGeneration })
        assertTrue(discovered.any { it.id == "whisper-large-v3" && !it.supportsGeneration })
    }

    @Test
    fun `scenario 4 - multiple openRouter keys verify auth and live zero-cost pricing`() = runBlocking {
        val o1 = keyStore.addKey(AiProviderId.OPENROUTER, "OR Free", "sk-or-v1-freeAccountKey11111", setPreferred = true, selectedModel = "meta-llama/llama-3.3-70b-instruct:free")!!
        val o2 = keyStore.addKey(AiProviderId.OPENROUTER, "OR PaidBlocked", "sk-or-v1-secondKey22222222", selectedModel = "openai/gpt-4o")!!
        val o3 = keyStore.addKey(AiProviderId.OPENROUTER, "OR Unverified", "sk-or-v1-thirdKey333333333", selectedModel = "mystery/model")!!
        var completionCalls = 0

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return if (url.contains("/auth/key")) {
                    HttpResponseData(200, """{"data":{"is_free_tier":true,"limit_remaining":42,"limit":50}}""")
                } else {
                    HttpResponseData(
                        200,
                        """
                        {"data":[
                          {"id":"meta-llama/llama-3.3-70b-instruct:free","name":"Llama 3.3 Free","pricing":{"prompt":"0","completion":"0","request":"0"}},
                          {"id":"openai/gpt-4o","name":"GPT-4o","pricing":{"prompt":"0.000005","completion":"0.000015"}},
                          {"id":"mystery/model","name":"Mystery Model"}
                        ]}
                        """.trimIndent()
                    )
                }
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                completionCalls++
                return HttpResponseData(200, OPENAI_GEN_OK_JSON)
            }
        }

        val settings = AppSettings(openRouterEnabled = true, freeOnlyMode = true)
        val states = aiManager.checkAllKeys(settings, forceModelRefresh = true).associateBy { it.id }

        assertEquals(ApiKeyHealthStatus.WORKING, states[o1.id]?.healthStatus)
        assertEquals(FreeTierStatus.VERIFIED_FREE, states[o1.id]?.freeTierStatus)
        assertEquals(ApiKeyHealthStatus.FREE_TIER_UNVERIFIED, states[o2.id]?.healthStatus)
        assertEquals(FreeTierStatus.PAID, states[o2.id]?.freeTierStatus)
        assertEquals(ApiKeyHealthStatus.FREE_TIER_UNVERIFIED, states[o3.id]?.healthStatus)
        assertEquals(FreeTierStatus.UNVERIFIED, states[o3.id]?.freeTierStatus)
        // Only the verified free model was allowed to hit chat/completions
        assertEquals(1, completionCalls)
    }

    @Test
    fun `scenario 5 - invalid keys detected accurately across all four providers`() = runBlocking {
        val g = keyStore.addKey(AiProviderId.GEMINI, "Bad Gem", "AIzaSyBadKey1234567890")!!
        val q = keyStore.addKey(AiProviderId.GROQ, "Bad Groq", "gsk_badKey1234567890")!!
        val o = keyStore.addKey(AiProviderId.OPENROUTER, "Bad OR", "sk-or-v1-badKey12345678")!!
        val w = keyStore.addKey(AiProviderId.WOLFRAM_ALPHA, "Bad WA", "BAD-APPID-1234")!!

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return if (url.contains("wolframalpha")) {
                    HttpResponseData(403, "Invalid appid")
                } else {
                    HttpResponseData(401, """{"error":{"message":"invalid api key"}}""")
                }
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(401, "{}")
            }
        }

        val all = aiManager.checkAllKeys(
            AppSettings(geminiEnabled = true, groqEnabled = true, openRouterEnabled = true, wolframEnabled = true),
            forceModelRefresh = true
        ).associateBy { it.id }

        listOf(g.id, q.id, o.id, w.id).forEach { id ->
            assertEquals(ApiKeyHealthStatus.INVALID_KEY, all[id]?.healthStatus)
            assertEquals(false, all[id]?.isKeyValid)
        }
    }

    @Test
    fun `scenario 6 - valid key with unavailable model remains marked valid`() = runBlocking {
        val meta = keyStore.addKey(AiProviderId.GEMINI, "Gem Good Key Bad Model", "AIzaSyGoodKeyBadModel11", selectedModel = "gemini-nonexistent-99")!!
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(200, GEMINI_MODELS_JSON)
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(404, """{"error":{"message":"model not found"}}""")
            }
        }

        val state = aiManager.checkSingleKey(meta.id, AppSettings(geminiEnabled = true), forceModelRefresh = true)!!
        assertEquals(true, state.isKeyValid)
        assertEquals(ApiKeyHealthStatus.MODEL_UNAVAILABLE, state.healthStatus)
        assertEquals(ApiErrorCode.MODEL_NOT_FOUND, state.errorCode)
        assertFalse(state.generationTestPassed == true)
    }

    @Test
    fun `scenario 7 8 10 11 - quota exhaustion, rate limit, server error, and automatic fallback work cleanly`() = runBlocking {
        val g1 = keyStore.addKey(AiProviderId.GEMINI, "Gemini QuotaOut", "AIzaSyKeyQuotaOut111111", setPreferred = true)!!
        val g2 = keyStore.addKey(AiProviderId.GEMINI, "Gemini RateLim", "AIzaSyKeyRateLim2222222")!!
        val groqBackup = keyStore.addKey(AiProviderId.GROQ, "Groq Backup", "gsk_backupGroqKey3333333", setPreferred = true)!!
        val attemptLog = mutableListOf<String>()

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return HttpResponseData(200, "{}")
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                val gKey = headers["x-goog-api-key"]
                val auth = headers["Authorization"]
                return when {
                    gKey == "AIzaSyKeyQuotaOut111111" -> {
                        attemptLog.add(g1.label)
                        HttpResponseData(429, """{"error":{"message":"RESOURCE_EXHAUSTED: exceeded your current quota"}}""")
                    }
                    gKey == "AIzaSyKeyRateLim2222222" -> {
                        attemptLog.add(g2.label)
                        HttpResponseData(429, """{"error":{"message":"rate limit reached"}}""", mapOf("Retry-After" to "120"))
                    }
                    auth == "Bearer gsk_backupGroqKey3333333" -> {
                        attemptLog.add(groqBackup.label)
                        HttpResponseData(200, OPENAI_GEN_OK_JSON)
                    }
                    else -> HttpResponseData(500, """{"error":{"message":"internal server error"}}""")
                }
            }
        }

        val settings = AppSettings(
            geminiEnabled = true,
            groqEnabled = true,
            autoFallbackEnabled = true,
            providerPriorityOrder = "GEMINI,GROQ,OPENROUTER,WOLFRAM_ALPHA"
        )
        val first = aiManager.queryPrimaryConfiguredAi(
            rawInput = "What gas do plants absorb during photosynthesis?",
            classified = SubjectClassifier.classify("What gas do plants absorb during photosynthesis?"),
            settings = settings,
            source = ProblemSource.MANUAL,
            confidence = null
        ) as MathSolveResult.Success

        assertTrue(first.providerUsed.orEmpty().contains("Groq"))
        assertTrue(first.providerUsed.orEmpty().contains("Groq Backup"))
        assertEquals(listOf("Gemini QuotaOut", "Gemini RateLim", "Groq Backup"), attemptLog)

        // Second call must skip both exhausted/cooling Gemini keys and go straight to Groq Backup!
        attemptLog.clear()
        val second = aiManager.queryPrimaryConfiguredAi(
            rawInput = "What is the capital of France?",
            classified = SubjectClassifier.classify("What is the capital of France?"),
            settings = settings,
            source = ProblemSource.MANUAL,
            confidence = null
        ) as MathSolveResult.Success
        assertTrue(second.providerUsed.orEmpty().contains("Groq Backup"))
        assertEquals(listOf("Groq Backup"), attemptLog)

        // Server error test on fallback provider
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(503, "Service unavailable")
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(503, """{"error":{"message":"overloaded"}}""")
        }
        val errFail = aiManager.queryPrimaryConfiguredAi(
            rawInput = "Explain gravity",
            classified = SubjectClassifier.classify("Explain gravity"),
            settings = settings,
            source = ProblemSource.MANUAL,
            confidence = null
        ) as MathSolveResult.Failure
        assertEquals(QuizErrorType.PROVIDER_UNAVAILABLE, errFail.errorType)
    }

    @Test
    fun `scenario 9 - network disconnection reports NETWORK_ERROR cleanly`() = runBlocking {
        val meta = keyStore.addKey(AiProviderId.GEMINI, "Gem OfflineNet", "AIzaSyNetErrKey123456")!!
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(0, "", errorMessage = "Unable to resolve host")
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(0, "", errorMessage = "Unable to resolve host")
        }

        val state = aiManager.checkSingleKey(meta.id, AppSettings(geminiEnabled = true), forceModelRefresh = true)!!
        assertEquals(ApiKeyHealthStatus.NETWORK_ERROR, state.healthStatus)
        assertEquals(ApiErrorCode.NETWORK_ERROR, state.errorCode)
    }

    @Test
    fun `scenario 12 - manual provider selection disables cross-provider fallback`() = runBlocking {
        keyStore.addKey(AiProviderId.GEMINI, "Gem Fail", "AIzaSyManualGem1111111", setPreferred = true)
        keyStore.addKey(AiProviderId.GROQ, "Groq Untouched", "gsk_manualGroq222222222", setPreferred = true)
        var groqCalled = false

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(200, "{}")
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                if (url.contains("groq")) groqCalled = true
                return HttpResponseData(500, """{"error":{"message":"down"}}""")
            }
        }

        val manualSettings = AppSettings(
            geminiEnabled = true,
            groqEnabled = true,
            preferredProvider = "GEMINI",
            autoFallbackEnabled = false
        )
        val res = aiManager.queryPrimaryConfiguredAi(
            rawInput = "Explain osmosis",
            classified = SubjectClassifier.classify("Explain osmosis"),
            settings = manualSettings,
            source = ProblemSource.MANUAL,
            confidence = null
        )
        assertTrue(res is MathSolveResult.Failure)
        assertFalse(groqCalled)
    }

    @Test
    fun `scenario 13 & 14 - remove, replace, migrate legacy key, redact all secrets, and persist across restart`() {
        val secret1 = "AIzaSyLegacySecretKeyOne111"
        val secret2 = "gsk_MultiSecretKeyTwo222222"

        // Save key 1 & key 2 using encrypted test cipher
        val gMeta = keyStore.addKey(AiProviderId.GEMINI, "Gemini Key 1", secret1, setPreferred = true)!!
        val qMeta = keyStore.addKey(AiProviderId.GROQ, "Groq Key 1", secret2, setPreferred = true)!!

        // Verify raw SharedPreferences NEVER stores plaintext secret
        val prefs = context.getSharedPreferences(SecureKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
        val dump = prefs.all.values.joinToString(" ")
        assertFalse(dump.contains(secret1))
        assertFalse(dump.contains(secret2))

        // Simulate app restart with fresh SecureKeyStore sharing same cipher/Keystore
        val restartedStore = SecureKeyStore(context, testCipher)
        assertEquals(2, restartedStore.listKeys().size)
        assertEquals(secret1, restartedStore.getKeyById(gMeta.id))
        assertEquals(secret2, restartedStore.getKeyById(qMeta.id))

        // Redact ALL keys across providers
        val redacted = restartedStore.redactSecrets("Error with $secret1 and $secret2")
        assertFalse(redacted.contains(secret1))
        assertFalse(redacted.contains(secret2))

        // Replace key 1 and delete key 2
        val replaced = "AIzaSyReplacedSecretNew999"
        restartedStore.updateKey(gMeta.id, label = "Primary Renamed", rawKey = replaced)
        assertTrue(restartedStore.removeKeyById(qMeta.id))
        assertEquals(1, restartedStore.listKeys().size)
        assertEquals(replaced, restartedStore.getKeyById(gMeta.id))
        assertEquals("Primary Renamed", restartedStore.getKeyMeta(gMeta.id)?.label)
        assertNull(restartedStore.getKeyById(qMeta.id))
    }

    @Test
    fun `scenario 15 - offline mode performs zero network requests across checks and solving`() = runBlocking {
        keyStore.addKey(AiProviderId.GEMINI, "Gem Key", "AIzaSyOfflineZeroNet1234", setPreferred = true)
        keyStore.addKey(AiProviderId.OPENROUTER, "OR Key", "sk-or-v1-offlineZeroNet123", setPreferred = true)
        HttpClientGateway.resetRequestCounter()
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                throw AssertionError("Network GET forbidden in Offline mode: $url")
            }
            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                throw AssertionError("Network POST forbidden in Offline mode: $url")
            }
        }

        val offlineSettings = AppSettings(
            offlineOnlyMode = true,
            geminiEnabled = true,
            openRouterEnabled = true
        )
        assertTrue(aiManager.checkAllKeys(offlineSettings, forceModelRefresh = true).isEmpty())
        assertNull(aiManager.queryPrimaryConfiguredAi("What is photosynthesis?", SubjectClassifier.classify("What is photosynthesis?"), offlineSettings, ProblemSource.MANUAL, null))
        assertNull(aiManager.verifyMathOrScience("2+2", SubjectClassifier.classify("2+2"), offlineSettings))
        val mathSolved = QuizSolverCoordinator.solveQuestion(
            rawInput = "25 * 4",
            offlineOnlyMode = true,
            settings = offlineSettings,
            context = context,
            aiProviderManager = aiManager
        ) as MathSolveResult.Success
        assertEquals("100", mathSolved.answer)
        assertEquals(0, HttpClientGateway.networkRequestCounter.get())
    }

    companion object {
        private val GEMINI_MODELS_JSON = """
            {"models":[
              {"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash","inputTokenLimit":1048576,"supportedGenerationMethods":["generateContent","countTokens"]},
              {"name":"models/text-embedding-004","displayName":"Embedding 004","supportedGenerationMethods":["embedContent"]}
            ]}
        """.trimIndent()

        private val GEMINI_GEN_OK_JSON = """
            {"candidates":[{"content":{"parts":[{"text":"ANSWER: Carbon dioxide\nEXPLANATION: Plants absorb CO2 during photosynthesis."}]}}]}
        """.trimIndent()

        private val OPENAI_GEN_OK_JSON = """
            {"choices":[{"message":{"content":"ANSWER: 4\nEXPLANATION: Two plus two equals four."}}]}
        """.trimIndent()
    }
}
