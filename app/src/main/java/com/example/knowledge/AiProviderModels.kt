package com.example.knowledge

enum class AiProviderId(val displayName: String, val docsUrl: String) {
    WOLFRAM_ALPHA("Wolfram|Alpha", "https://developer.wolframalpha.com/"),
    GEMINI("Google Gemini API", "https://aistudio.google.com/"),
    GROQ("Groq API", "https://console.groq.com/"),
    OPENROUTER("OpenRouter (:free)", "https://openrouter.ai/models?max_price=0")
}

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

data class FreeModelOption(
    val id: String,
    val displayName: String,
    val isVerifiedFree: Boolean,
    val note: String = "Free tier"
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
    val availableModels: List<FreeModelOption> = emptyList()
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
        FreeModelOption("gemini-2.5-flash", "Gemini 2.5 Flash (Default Free Tier)", true, "Fast multimodal & reasoning free tier"),
        FreeModelOption("gemini-2.0-flash", "Gemini 2.0 Flash (Free Tier)", true, "Balanced free-tier RPM/RPD"),
        FreeModelOption("gemini-2.5-flash-lite", "Gemini 2.5 Flash Lite (Free Tier)", true, "Highest free-tier request budget")
    )

    val groqFreeModels = listOf(
        FreeModelOption("llama-3.3-70b-versatile", "Llama 3.3 70B Versatile (Free Tier)", true, "High-accuracy free tier"),
        FreeModelOption("llama-3.1-8b-instant", "Llama 3.1 8B Instant (Free Tier)", true, "Low-latency free tier"),
        FreeModelOption("qwen/qwen3-32b", "Qwen 3 32B (Free Tier)", true, "Reasoning free tier")
    )

    val openRouterDefaultFreeModels = listOf(
        FreeModelOption("meta-llama/llama-3.3-70b-instruct:free", "Llama 3.3 70B Instruct (:free)", true, "$0 prompt & $0 completion"),
        FreeModelOption("google/gemma-3-27b-it:free", "Gemma 3 27B IT (:free)", true, "$0 prompt & $0 completion"),
        FreeModelOption("deepseek/deepseek-r1-0528:free", "DeepSeek R1 (:free)", true, "$0 prompt & $0 completion"),
        FreeModelOption("mistralai/mistral-small-3.1-24b-instruct:free", "Mistral Small 3.1 24B (:free)", true, "$0 prompt & $0 completion")
    )

    fun defaultModelsFor(provider: AiProviderId): List<FreeModelOption> = when (provider) {
        AiProviderId.GEMINI -> geminiFreeModels
        AiProviderId.GROQ -> groqFreeModels
        AiProviderId.OPENROUTER -> openRouterDefaultFreeModels
        AiProviderId.WOLFRAM_ALPHA -> listOf(
            FreeModelOption("short-answers-v1", "Short Answers API (Free Non-Commercial)", true, "Exact math & physics verification")
        )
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
                "3. Copy your AppID and paste it into Wolfram|Alpha Settings in QuizPilot."
            ),
            limitReachedAction = "QuizPilot cools down Wolfram|Alpha and relies cleanly on its local exact Math Engine."
        ),
        ApiSetupGuideItem(
            id = "gemini",
            title = "Google Gemini API",
            subtitle = "Google AI Studio • Free Tier Models Only",
            whatItDoes = "Provides optional explanation and reasoning for conceptual questions, multiple-choice analysis, and multi-subject help.",
            bestFor = "Physics, Biology, Chemistry, History, Civics, Literature, Grammar, and tricky word problems.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "Personal API keys keep requests under your own free-tier quota without requiring a shared server.",
            freeLimitSummary = "Free Tier has published RPM/TPM/RPD caps (typically lower RPD; exact limits depend on your AI Studio tier).",
            billingSafetyNote = "Google Gemini free tier works only if your project does NOT have Cloud Billing enabled. Verify Google AI Studio billing settings before use.",
            officialUrl = "https://aistudio.google.com/",
            howToGetSteps = listOf(
                "1. Visit aistudio.google.com and sign in with your Google account.",
                "2. Select 'Get API key' → 'Create API key' on a Free-tier (unbilled) project.",
                "3. Verify the project shows 'Free of charge' (no Cloud Billing linked).",
                "4. Paste the key in QuizPilot Settings and tap 'Test Connection'."
            ),
            limitReachedAction = "Stops cleanly on 429, sets cooldown, and uses Public Knowledge sources (Wikipedia/Wikidata) instead."
        ),
        ApiSetupGuideItem(
            id = "groq",
            title = "Groq API",
            subtitle = "GroqCloud Developer Free Tier",
            whatItDoes = "Fast open-weight LLM inference (Llama 3.3, Qwen) for academic explanation and quiz reasoning.",
            bestFor = "Fast explanations across Computer Science, Science, History, Economics, and English.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "Groq requires your own developer API key to authorize requests.",
            freeLimitSummary = "Groq free Developer tier includes RPM, RPD, and daily token caps (varying by model; e.g., ~1,000–14,400 RPD depending on model).",
            billingSafetyNote = "Keep your Groq account on the Free plan without adding Developer paid payment methods.",
            officialUrl = "https://console.groq.com/",
            howToGetSteps = listOf(
                "1. Sign in at console.groq.com.",
                "2. Go to 'API Keys' → 'Create API Key'.",
                "3. Confirm your plan is on the Free tier (no credit card added).",
                "4. Paste the gsk_... key into QuizPilot Settings."
            ),
            limitReachedAction = "Parses Retry-After headers, pauses Groq until reset, and continues via public sources."
        ),
        ApiSetupGuideItem(
            id = "openrouter",
            title = "OpenRouter (:free models only)",
            subtitle = "Strict Zero-Cost Filter Enforced ($0 / token)",
            whatItDoes = "Queries only OpenRouter models whose live /api/v1/models pricing is strictly prompt=0 AND completion=0.",
            bestFor = "Flexible free-tier model variety with live pricing verification.",
            worksOffline = "Requires Online mode and internet connection.",
            whyKeyNeeded = "OpenRouter requires a free account API key even for :free routes.",
            freeLimitSummary = "Unpurchased accounts: typically ~50 free requests/day (subject to upstream :free provider limits & per-minute caps).",
            billingSafetyNote = "OpenRouter accounts with paid credit may route to paid models unless strictly blocked by the app. QuizPilot inspects live OpenRouter pricing metadata and blocks any paid or unverified model.",
            officialUrl = "https://openrouter.ai/models?max_price=0",
            howToGetSteps = listOf(
                "1. Create a free account at openrouter.ai without buying credits.",
                "2. Go to Keys → Create Key.",
                "3. Paste the key in QuizPilot; QuizPilot checks openrouter.ai/api/v1/models and lets you pick only verified $0 models.",
                "4. Paid models are strictly blocked by QuizPilot."
            ),
            limitReachedAction = "Paid or unverified models trigger Paid Model Blocked (zero charge), and rate limits fall back to public knowledge APIs."
        )
    )
}
