package com.example.knowledge

enum class AiProviderId(val displayName: String, val docsUrl: String) {
    WOLFRAM_ALPHA("Wolfram|Alpha", "https://developer.wolframalpha.com/"),
    GEMINI("Google Gemini API", "https://aistudio.google.com/"),
    GROQ("Groq API", "https://console.groq.com/"),
    OPENROUTER("OpenRouter (:free)", "https://openrouter.ai/models?max_price=0")
}

/**
 * Backwards-compatible provider-level summary health status.
 */
enum class ProviderHealthStatus(val label: String) {
    UNCONFIGURED("No Key Set"),
    READY("Ready"),
    HEALTHY("Connected • Free Tier OK"),
    INVALID_KEY("Invalid API Key"),
    RATE_LIMITED("Rate Limited"),
    QUOTA_EXHAUSTED("Free Quota Exhausted"),
    MODEL_UNAVAILABLE("Model Unavailable"),
    PAID_MODEL_BLOCKED("Paid Model Blocked"),
    UNAVAILABLE("Provider Unavailable")
}

/**
 * Structured API error classifications for accurate diagnosis and fallback decisions.
 */
enum class ApiErrorCode {
    SUCCESS,
    INVALID_API_KEY,
    MODEL_NOT_FOUND,
    UNSUPPORTED_METHOD,
    QUOTA_EXCEEDED,
    RATE_LIMITED,
    BILLING_OR_ACCESS_RESTRICTION,
    NETWORK_ERROR,
    SERVER_ERROR
}

/**
 * Clear per-key health statuses displayed on the API Health Dashboard.
 */
enum class ApiKeyHealthStatus(val label: String) {
    WORKING("Working"),
    INVALID_KEY("Invalid key"),
    MODEL_UNAVAILABLE("Model unavailable"),
    QUOTA_EXHAUSTED("Quota exhausted"),
    RATE_LIMITED("Rate limited"),
    NETWORK_ERROR("Network error"),
    ACCESS_RESTRICTED("Access restricted"),
    FREE_TIER_UNVERIFIED("Free-tier unverified"),
    NOT_TESTED("Not tested")
}

/**
 * Honest free-tier pricing verification status for discovered models and keys.
 */
enum class FreeTierStatus(val label: String) {
    VERIFIED_FREE("Verified Free"),
    PAID("Paid"),
    UNVERIFIED("Free-tier unverified")
}

data class FreeModelOption(
    val id: String,
    val displayName: String,
    val isVerifiedFree: Boolean,
    val note: String = "Free tier",
    val freeTierStatus: FreeTierStatus = if (isVerifiedFree) FreeTierStatus.VERIFIED_FREE else FreeTierStatus.UNVERIFIED
)

data class DiscoveredModel(
    val id: String,
    val displayName: String,
    val freeTierStatus: FreeTierStatus,
    val supportsGeneration: Boolean,
    val supportedMethods: List<String> = emptyList(),
    val contextWindow: Int? = null,
    val pricingNote: String = ""
) {
    fun toFreeModelOption(): FreeModelOption = FreeModelOption(
        id = id,
        displayName = displayName,
        isVerifiedFree = freeTierStatus == FreeTierStatus.VERIFIED_FREE,
        note = pricingNote.ifBlank { freeTierStatus.label },
        freeTierStatus = freeTierStatus
    )
}

/**
 * Independent UI health & configuration snapshot for a single saved API key.
 */
data class ApiKeyUiState(
    val id: String,
    val provider: AiProviderId,
    val label: String,
    val maskedKey: String,
    val isPreferred: Boolean,
    val enabled: Boolean,
    val validationStatus: String = "Not tested",
    val isKeyValid: Boolean? = null,
    val connectionStatus: String = "Not tested",
    val healthStatus: ApiKeyHealthStatus = ApiKeyHealthStatus.NOT_TESTED,
    val errorCode: ApiErrorCode? = null,
    val availableModels: List<DiscoveredModel> = emptyList(),
    val selectedModel: String = "",
    val generationTestResult: String = "Not tested",
    val generationTestPassed: Boolean? = null,
    val freeTierStatus: FreeTierStatus = FreeTierStatus.UNVERIFIED,
    val quotaSummary: String? = null,
    val lastCheckedAtMillis: Long? = null,
    val lastSuccessfulCheckAtMillis: Long? = null,
    val lastError: String? = null,
    val isChecking: Boolean = false,
    val cooldownUntilMillis: Long? = null,
    val modelsFetchedLive: Boolean = false
)

data class ApiHealthCheckProgress(
    val completed: Int = 0,
    val total: Int = 0,
    val isRunning: Boolean = false,
    val currentLabel: String = ""
)

data class ProviderUiState(
    val id: AiProviderId,
    val enabled: Boolean,
    val hasKey: Boolean,
    val maskedKey: String,
    val selectedModel: String,
    val health: ProviderHealthStatus,
    val statusMessage: String? = null,
    val quotaSummary: String? = null,
    val cooldownUntilMillis: Long? = null,
    val lastCheckedAtMillis: Long? = null,
    val availableModels: List<FreeModelOption> = emptyList(),
    val keys: List<ApiKeyUiState> = emptyList(),
    val discoveredModels: List<DiscoveredModel> = emptyList(),
    val isChecking: Boolean = false
)

data class ApiSetupGuideItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val whatItDoes: String,
    val bestFor: String,
    val worksOffline: String,
    val whyKeyNeeded: String,
    val freeLimitSummary: String,
    val billingSafetyNote: String,
    val officialUrl: String,
    val howToGetSteps: List<String>,
    val limitReachedAction: String,
    val isBuiltInZeroKey: Boolean = false
)

object FreeProviderCatalog {

    val geminiFreeModels = listOf(
        FreeModelOption("gemini-2.5-flash", "Gemini 2.5 Flash", false, "Live project tier unverified until checked", FreeTierStatus.UNVERIFIED),
        FreeModelOption("gemini-2.0-flash", "Gemini 2.0 Flash", false, "Live project tier unverified until checked", FreeTierStatus.UNVERIFIED),
        FreeModelOption("gemini-2.5-flash-lite", "Gemini 2.5 Flash Lite", false, "Live project tier unverified until checked", FreeTierStatus.UNVERIFIED)
    )

    val groqFreeModels = listOf(
        FreeModelOption("llama-3.3-70b-versatile", "Llama 3.3 70B Versatile", false, "Live account tier unverified until checked", FreeTierStatus.UNVERIFIED),
        FreeModelOption("llama-3.1-8b-instant", "Llama 3.1 8B Instant", false, "Live account tier unverified until checked", FreeTierStatus.UNVERIFIED),
        FreeModelOption("qwen/qwen3-32b", "Qwen 3 32B", false, "Live account tier unverified until checked", FreeTierStatus.UNVERIFIED)
    )

    val openRouterDefaultFreeModels = listOf(
        FreeModelOption("meta-llama/llama-3.3-70b-instruct:free", "Llama 3.3 70B Instruct (:free)", true, "$0 prompt & $0 completion (verify live)", FreeTierStatus.VERIFIED_FREE),
        FreeModelOption("google/gemma-3-27b-it:free", "Gemma 3 27B IT (:free)", true, "$0 prompt & $0 completion (verify live)", FreeTierStatus.VERIFIED_FREE),
        FreeModelOption("deepseek/deepseek-r1-0528:free", "DeepSeek R1 (:free)", true, "$0 prompt & $0 completion (verify live)", FreeTierStatus.VERIFIED_FREE),
        FreeModelOption("mistralai/mistral-small-3.1-24b-instruct:free", "Mistral Small 3.1 24B (:free)", true, "$0 prompt & $0 completion (verify live)", FreeTierStatus.VERIFIED_FREE)
    )

    fun defaultModelsFor(provider: AiProviderId): List<FreeModelOption> = when (provider) {
        AiProviderId.GEMINI -> geminiFreeModels
        AiProviderId.GROQ -> groqFreeModels
        AiProviderId.OPENROUTER -> openRouterDefaultFreeModels
        AiProviderId.WOLFRAM_ALPHA -> listOf(
            FreeModelOption("short-answers-v1", "Short Answers API", false, "Free Starter tier unverified until checked", FreeTierStatus.UNVERIFIED)
        )
    }

    fun defaultDiscoveredModelsFor(provider: AiProviderId): List<DiscoveredModel> =
        defaultModelsFor(provider).map { opt ->
            DiscoveredModel(
                id = opt.id,
                displayName = opt.displayName,
                freeTierStatus = opt.freeTierStatus,
                supportsGeneration = true,
                supportedMethods = when (provider) {
                    AiProviderId.GEMINI -> listOf("generateContent")
                    AiProviderId.GROQ, AiProviderId.OPENROUTER -> listOf("chat.completions")
                    AiProviderId.WOLFRAM_ALPHA -> listOf("short-answers")
                },
                pricingNote = opt.note
            )
        }

    fun defaultModelIdFor(provider: AiProviderId): String = when (provider) {
        AiProviderId.WOLFRAM_ALPHA -> "short-answers-v1"
        AiProviderId.GEMINI -> "gemini-2.5-flash"
        AiProviderId.GROQ -> "llama-3.3-70b-versatile"
        AiProviderId.OPENROUTER -> "meta-llama/llama-3.3-70b-instruct:free"
    }

    val setupGuides: List<ApiSetupGuideItem> = listOf(
        ApiSetupGuideItem(
            id = "local",
            title = "Built-in Local Math & Physics Engine",
            subtitle = "Zero setup • 100% Offline • Free forever",
            whatItDoes = "Solves arithmetic, fractions, radicals, algebra, calculus, geometry, statistics, speed/distance/time, kinematics, and unit conversions locally on your phone.",
            bestFor = "All mathematical calculations, physics numericals, equations, and offline quizzes.",
            worksOffline = "Yes — works completely offline with zero network usage and zero API key.",
            whyKeyNeeded = "No API key needed. Everything runs inside QuizPilot.",
            freeLimitSummary = "Unlimited local solves, instant speed, zero quota.",
            billingSafetyNote = "Never connects to any billing account.",
            officialUrl = "",
            howToGetSteps = listOf(
                "No setup required — ready automatically.",
                "Use Offline mode anytime for fast, zero-network solving."
            ),
            limitReachedAction = "No limit ever applies.",
            isBuiltInZeroKey = true
        ),
        ApiSetupGuideItem(
            id = "wolfram",
            title = "Wolfram|Alpha",
            subtitle = "Free Developer AppID • Math & Science Verification",
            whatItDoes = "Optional computational cross-verification for equations, integrals, units, and physics formulas using the Short Answers API.",
            bestFor = "Independent mathematical & scientific answer verification in Online mode.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "Wolfram|Alpha requires a personal free non-commercial AppID to track per-developer API usage.",
            freeLimitSummary = "Free Starter tier includes 2,000 non-commercial queries per month (check current portal limits).",
            billingSafetyNote = "Do NOT add a paid billing card on the free Starter AppID. QuizPilot never upgrades plans.",
            officialUrl = "https://developer.wolframalpha.com/",
            howToGetSteps = listOf(
                "1. Open developer.wolframalpha.com and sign in with a free Wolfram account.",
                "2. Open 'My Apps' → click 'Get an AppID' and choose the Short Answers API (non-commercial).",
                "3. Copy your AppID and add it under Wolfram|Alpha in QuizPilot API Health Dashboard."
            ),
            limitReachedAction = "QuizPilot cools down Wolfram|Alpha and falls back cleanly to other healthy keys or the local exact Math Engine."
        ),
        ApiSetupGuideItem(
            id = "gemini",
            title = "Google Gemini API",
            subtitle = "Google AI Studio • Multiple Keys Supported",
            whatItDoes = "Validates each key independently using the official models endpoint, lists models supporting generateContent, and provides academic explanations.",
            bestFor = "Physics, Biology, Chemistry, History, Civics, Literature, Grammar, and tricky word problems.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "Personal API keys keep requests under your own free-tier quota without requiring a shared server.",
            freeLimitSummary = "Free Tier caps depend on your AI Studio project. Check whether billing is disabled on your project.",
            billingSafetyNote = "Google Gemini's models endpoint does not return billing tier status, so QuizPilot marks it 'Free-tier unverified' until you confirm your project has no Cloud Billing linked.",
            officialUrl = "https://aistudio.google.com/",
            howToGetSteps = listOf(
                "1. Visit aistudio.google.com and sign in with your Google account.",
                "2. Select 'Get API key' → 'Create API key' on a Free-tier (unbilled) project.",
                "3. Add one or more keys in QuizPilot; each key is checked independently with header auth."
            ),
            limitReachedAction = "Automatically rotates to another valid Gemini key or fallback provider on rate limit or quota exhaustion."
        ),
        ApiSetupGuideItem(
            id = "groq",
            title = "Groq API",
            subtitle = "GroqCloud Developer Tier • Live Model Discovery",
            whatItDoes = "Discovers available chat models directly from Groq's official /models endpoint and provides fast open-weight inference.",
            bestFor = "Fast explanations across Computer Science, Science, History, Economics, and English.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "Groq requires your own developer API key to authorize requests.",
            freeLimitSummary = "Groq Developer tier applies per-model RPM, RPD, and token caps.",
            billingSafetyNote = "Keep your Groq account on the Free plan without adding paid payment methods. Account billing tier is not exposed by /models, so QuizPilot marks it 'Free-tier unverified'.",
            officialUrl = "https://console.groq.com/",
            howToGetSteps = listOf(
                "1. Sign in at console.groq.com.",
                "2. Go to 'API Keys' → 'Create API Key'.",
                "3. Add one or more gsk_... keys in QuizPilot and tap 'Check This Key'."
            ),
            limitReachedAction = "Parses Retry-After headers, pauses only the affected key, and falls back to another healthy key or provider."
        ),
        ApiSetupGuideItem(
            id = "openrouter",
            title = "OpenRouter (:free models only)",
            subtitle = "Live Pricing Verification Enforced ($0 / token)",
            whatItDoes = "Validates keys via /api/v1/auth/key and checks live /api/v1/models pricing so prompt, completion, and request costs are strictly $0.",
            bestFor = "Flexible free-tier model variety with live pricing verification.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "OpenRouter requires a free account API key even for :free routes.",
            freeLimitSummary = "Free limits depend on account standing and upstream :free provider caps.",
            billingSafetyNote = "QuizPilot inspects live OpenRouter pricing metadata and blocks paid models automatically (and unverified models in Free-Only mode).",
            officialUrl = "https://openrouter.ai/models?max_price=0",
            howToGetSteps = listOf(
                "1. Create a free account at openrouter.ai without buying credits.",
                "2. Go to Keys → Create Key.",
                "3. Add one or more sk-or-v1-... keys in QuizPilot; paid models are blocked automatically."
            ),
            limitReachedAction = "Paid or unverified models are blocked before generation, and rate-limited keys rotate cleanly to backups."
        )
    )
}
