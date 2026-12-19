package com.example.knowledge

import com.example.security.SecureKeyStore
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

internal data class ClassifiedApiError(
    val errorCode: ApiErrorCode,
    val healthStatus: ApiKeyHealthStatus,
    val providerHealth: ProviderHealthStatus,
    val quizErrorType: QuizErrorType,
    val message: String,
    val retryAfterSeconds: Long? = null,
    val quotaSummary: String? = null
)

internal data class KeyValidationOutcome(
    val isValid: Boolean,
    val error: ClassifiedApiError? = null,
    val freeTierStatus: FreeTierStatus = FreeTierStatus.UNVERIFIED,
    val quotaSummary: String? = null,
    val statusNote: String = ""
)

internal data class ModelDiscoveryOutcome(
    val succeeded: Boolean,
    val models: List<DiscoveredModel> = emptyList(),
    val error: ClassifiedApiError? = null,
    val quotaSummary: String? = null
)

/**
 * Official provider-specific HTTPS API clients for validation, model discovery, generation,
 * and structured error classification.
 * - Gemini uses `x-goog-api-key` header (never leaks keys in query string).
 * - Groq uses `Authorization: Bearer <key>` on `/openai/v1/models` and `/openai/v1/chat/completions`.
 * - OpenRouter validates keys via `/api/v1/auth/key` and checks live pricing via `/api/v1/models`.
 * - Wolfram|Alpha uses Short Answers API `/v1/result`.
 */
internal object ProviderApiClients {

    private val NON_CHAT_MODEL_TOKENS = listOf(
        "whisper", "tts", "playai", "guard", "embed", "rerank", "moderation", "audio", "speech", "imagen", "veo"
    )

    fun validateKey(
        provider: AiProviderId,
        apiKey: String,
        keyStore: SecureKeyStore
    ): KeyValidationOutcome {
        return when (provider) {
            AiProviderId.GEMINI -> {
                val res = discoverModels(provider, apiKey, keyStore)
                if (res.succeeded) {
                    val genCount = res.models.count { it.supportsGeneration }
                    KeyValidationOutcome(
                        isValid = true,
                        freeTierStatus = FreeTierStatus.UNVERIFIED,
                        quotaSummary = res.quotaSummary,
                        statusNote = "Key valid • $genCount generation model(s) listed (project billing status not exposed by API)"
                    )
                } else {
                    KeyValidationOutcome(isValid = false, error = res.error)
                }
            }
            AiProviderId.GROQ -> {
                val res = discoverModels(provider, apiKey, keyStore)
                if (res.succeeded) {
                    val genCount = res.models.count { it.supportsGeneration }
                    KeyValidationOutcome(
                        isValid = true,
                        freeTierStatus = FreeTierStatus.UNVERIFIED,
                        quotaSummary = res.quotaSummary,
                        statusNote = "Key valid • $genCount chat model(s) listed (account tier not exposed by API)"
                    )
                } else {
                    KeyValidationOutcome(isValid = false, error = res.error)
                }
            }
            AiProviderId.OPENROUTER -> {
                val resp = HttpClientGateway.get(
                    url = "https://openrouter.ai/api/v1/auth/key",
                    headers = mapOf(
                        "Authorization" to "Bearer $apiKey",
                        "HTTP-Referer" to "https://quizpilot.app",
                        "X-Title" to "QuizPilot Android"
                    )
                )
                if (resp.statusCode in 200..299) {
                    val info = runCatching { JSONObject(resp.body).optJSONObject("data") }.getOrNull()
                    val isFreeTier = info?.let {
                        if (it.has("is_free_tier") && !it.isNull("is_free_tier")) it.optBoolean("is_free_tier") else null
                    }
                    val limitRemaining = info?.optDouble("limit_remaining", Double.NaN)?.takeIf { !it.isNaN() }
                    val limit = info?.optDouble("limit", Double.NaN)?.takeIf { !it.isNaN() }
                    val usage = info?.optDouble("usage", Double.NaN)?.takeIf { !it.isNaN() }
                    val quotaText = buildList {
                        if (limitRemaining != null && limit != null) add("Credit left: $limitRemaining/$limit")
                        else if (limitRemaining != null) add("Credit left: $limitRemaining")
                        else if (usage != null) add("Usage: $usage")
                        extractQuotaSummary(resp.headers)?.let { add(it) }
                    }.joinToString(" • ").ifEmpty { null }
                    val tier = if (isFreeTier == true) FreeTierStatus.VERIFIED_FREE else FreeTierStatus.UNVERIFIED
                    KeyValidationOutcome(
                        isValid = true,
                        freeTierStatus = tier,
                        quotaSummary = quotaText,
                        statusNote = if (tier == FreeTierStatus.VERIFIED_FREE) "Key valid • Free tier confirmed" else "Key valid • Tier unverified"
                    )
                } else {
                    KeyValidationOutcome(
                        isValid = false,
                        error = classifyHttpError(provider, resp, keyStore)
                    )
                }
            }
            AiProviderId.WOLFRAM_ALPHA -> {
                val resp = queryWolfram("2+2", apiKey)
                if (resp.statusCode in 200..299 && resp.body.trim().isNotBlank()) {
                    KeyValidationOutcome(
                        isValid = true,
                        freeTierStatus = FreeTierStatus.UNVERIFIED,
                        quotaSummary = extractQuotaSummary(resp.headers),
                        statusNote = "AppID valid • Short Answers responded"
                    )
                } else if (resp.statusCode == 501) {
                    KeyValidationOutcome(
                        isValid = true,
                        freeTierStatus = FreeTierStatus.UNVERIFIED,
                        statusNote = "AppID reachable"
                    )
                } else {
                    KeyValidationOutcome(
                        isValid = false,
                        error = classifyHttpError(provider, resp, keyStore)
                    )
                }
            }
        }
    }

    fun discoverModels(
        provider: AiProviderId,
        apiKey: String,
        keyStore: SecureKeyStore
    ): ModelDiscoveryOutcome {
        return when (provider) {
            AiProviderId.GEMINI -> {
                val resp = HttpClientGateway.get(
                    url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100",
                    headers = mapOf("x-goog-api-key" to apiKey)
                )
                if (resp.statusCode !in 200..299) {
                    return ModelDiscoveryOutcome(
                        succeeded = false,
                        error = classifyHttpError(provider, resp, keyStore)
                    )
                }
                val models = parseGeminiModels(resp.body)
                ModelDiscoveryOutcome(
                    succeeded = true,
                    models = models,
                    quotaSummary = extractQuotaSummary(resp.headers)
                )
            }
            AiProviderId.GROQ -> {
                val resp = HttpClientGateway.get(
                    url = "https://api.groq.com/openai/v1/models",
                    headers = mapOf("Authorization" to "Bearer $apiKey")
                )
                if (resp.statusCode !in 200..299) {
                    return ModelDiscoveryOutcome(
                        succeeded = false,
                        error = classifyHttpError(provider, resp, keyStore)
                    )
                }
                val models = parseGroqModels(resp.body)
                ModelDiscoveryOutcome(
                    succeeded = true,
                    models = models,
                    quotaSummary = extractQuotaSummary(resp.headers)
                )
            }
            AiProviderId.OPENROUTER -> {
                val resp = HttpClientGateway.get(
                    url = "https://openrouter.ai/api/v1/models",
                    headers = mapOf(
                        "HTTP-Referer" to "https://quizpilot.app",
                        "X-Title" to "QuizPilot Android"
                    )
                )
                if (resp.statusCode !in 200..299) {
                    return ModelDiscoveryOutcome(
                        succeeded = false,
                        error = classifyHttpError(provider, resp, keyStore)
                    )
                }
                val models = parseOpenRouterModels(resp.body)
                ModelDiscoveryOutcome(
                    succeeded = true,
                    models = models,
                    quotaSummary = extractQuotaSummary(resp.headers)
                )
            }
            AiProviderId.WOLFRAM_ALPHA -> {
                ModelDiscoveryOutcome(
                    succeeded = true,
                    models = FreeProviderCatalog.defaultDiscoveredModelsFor(AiProviderId.WOLFRAM_ALPHA)
                )
            }
        }
    }

    fun parseGeminiModels(body: String): List<DiscoveredModel> {
        return runCatching {
            val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawName = obj.optString("name").trim()
                    val id = rawName.removePrefix("models/").trim()
                    if (id.isEmpty()) continue
                    val displayName = obj.optString("displayName").ifBlank { id }
                    val methodsArr = obj.optJSONArray("supportedGenerationMethods")
                    val methods = buildList {
                        if (methodsArr != null) {
                            for (m in 0 until methodsArr.length()) {
                                val method = methodsArr.optString(m).trim()
                                if (method.isNotEmpty()) add(method)
                            }
                        }
                    }
                    val supportsGen = methods.any { it.equals("generateContent", ignoreCase = true) }
                    val contextWindow = obj.optInt("inputTokenLimit", -1).takeIf { it > 0 }
                    val pricingNote = if (supportsGen) {
                        "Supports generateContent • Free-tier billing status unverified by API"
                    } else {
                        "Does not support generateContent (${methods.joinToString(", ").ifBlank { "none" }})"
                    }
                    add(
                        DiscoveredModel(
                            id = id,
                            displayName = displayName,
                            freeTierStatus = FreeTierStatus.UNVERIFIED,
                            supportsGeneration = supportsGen,
                            supportedMethods = methods,
                            contextWindow = contextWindow,
                            pricingNote = pricingNote
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun parseGroqModels(body: String): List<DiscoveredModel> {
        return runCatching {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty()) continue
                    val active = obj.optBoolean("active", true)
                    if (!active) continue
                    val lower = id.lowercase()
                    val isChat = NON_CHAT_MODEL_TOKENS.none { lower.contains(it) }
                    val contextWindow = obj.optInt("context_window", -1).takeIf { it > 0 }
                    add(
                        DiscoveredModel(
                            id = id,
                            displayName = id,
                            freeTierStatus = FreeTierStatus.UNVERIFIED,
                            supportsGeneration = isChat,
                            supportedMethods = if (isChat) listOf("chat.completions") else emptyList(),
                            contextWindow = contextWindow,
                            pricingNote = if (isChat) {
                                "Chat completion model • Account tier unverified by API"
                            } else {
                                "Non-chat model (excluded from text generation)"
                            }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun parseOpenRouterModels(body: String): List<DiscoveredModel> {
        return runCatching {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty()) continue
                    val name = obj.optString("name").ifBlank { id }
                    val contextWindow = obj.optInt("context_length", -1).takeIf { it > 0 }
                    val pricing = obj.optJSONObject("pricing")
                    val promptCost = pricing?.optString("prompt")?.takeIf { it.isNotBlank() }?.toDoubleOrNull()
                    val completionCost = pricing?.optString("completion")?.takeIf { it.isNotBlank() }?.toDoubleOrNull()
                    val requestCost = pricing?.let {
                        if (it.has("request") && !it.isNull("request") && it.optString("request").isNotBlank()) {
                            it.optString("request").toDoubleOrNull()
                        } else {
                            0.0
                        }
                    }
                    val (tier, note) = when {
                        promptCost == null || completionCost == null || requestCost == null -> {
                            FreeTierStatus.UNVERIFIED to "Pricing missing or unverified"
                        }
                        promptCost == 0.0 && completionCost == 0.0 && requestCost == 0.0 -> {
                            FreeTierStatus.VERIFIED_FREE to "Verified $0 prompt, $0 completion, $0 request"
                        }
                        else -> {
                            FreeTierStatus.PAID to "Paid model (prompt=$promptCost, completion=$completionCost)"
                        }
                    }
                    add(
                        DiscoveredModel(
                            id = id,
                            displayName = if (tier == FreeTierStatus.VERIFIED_FREE) "$name (Free)" else name,
                            freeTierStatus = tier,
                            supportsGeneration = true,
                            supportedMethods = listOf("chat.completions"),
                            contextWindow = contextWindow,
                            pricingNote = note
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun executeGeneration(
        provider: AiProviderId,
        apiKey: String,
        model: String,
        prompt: String,
        maxTokens: Int = 280
    ): HttpResponseData {
        return when (provider) {
            AiProviderId.GEMINI -> {
                val safeModel = URLEncoder.encode(model.removePrefix("models/"), "UTF-8")
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent"
                val payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", prompt))
                            )
                        )
                    )
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("temperature", 0.1)
                            put("maxOutputTokens", maxTokens)
                        }
                    )
                }.toString()
                HttpClientGateway.postJson(
                    url = url,
                    jsonBody = payload,
                    headers = mapOf("x-goog-api-key" to apiKey)
                )
            }
            AiProviderId.GROQ -> {
                val payload = buildOpenAiPayload(model, prompt, maxTokens)
                HttpClientGateway.postJson(
                    url = "https://api.groq.com/openai/v1/chat/completions",
                    jsonBody = payload,
                    headers = mapOf("Authorization" to "Bearer $apiKey")
                )
            }
            AiProviderId.OPENROUTER -> {
                val payload = buildOpenAiPayload(model, prompt, maxTokens)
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
            AiProviderId.WOLFRAM_ALPHA -> queryWolfram(prompt, apiKey)
        }
    }

    fun queryWolfram(question: String, appId: String): HttpResponseData {
        val encodedQ = URLEncoder.encode(question, "UTF-8")
        val encodedApp = URLEncoder.encode(appId, "UTF-8")
        val url = "https://api.wolframalpha.com/v1/result?appid=$encodedApp&i=$encodedQ"
        return HttpClientGateway.get(url)
    }

    fun classifyHttpError(
        provider: AiProviderId,
        resp: HttpResponseData,
        keyStore: SecureKeyStore
    ): ClassifiedApiError {
        val bodyLower = resp.body.lowercase()
        val apiErrorDetail = extractErrorDetail(resp.body)
        val quota = extractQuotaSummary(resp.headers)
        val retryAfter = resp.header("Retry-After")?.toLongOrNull()

        val rawError = when {
            resp.statusCode == 0 -> {
                val msg = resp.errorMessage?.ifBlank { null } ?: "No network response"
                ClassifiedApiError(
                    errorCode = ApiErrorCode.NETWORK_ERROR,
                    healthStatus = ApiKeyHealthStatus.NETWORK_ERROR,
                    providerHealth = ProviderHealthStatus.UNAVAILABLE,
                    quizErrorType = QuizErrorType.NO_INTERNET,
                    message = "Network error reaching ${provider.displayName}: $msg",
                    quotaSummary = quota
                )
            }
            resp.statusCode == 401 -> ClassifiedApiError(
                errorCode = ApiErrorCode.INVALID_API_KEY,
                healthStatus = ApiKeyHealthStatus.INVALID_KEY,
                providerHealth = ProviderHealthStatus.INVALID_KEY,
                quizErrorType = QuizErrorType.INVALID_API_KEY,
                message = "${provider.displayName} rejected this API key (HTTP 401).${suffix(apiErrorDetail)}",
                quotaSummary = quota
            )
            resp.statusCode == 403 -> {
                val isExplicitInvalidKey = bodyLower.contains("api_key_invalid") ||
                    bodyLower.contains("api key not valid") ||
                    bodyLower.contains("invalid api key") ||
                    bodyLower.contains("invalid appid")
                if (isExplicitInvalidKey) {
                    ClassifiedApiError(
                        errorCode = ApiErrorCode.INVALID_API_KEY,
                        healthStatus = ApiKeyHealthStatus.INVALID_KEY,
                        providerHealth = ProviderHealthStatus.INVALID_KEY,
                        quizErrorType = QuizErrorType.INVALID_API_KEY,
                        message = "${provider.displayName} rejected this API key (HTTP 403).${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                } else {
                    ClassifiedApiError(
                        errorCode = ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION,
                        healthStatus = ApiKeyHealthStatus.ACCESS_RESTRICTED,
                        providerHealth = ProviderHealthStatus.UNAVAILABLE,
                        quizErrorType = QuizErrorType.PROVIDER_UNAVAILABLE,
                        message = "Access or billing restriction on ${provider.displayName} (HTTP 403).${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                }
            }
            resp.statusCode == 402 || bodyLower.contains("insufficient credits") || bodyLower.contains("payment required") -> {
                ClassifiedApiError(
                    errorCode = ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION,
                    healthStatus = ApiKeyHealthStatus.ACCESS_RESTRICTED,
                    providerHealth = ProviderHealthStatus.PAID_MODEL_BLOCKED,
                    quizErrorType = QuizErrorType.PAID_MODEL_BLOCKED,
                    message = "${provider.displayName} requires credits or billing for this request; blocked for free-tier safety.",
                    quotaSummary = quota
                )
            }
            resp.statusCode == 429 -> {
                val isQuota = bodyLower.contains("quota") ||
                    bodyLower.contains("resource_exhausted") ||
                    bodyLower.contains("daily limit") ||
                    bodyLower.contains("exceeded your current quota") ||
                    bodyLower.contains("insufficient_quota") ||
                    (!bodyLower.contains("rate limit") && bodyLower.contains("daily"))
                val code = if (isQuota) ApiErrorCode.QUOTA_EXCEEDED else ApiErrorCode.RATE_LIMITED
                val keyHealth = if (isQuota) ApiKeyHealthStatus.QUOTA_EXHAUSTED else ApiKeyHealthStatus.RATE_LIMITED
                val provHealth = if (isQuota) ProviderHealthStatus.QUOTA_EXHAUSTED else ProviderHealthStatus.RATE_LIMITED
                val quizErr = if (isQuota) QuizErrorType.FREE_QUOTA_EXHAUSTED else QuizErrorType.RATE_LIMIT_EXCEEDED
                val msg = when {
                    isQuota -> "Quota exhausted on ${provider.displayName}.${suffix(apiErrorDetail)}"
                    retryAfter != null -> "Rate limited on ${provider.displayName}; retry after ${retryAfter}s."
                    else -> "Rate limited on ${provider.displayName}.${suffix(apiErrorDetail)}"
                }
                ClassifiedApiError(
                    errorCode = code,
                    healthStatus = keyHealth,
                    providerHealth = provHealth,
                    quizErrorType = quizErr,
                    message = msg,
                    retryAfterSeconds = retryAfter,
                    quotaSummary = quota
                )
            }
            resp.statusCode == 404 -> ClassifiedApiError(
                errorCode = ApiErrorCode.MODEL_NOT_FOUND,
                healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                providerHealth = ProviderHealthStatus.MODEL_UNAVAILABLE,
                quizErrorType = QuizErrorType.MODEL_UNAVAILABLE,
                message = "Requested model not found on ${provider.displayName} (HTTP 404).${suffix(apiErrorDetail)}",
                quotaSummary = quota
            )
            resp.statusCode == 400 || resp.statusCode == 405 -> {
                val isInvalidKey = bodyLower.contains("api_key_invalid") ||
                    bodyLower.contains("api key not valid") ||
                    bodyLower.contains("invalid api key")
                val isUnsupportedMethod = resp.statusCode == 405 ||
                    bodyLower.contains("not supported for generatecontent") ||
                    bodyLower.contains("unsupported") ||
                    bodyLower.contains("does not support")
                val isModelMissing = bodyLower.contains("model") && (bodyLower.contains("not found") || bodyLower.contains("invalid") || bodyLower.contains("decommissioned"))
                when {
                    isInvalidKey -> ClassifiedApiError(
                        errorCode = ApiErrorCode.INVALID_API_KEY,
                        healthStatus = ApiKeyHealthStatus.INVALID_KEY,
                        providerHealth = ProviderHealthStatus.INVALID_KEY,
                        quizErrorType = QuizErrorType.INVALID_API_KEY,
                        message = "${provider.displayName} rejected this API key (HTTP ${resp.statusCode}).${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                    isUnsupportedMethod -> ClassifiedApiError(
                        errorCode = ApiErrorCode.UNSUPPORTED_METHOD,
                        healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                        providerHealth = ProviderHealthStatus.MODEL_UNAVAILABLE,
                        quizErrorType = QuizErrorType.MODEL_UNAVAILABLE,
                        message = "Selected model does not support text generation on ${provider.displayName}.${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                    isModelMissing -> ClassifiedApiError(
                        errorCode = ApiErrorCode.MODEL_NOT_FOUND,
                        healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                        providerHealth = ProviderHealthStatus.MODEL_UNAVAILABLE,
                        quizErrorType = QuizErrorType.MODEL_UNAVAILABLE,
                        message = "Selected model is unavailable on ${provider.displayName}.${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                    else -> ClassifiedApiError(
                        errorCode = ApiErrorCode.SERVER_ERROR,
                        healthStatus = ApiKeyHealthStatus.NETWORK_ERROR,
                        providerHealth = ProviderHealthStatus.UNAVAILABLE,
                        quizErrorType = QuizErrorType.PROVIDER_UNAVAILABLE,
                        message = "${provider.displayName} request failed (HTTP ${resp.statusCode}).${suffix(apiErrorDetail)}",
                        quotaSummary = quota
                    )
                }
            }
            resp.statusCode in 500..599 -> ClassifiedApiError(
                errorCode = ApiErrorCode.SERVER_ERROR,
                healthStatus = ApiKeyHealthStatus.NETWORK_ERROR,
                providerHealth = ProviderHealthStatus.UNAVAILABLE,
                quizErrorType = QuizErrorType.PROVIDER_UNAVAILABLE,
                message = "${provider.displayName} server error (HTTP ${resp.statusCode}).${suffix(apiErrorDetail)}",
                quotaSummary = quota
            )
            else -> ClassifiedApiError(
                errorCode = ApiErrorCode.SERVER_ERROR,
                healthStatus = ApiKeyHealthStatus.NETWORK_ERROR,
                providerHealth = ProviderHealthStatus.UNAVAILABLE,
                quizErrorType = QuizErrorType.PROVIDER_UNAVAILABLE,
                message = "${provider.displayName} returned HTTP ${resp.statusCode}.${suffix(apiErrorDetail)}",
                quotaSummary = quota
            )
        }

        return rawError.copy(message = keyStore.redactSecrets(rawError.message))
    }

    fun extractQuotaSummary(headers: Map<String, String>): String? {
        val remReq = headers.entries.firstOrNull { it.key.equals("x-ratelimit-remaining-requests", ignoreCase = true) }?.value
        val limitReq = headers.entries.firstOrNull { it.key.equals("x-ratelimit-limit-requests", ignoreCase = true) }?.value
        val retry = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
        return buildList {
            if (remReq != null && limitReq != null) add("Requests: $remReq/$limitReq remaining")
            else if (remReq != null) add("Remaining: $remReq")
            if (retry != null) add("Retry-After: ${retry}s")
        }.joinToString(" • ").ifEmpty { null }
    }

    fun extractAnswerText(provider: AiProviderId, body: String): String? {
        if (provider == AiProviderId.WOLFRAM_ALPHA) {
            return body.trim().ifBlank { null }
        }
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

    private fun extractErrorDetail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()
        return (parsed ?: trimmed.take(140)).replace(Regex("""\s+"""), " ").trim()
    }

    private fun suffix(detail: String): String = if (detail.isNotBlank()) " $detail" else ""

    private fun buildOpenAiPayload(model: String, prompt: String, maxTokens: Int): String {
        return JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", maxTokens)
            put(
                "messages",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("content", prompt)
                    }
                )
            )
        }.toString()
    }
}
