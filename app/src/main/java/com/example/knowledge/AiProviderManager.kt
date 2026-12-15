package com.example.knowledge

import com.example.data.AppSettings
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SourceReference
import com.example.math.SubjectCategory
import com.example.security.SecureKeyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates optional, user-supplied AI & Wolfram|Alpha providers in Online Mode:
 * - Zero embedded/developer keys. Uses [SecureKeyStore] only.
 * - Strict zero-cost enforcement: OpenRouter models are checked against live
 *   `https://openrouter.ai/api/v1/models` (`pricing.prompt == 0 && pricing.completion == 0`),
 *   blocking any paid or unverified model (`QuizErrorType.PAID_MODEL_BLOCKED`).
 * - Tracks rate limits (`Retry-After`, `x-ratelimit-*`), cooldown windows, health status,
 *   and last-checked timestamps without auto-retry loops or paid fallbacks.
 */
class AiProviderManager(private val keyStore: SecureKeyStore) {

    private data class RuntimeHealth(
        val health: ProviderHealthStatus,
        val statusMessage: String? = null,
        val quotaSummary: String? = null,
        val cooldownUntilMillis: Long? = null,
        val lastCheckedAtMillis: Long? = null
    )

    private val healthMap = ConcurrentHashMap<AiProviderId, RuntimeHealth>()

    @Volatile
    private var openRouterFreeCatalog: List<FreeModelOption> = FreeProviderCatalog.openRouterDefaultFreeModels

    @Volatile
    private var openRouterCatalogFetchedAt: Long = 0L

    @Volatile
    private var openRouterCatalogVerifiedLive: Boolean = false

    private val _providerStates = MutableStateFlow<List<ProviderUiState>>(emptyList())
    val providerStates: StateFlow<List<ProviderUiState>> = _providerStates.asStateFlow()

    fun refreshStates(settings: AppSettings) {
        val now = System.currentTimeMillis()
        val orderedIds = parsePriorityOrder(settings.providerPriorityOrder)
        _providerStates.value = orderedIds.map { id ->
            val enabled = isEnabled(id, settings)
            val hasKey = keyStore.hasKey(id)
            val masked = if (hasKey) keyStore.getMaskedKey(id) else ""
            val selectedModel = selectedModelFor(id, settings)
            val rt = healthMap[id]
            val cooldownActive = rt?.cooldownUntilMillis != null && rt.cooldownUntilMillis > now
            val health = when {
                !hasKey -> ProviderHealthStatus.UNCONFIGURED
                rt != null && (cooldownActive || rt.health != ProviderHealthStatus.RATE_LIMITED) -> rt.health
                else -> ProviderHealthStatus.READY
            }
            val models = if (id == AiProviderId.OPENROUTER) {
                openRouterFreeCatalog
            } else {
                FreeProviderCatalog.defaultModelsFor(id)
            }
            ProviderUiState(
                id = id,
                enabled = enabled,
                hasKey = hasKey,
                maskedKey = masked,
                selectedModel = selectedModel,
                health = health,
                statusMessage = rt?.statusMessage,
                quotaSummary = rt?.quotaSummary,
                cooldownUntilMillis = if (cooldownActive) rt?.cooldownUntilMillis else null,
                lastCheckedAtMillis = rt?.lastCheckedAtMillis,
                availableModels = models
            )
        }
    }

    fun hasHealthyAiOrWolfram(settings: AppSettings, forMathVerification: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (forMathVerification && settings.wolframEnabled && keyStore.hasKey(AiProviderId.WOLFRAM_ALPHA)) {
            val rt = healthMap[AiProviderId.WOLFRAM_ALPHA]
            if (rt?.cooldownUntilMillis == null || rt.cooldownUntilMillis <= now) {
                if (rt?.health != ProviderHealthStatus.INVALID_KEY) return true
            }
        }
        return getNextEligibleAiProvider(settings) != null
    }

    fun getNextEligibleAiProvider(settings: AppSettings): AiProviderId? {
        val now = System.currentTimeMillis()
        val ordered = parsePriorityOrder(settings.providerPriorityOrder)
            .filter { it != AiProviderId.WOLFRAM_ALPHA }
        for (id in ordered) {
            if (!isEnabled(id, settings)) continue
            if (!keyStore.hasKey(id)) continue
            val rt = healthMap[id]
            if (rt?.health == ProviderHealthStatus.INVALID_KEY) continue
            if (rt?.health == ProviderHealthStatus.PAID_MODEL_BLOCKED) continue
            if (rt?.cooldownUntilMillis != null && rt.cooldownUntilMillis > now) continue
            return id
        }
        return null
    }

    fun clearHealth(provider: AiProviderId) {
        healthMap.remove(provider)
    }

    /**
     * Online Math Verification: executes at most ONE request against Wolfram|Alpha (if enabled & keyed)
     * OR the top-priority healthy AI provider (if enabled & keyed).
     */
    internal fun verifyMathOrScience(
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings
    ): MathSolveResult? {
        val now = System.currentTimeMillis()
        if (settings.wolframEnabled && keyStore.hasKey(AiProviderId.WOLFRAM_ALPHA)) {
            val rt = healthMap[AiProviderId.WOLFRAM_ALPHA]
            val canUseWolfram = (rt?.cooldownUntilMillis == null || rt.cooldownUntilMillis <= now) &&
                rt?.health != ProviderHealthStatus.INVALID_KEY
            if (canUseWolfram) {
                return queryWolframShortAnswer(question, classified, settings)
            }
        }
        val aiProvider = getNextEligibleAiProvider(settings) ?: return null
        return queryAiProvider(
            provider = aiProvider,
            question = question,
            classified = classified,
            settings = settings,
            source = ProblemSource.MANUAL,
            confidence = null,
            mathVerificationOnly = true
        )
    }

    /**
     * Queries at most ONE configured & healthy AI provider for non-math / general questions.
     * Enforces free-model verification before making any completion call.
     */
    internal fun queryPrimaryConfiguredAi(
        rawInput: String,
        classified: ClassifiedQuestion,
        settings: AppSettings,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val provider = getNextEligibleAiProvider(settings) ?: return null
        return queryAiProvider(
            provider = provider,
            question = classified.cleanedQuestion,
            classified = classified,
            settings = settings,
            source = source,
            confidence = confidence,
            mathVerificationOnly = false,
            rawOverride = rawInput
        )
    }

    fun testConnection(provider: AiProviderId, settings: AppSettings): ProviderUiState {
        val key = keyStore.getKey(provider)
        if (key.isNullOrBlank()) {
            updateHealth(provider, ProviderHealthStatus.UNCONFIGURED, "Enter and save an API key first.")
            refreshStates(settings)
            return _providerStates.value.first { it.id == provider }
        }
        val dummyClassified = SubjectClassifier.classify("What is 2 + 2?", SubjectCategory.MATHEMATICS)
        val res = when (provider) {
            AiProviderId.WOLFRAM_ALPHA -> queryWolframShortAnswer("2+2", dummyClassified, settings)
            AiProviderId.GEMINI, AiProviderId.GROQ, AiProviderId.OPENROUTER -> {
                if (provider == AiProviderId.OPENROUTER) {
                    refreshOpenRouterFreeCatalog(forceRefresh = true)
                }
                queryAiProvider(
                    provider = provider,
                    question = "Reply with only 4: What is 2+2?",
                    classified = dummyClassified,
                    settings = settings,
                    source = ProblemSource.MANUAL,
                    confidence = null,
                    mathVerificationOnly = true
                )
            }
        }
        if (res is MathSolveResult.Failure) {
            // Ensure health reflects failure cleanly
            val cur = healthMap[provider]
            if (cur == null || cur.health == ProviderHealthStatus.READY || cur.health == ProviderHealthStatus.HEALTHY) {
                updateHealth(provider, mapErrorTypeToHealth(res.errorType), res.reason)
            }
        }
        refreshStates(settings)
        return _providerStates.value.first { it.id == provider }
    }

    fun refreshOpenRouterFreeCatalog(forceRefresh: Boolean = false): List<FreeModelOption> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && openRouterCatalogVerifiedLive && (now - openRouterCatalogFetchedAt) < 10 * 60_000L) {
            return openRouterFreeCatalog
        }
        return try {
            val resp = HttpClientGateway.get("https://openrouter.ai/api/v1/models")
            if (resp.statusCode !in 200..299) return openRouterFreeCatalog
            val data = JSONObject(resp.body).optJSONArray("data") ?: return openRouterFreeCatalog
            val verifiedFree = mutableListOf<FreeModelOption>()
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").ifBlank { id }
                val pricing = obj.optJSONObject("pricing") ?: continue
                val promptCost = pricing.optString("prompt").toDoubleOrNull() ?: continue
                val completionCost = pricing.optString("completion").toDoubleOrNull() ?: continue
                val requestCost = pricing.optString("request", "0").toDoubleOrNull() ?: 0.0
                // Strictly $0 prompt AND $0 completion AND $0 request
                if (promptCost == 0.0 && completionCost == 0.0 && requestCost == 0.0 && id.isNotBlank()) {
                    verifiedFree.add(
                        FreeModelOption(
                            id = id,
                            displayName = "$name (:free verified)",
                            isVerifiedFree = true,
                            note = "Verified $0 prompt & $0 completion"
                        )
                    )
                }
            }
            openRouterFreeCatalog = verifiedFree.take(25)
            openRouterCatalogFetchedAt = now
            openRouterCatalogVerifiedLive = true
            openRouterFreeCatalog
        } catch (_: Exception) {
            openRouterFreeCatalog
        }
    }

    internal fun verifyModelIsZeroCost(provider: AiProviderId, modelId: String): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return false
        return when (provider) {
            AiProviderId.WOLFRAM_ALPHA -> true
            AiProviderId.GEMINI -> FreeProviderCatalog.geminiFreeModels.any { it.id == trimmed && it.isVerifiedFree }
            AiProviderId.GROQ -> FreeProviderCatalog.groqFreeModels.any { it.id == trimmed && it.isVerifiedFree }
            AiProviderId.OPENROUTER -> {
                if (!trimmed.endsWith(":free", ignoreCase = true) && !openRouterCatalogVerifiedLive) {
                    // Fetch live OpenRouter catalog to check pricing before allowing non-:free or verifying :free
                    refreshOpenRouterFreeCatalog(forceRefresh = true)
                } else if (!openRouterCatalogVerifiedLive) {
                    refreshOpenRouterFreeCatalog(forceRefresh = false)
                }
                if (openRouterCatalogVerifiedLive) {
                    openRouterFreeCatalog.any { it.id == trimmed && it.isVerifiedFree }
                } else {
                    // Fail closed unless it is in the verified default :free list AND explicitly ends with :free
                    trimmed.endsWith(":free") &&
                        FreeProviderCatalog.openRouterDefaultFreeModels.any { it.id == trimmed }
                }
            }
        }
    }

    private fun queryWolframShortAnswer(
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings
    ): MathSolveResult {
        val key = keyStore.getKey(AiProviderId.WOLFRAM_ALPHA)
            ?: return providerFailure(question, classified, QuizErrorType.MISSING_API_KEY, "Wolfram|Alpha AppID is not configured.")
        val encodedQ = URLEncoder.encode(question, "UTF-8")
        val encodedApp = URLEncoder.encode(key, "UTF-8")
        val url = "https://api.wolframalpha.com/v1/result?appid=$encodedApp&i=$encodedQ"
        val resp = HttpClientGateway.get(url)
        return when (resp.statusCode) {
            in 200..299 -> {
                val ans = resp.body.trim()
                if (ans.isBlank()) {
                    providerFailure(question, classified, QuizErrorType.NO_RELIABLE_ANSWER, "Wolfram|Alpha returned an empty response.")
                } else {
                    updateHealth(AiProviderId.WOLFRAM_ALPHA, ProviderHealthStatus.HEALTHY, "Verified response received", extractQuotaSummary(resp.headers))
                    MathSolveResult.Success(
                        rawInput = question,
                        interpretedExpression = question,
                        answer = ans,
                        steps = listOf("Verified via Wolfram|Alpha Short Answers API"),
                        subject = classified.subject,
                        questionType = classified.questionType,
                        explanation = "Wolfram|Alpha computation: $ans",
                        sources = listOf(SourceReference("Wolfram|Alpha Computation", "https://www.wolframalpha.com/", "Wolfram|Alpha")),
                        isOnlineResult = true,
                        verificationStatus = VerificationStatus.ONLINE_AI_ASSISTED,
                        providerUsed = AiProviderId.WOLFRAM_ALPHA.displayName
                    )
                }
            }
            401, 403 -> {
                updateHealth(AiProviderId.WOLFRAM_ALPHA, ProviderHealthStatus.INVALID_KEY, "Invalid Wolfram|Alpha AppID (HTTP ${resp.statusCode})")
                providerFailure(question, classified, QuizErrorType.INVALID_API_KEY, "Wolfram|Alpha AppID was rejected (HTTP ${resp.statusCode}).")
            }
            429 -> handleRateLimitResponse(AiProviderId.WOLFRAM_ALPHA, question, classified, resp)
            501 -> providerFailure(question, classified, QuizErrorType.NO_RELIABLE_ANSWER, "Wolfram|Alpha could not interpret this query.")
            else -> handleOtherHttpFailure(AiProviderId.WOLFRAM_ALPHA, question, classified, resp)
        }
    }

    private fun queryAiProvider(
        provider: AiProviderId,
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings,
        source: ProblemSource,
        confidence: Float?,
        mathVerificationOnly: Boolean,
        rawOverride: String = question
    ): MathSolveResult {
        val apiKey = keyStore.getKey(provider)
            ?: return providerFailure(rawOverride, classified, QuizErrorType.MISSING_API_KEY, "${provider.displayName} API key is missing.")

        val model = selectedModelFor(provider, settings)
        // Strictly block paid / unverified models BEFORE any paid usage happens
        if (!verifyModelIsZeroCost(provider, model)) {
            val msg = "Blocked paid or unverified model \"$model\" on ${provider.displayName} to protect you from charges."
            updateHealth(provider, ProviderHealthStatus.PAID_MODEL_BLOCKED, msg)
            return providerFailure(rawOverride, classified, QuizErrorType.PAID_MODEL_BLOCKED, msg)
        }

        val prompt = buildStrictEducationalPrompt(question, classified, mathVerificationOnly)

        val resp = when (provider) {
            AiProviderId.GEMINI -> {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(model, "UTF-8")}:generateContent?key=${URLEncoder.encode(apiKey, "UTF-8")}"
                val payload = JSONObject().apply {
                    put("contents", JSONArray().put(
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    ))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.1)
                        put("maxOutputTokens", 280)
                    })
                }.toString()
                HttpClientGateway.postJson(url, payload)
            }
            AiProviderId.GROQ -> {
                val payload = buildOpenAiStylePayload(model, prompt)
                HttpClientGateway.postJson(
                    url = "https://api.groq.com/openai/v1/chat/completions",
                    jsonBody = payload,
                    headers = mapOf("Authorization" to "Bearer $apiKey")
                )
            }
            AiProviderId.OPENROUTER -> {
                val payload = buildOpenAiStylePayload(model, prompt)
                HttpClientGateway.postJson(
                    url = "https://openrouter.ai/api/v1/chat/completions",
                    jsonBody = payload,
                    headers = mapOf(
                        "Authorization" to "Bearer $apiKey",
                        "HTTP-Referer" to "https://quizpilot.app",
                        "X-Title" to "QuizPilot Android"
                    )
                )
            }
            AiProviderId.WOLFRAM_ALPHA -> return queryWolframShortAnswer(question, classified, settings)
        }

        return when (resp.statusCode) {
            in 200..299 -> {
                val parsedText = extractProviderAnswerText(provider, resp.body)
                val quotaInfo = extractQuotaSummary(resp.headers)
                if (parsedText.isNullOrBlank()) {
                    providerFailure(rawOverride, classified, QuizErrorType.NO_RELIABLE_ANSWER, "${provider.displayName} returned an empty response.")
                } else {
                    updateHealth(provider, ProviderHealthStatus.HEALTHY, "Model $model OK", quotaInfo)
                    parseStructuredAiReply(
                        rawInput = rawOverride,
                        classified = classified,
                        rawReply = parsedText,
                        providerName = "${provider.displayName} ($model)",
                        source = source,
                        confidence = confidence
                    )
                }
            }
            401, 403 -> {
                updateHealth(provider, ProviderHealthStatus.INVALID_KEY, "Invalid API key (HTTP ${resp.statusCode})")
                providerFailure(rawOverride, classified, QuizErrorType.INVALID_API_KEY, "${provider.displayName} rejected your API key (HTTP ${resp.statusCode}).")
            }
            429 -> handleRateLimitResponse(provider, rawOverride, classified, resp)
            else -> handleOtherHttpFailure(provider, rawOverride, classified, resp)
        }
    }

    private fun handleRateLimitResponse(
        provider: AiProviderId,
        rawInput: String,
        classified: ClassifiedQuestion,
        resp: HttpResponseData
    ): MathSolveResult.Failure {
        val retryAfterSec = resp.header("Retry-After")?.toLongOrNull()
        val bodyLower = resp.body.lowercase()
        val isQuota = bodyLower.contains("quota") || bodyLower.contains("resource_exhausted") ||
            bodyLower.contains("daily limit") || bodyLower.contains("insufficient") ||
            (!bodyLower.contains("rate limit") && bodyLower.contains("daily"))
        val cooldownMs = (retryAfterSec?.coerceIn(30L, 3600L) ?: if (isQuota) 600L else 60L) * 1000L
        val health = if (isQuota) ProviderHealthStatus.QUOTA_EXHAUSTED else ProviderHealthStatus.RATE_LIMITED
        val errType = if (isQuota) QuizErrorType.FREE_QUOTA_EXHAUSTED else QuizErrorType.RATE_LIMIT_EXCEEDED
        val quotaMsg = extractQuotaSummary(resp.headers)
        val safeMsg = keyStore.redactSecrets(
            if (retryAfterSec != null) "Rate limit reached; retry after ${retryAfterSec}s."
            else "Free-tier rate limit or quota reached on ${provider.displayName}."
        )
        updateHealth(provider, health, safeMsg, quotaMsg, cooldownUntil = System.currentTimeMillis() + cooldownMs)
        return providerFailure(rawInput, classified, errType, safeMsg)
    }

    private fun handleOtherHttpFailure(
        provider: AiProviderId,
        rawInput: String,
        classified: ClassifiedQuestion,
        resp: HttpResponseData
    ): MathSolveResult.Failure {
        val bodyLower = resp.body.lowercase()
        return when {
            resp.statusCode == 404 || (resp.statusCode == 400 && (bodyLower.contains("model") || bodyLower.contains("not found"))) -> {
                updateHealth(provider, ProviderHealthStatus.MODEL_UNAVAILABLE, "Selected free model unavailable (HTTP ${resp.statusCode})")
                providerFailure(rawInput, classified, QuizErrorType.MODEL_UNAVAILABLE, "Selected free model on ${provider.displayName} is unavailable.")
            }
            resp.statusCode == 402 || bodyLower.contains("insufficient credits") || bodyLower.contains("payment required") -> {
                updateHealth(provider, ProviderHealthStatus.PAID_MODEL_BLOCKED, "Provider requested payment; blocked.")
                providerFailure(rawInput, classified, QuizErrorType.PAID_MODEL_BLOCKED, "${provider.displayName} requires credits for this request; blocked for free-tier safety.")
            }
            else -> {
                val safeDetail = if (resp.errorMessage != null) keyStore.redactSecrets(resp.errorMessage) else "HTTP ${resp.statusCode}"
                updateHealth(provider, ProviderHealthStatus.UNAVAILABLE, "${provider.displayName} unavailable: $safeDetail")
                providerFailure(rawInput, classified, QuizErrorType.PROVIDER_UNAVAILABLE, "${provider.displayName} is unavailable ($safeDetail).")
            }
        }
    }

    private fun updateHealth(
        provider: AiProviderId,
        status: ProviderHealthStatus,
        msg: String?,
        quotaSummary: String? = null,
        cooldownUntil: Long? = null
    ) {
        healthMap[provider] = RuntimeHealth(
            health = status,
            statusMessage = msg?.let { keyStore.redactSecrets(it) },
            quotaSummary = quotaSummary ?: healthMap[provider]?.quotaSummary,
            cooldownUntilMillis = cooldownUntil,
            lastCheckedAtMillis = System.currentTimeMillis()
        )
    }

    private fun mapErrorTypeToHealth(errorType: QuizErrorType?): ProviderHealthStatus = when (errorType) {
        QuizErrorType.MISSING_API_KEY -> ProviderHealthStatus.UNCONFIGURED
        QuizErrorType.INVALID_API_KEY -> ProviderHealthStatus.INVALID_KEY
        QuizErrorType.RATE_LIMIT_EXCEEDED -> ProviderHealthStatus.RATE_LIMITED
        QuizErrorType.FREE_QUOTA_EXHAUSTED -> ProviderHealthStatus.QUOTA_EXHAUSTED
        QuizErrorType.MODEL_UNAVAILABLE -> ProviderHealthStatus.MODEL_UNAVAILABLE
        QuizErrorType.PAID_MODEL_BLOCKED -> ProviderHealthStatus.PAID_MODEL_BLOCKED
        else -> ProviderHealthStatus.UNAVAILABLE
    }

    private fun extractQuotaSummary(headers: Map<String, String>): String? {
        val remReq = headers.entries.firstOrNull { it.key.equals("x-ratelimit-remaining-requests", ignoreCase = true) }?.value
        val limitReq = headers.entries.firstOrNull { it.key.equals("x-ratelimit-limit-requests", ignoreCase = true) }?.value
        val retry = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
        return buildList {
            if (remReq != null && limitReq != null) add("Requests: $remReq/$limitReq remaining")
            else if (remReq != null) add("Remaining: $remReq")
            if (retry != null) add("Retry-After: ${retry}s")
        }.joinToString(" • ").ifEmpty { null }
    }

    private fun buildOpenAiStylePayload(model: String, prompt: String): String {
        return JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", 280)
            put("messages", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
        }.toString()
    }

    private fun buildStrictEducationalPrompt(
        question: String,
        classified: ClassifiedQuestion,
        mathVerificationOnly: Boolean
    ): String {
        return if (mathVerificationOnly) {
            """
            Compute the exact direct final answer for this ${classified.subject.displayName} problem.
            Reply strictly on line 1 with ANSWER: <final value and units>
            Line 2 with EXPLANATION: <one concise sentence>
            Question: $question
            """.trimIndent()
        } else {
            val opts = if (classified.options.isNotEmpty()) {
                "\nOptions:\n" + classified.options.joinToString("\n") { "${it.label}) ${it.text}" }
            } else ""
            """
            You are an accurate academic quiz solver. Never guess; if uncertain say UNCERTAIN.
            Subject hint: ${classified.subject.displayName} (${classified.questionType.displayName})
            Reply strictly in this format:
            ANSWER: <direct concise final answer; include matching option letter if MCQ>
            EXPLANATION: <1-2 clear educational sentences>$opts
            Question: $question
            """.trimIndent()
        }
    }

    private fun extractProviderAnswerText(provider: AiProviderId, body: String): String? {
        return try {
            val root = JSONObject(body)
            when (provider) {
                AiProviderId.GEMINI -> root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                AiProviderId.GROQ, AiProviderId.OPENROUTER -> root.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                AiProviderId.WOLFRAM_ALPHA -> body
            }?.trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun parseStructuredAiReply(
        rawInput: String,
        classified: ClassifiedQuestion,
        rawReply: String,
        providerName: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success {
        val ansLine = Regex("""(?im)^ANSWER:\s*(.+)$""").find(rawReply)?.groupValues?.get(1)?.trim()
        val expLine = Regex("""(?im)^EXPLANATION:\s*(.+)$""").find(rawReply)?.groupValues?.get(1)?.trim()
        val directAnswer = ansLine ?: rawReply.lines().firstOrNull { it.isNotBlank() }?.trim() ?: rawReply
        val uncertain = directAnswer.contains("UNCERTAIN", ignoreCase = true)

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            answer = directAnswer,
            steps = listOf(
                "Subject: ${classified.subject.displayName} • Provider: $providerName",
                expLine ?: "Answered via $providerName"
            ),
            confidence = confidence,
            source = source,
            subject = classified.subject,
            questionType = classified.questionType,
            explanation = expLine ?: rawReply.take(360),
            isUncertain = uncertain,
            verificationNote = "AI-assisted response from $providerName (Free Tier).",
            isOnlineResult = true,
            verificationStatus = VerificationStatus.ONLINE_AI_ASSISTED,
            providerUsed = providerName
        )
    }

    private fun providerFailure(
        rawInput: String,
        classified: ClassifiedQuestion,
        errorType: QuizErrorType,
        reason: String
    ): MathSolveResult.Failure {
        return MathSolveResult.Failure(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            reason = keyStore.redactSecrets(reason),
            subject = classified.subject,
            questionType = classified.questionType,
            needsManualReview = true,
            errorType = errorType
        )
    }

    private fun isEnabled(id: AiProviderId, settings: AppSettings): Boolean = when (id) {
        AiProviderId.WOLFRAM_ALPHA -> settings.wolframEnabled
        AiProviderId.GEMINI -> settings.geminiEnabled
        AiProviderId.GROQ -> settings.groqEnabled
        AiProviderId.OPENROUTER -> settings.openRouterEnabled
    }

    private fun selectedModelFor(id: AiProviderId, settings: AppSettings): String = when (id) {
        AiProviderId.WOLFRAM_ALPHA -> "short-answers-v1"
        AiProviderId.GEMINI -> settings.geminiModel
        AiProviderId.GROQ -> settings.groqModel
        AiProviderId.OPENROUTER -> settings.openRouterModel
    }

    private fun parsePriorityOrder(orderCsv: String): List<AiProviderId> {
        val parsed = orderCsv.split(',')
            .mapNotNull { token -> AiProviderId.entries.firstOrNull { it.name == token.trim() } }
            .distinct()
        return (parsed + AiProviderId.entries).distinct()
    }
}
