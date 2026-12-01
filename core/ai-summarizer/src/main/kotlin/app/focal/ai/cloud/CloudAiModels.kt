package app.focal.ai.cloud

/**
 * Cloud LLM providers Focal can use for Pinch-to-Summarize and follow-up questions.
 *
 * Both speak the OpenAI-compatible `/chat/completions` streaming protocol, so a single client
 * ([CloudPageAssistant]) serves both. Only models with a $0 tier are ever offered.
 */
enum class CloudAiProvider(
    val id: String,
    val displayName: String,
    val chatCompletionsUrl: String,
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        chatCompletionsUrl = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        chatCompletionsUrl = "https://openrouter.ai/api/v1/chat/completions",
    ),
    ;

    companion object {
        fun fromId(rawId: String?): CloudAiProvider? =
            entries.firstOrNull { it.id.equals(rawId?.trim(), ignoreCase = true) }
    }
}

/** A selectable model. [shortLabel] is used for the compact provider pill in the summary sheet. */
data class CloudAiModel(
    val provider: CloudAiProvider,
    val modelId: String,
    val displayName: String,
    val shortLabel: String,
)

/**
 * Curated free-only model catalog plus the guardrails that keep Focal from ever requesting a
 * billable model.
 */
object CloudAiCatalog {
    const val GEMINI_HYDROGEN_ID = "gemini-4-hydrogen"
    const val GEMINI_FREE_DAILY_BUDGET_HINT = 20
    const val GEMINI_HYDROGEN_DEEP_LABEL = "Gemini 4 Hydrogen · Deep analysis"
    const val OPENROUTER_GEMMA_4_31B_FREE_ID = "google/gemma-4-31b-it:free"
    const val OPENROUTER_GEMMA_4_26B_FREE_ID = "google/gemma-4-26b-a4b-it:free"

    val GEMINI_HYDROGEN = CloudAiModel(
        provider = CloudAiProvider.GEMINI,
        modelId = GEMINI_HYDROGEN_ID,
        displayName = "Gemini 4 Hydrogen",
        shortLabel = "Gemini 4 Hydrogen · Free tier",
    )

    val OPENROUTER_GEMMA_4_31B = CloudAiModel(
        provider = CloudAiProvider.OPENROUTER,
        modelId = OPENROUTER_GEMMA_4_31B_FREE_ID,
        displayName = "Gemma 4 31B",
        shortLabel = "Gemma 4 31B · Free",
    )

    val OPENROUTER_GEMMA_4_26B = CloudAiModel(
        provider = CloudAiProvider.OPENROUTER,
        modelId = OPENROUTER_GEMMA_4_26B_FREE_ID,
        displayName = "Gemma 4 26B A4B",
        shortLabel = "Gemma 4 26B · Free",
    )

    /** Gemini free-tier models (Carbon / Argon / Neon are paid-only and intentionally absent). */
    val geminiModels: List<CloudAiModel> = listOf(GEMINI_HYDROGEN)

    val openRouterModels: List<CloudAiModel> = listOf(OPENROUTER_GEMMA_4_31B, OPENROUTER_GEMMA_4_26B)

    fun defaultModel(provider: CloudAiProvider): CloudAiModel = when (provider) {
        CloudAiProvider.GEMINI -> GEMINI_HYDROGEN
        CloudAiProvider.OPENROUTER -> OPENROUTER_GEMMA_4_31B
    }

    /**
     * OpenRouter free variants always carry the `:free` suffix. Anything else (paid slugs, `:online`
     * web-search variants, `openrouter/auto` routers, `~latest` aliases) can bill credits and is
     * rejected outright.
     */
    fun isFreeOpenRouterModelId(rawId: String?): Boolean {
        val id = rawId?.trim().orEmpty()
        if (id.isEmpty() || id.any { it.isWhitespace() }) return false
        if (!id.endsWith(":free")) return false
        val slug = id.removeSuffix(":free")
        if (slug.isEmpty() || ':' in slug || '~' in slug) return false
        if (slug.startsWith("openrouter/")) return false
        val parts = slug.split('/')
        return parts.size == 2 && parts.all { it.isNotBlank() }
    }

    fun isAllowedGeminiModelId(rawId: String?): Boolean =
        geminiModels.any { it.modelId == rawId?.trim() }

    /** Resolves a stored model id into a safe model, falling back to the provider default. */
    fun resolveModel(provider: CloudAiProvider, storedModelId: String?): CloudAiModel {
        val trimmed = storedModelId?.trim().orEmpty()
        return when (provider) {
            CloudAiProvider.GEMINI ->
                geminiModels.firstOrNull { it.modelId == trimmed } ?: GEMINI_HYDROGEN
            CloudAiProvider.OPENROUTER -> {
                openRouterModels.firstOrNull { it.modelId == trimmed }
                    ?: if (isFreeOpenRouterModelId(trimmed)) {
                        val name = trimmed.substringAfter('/').removeSuffix(":free")
                        CloudAiModel(
                            provider = CloudAiProvider.OPENROUTER,
                            modelId = trimmed,
                            displayName = name,
                            shortLabel = "$name · Free",
                        )
                    } else {
                        OPENROUTER_GEMMA_4_31B
                    }
            }
        }
    }
}

/** Whether summaries use a connected cloud model or stay strictly on-device. */
enum class AssistantEngineMode(val id: String) {
    CLOUD_WHEN_CONNECTED("cloud"),
    ON_DEVICE_ONLY("on_device"),
    ;

    companion object {
        fun fromId(rawId: String?): AssistantEngineMode =
            entries.firstOrNull { it.id == rawId } ?: CLOUD_WHEN_CONNECTED
    }
}

/** Non-secret AI preferences. API keys live separately in encrypted storage. */
data class CloudAiPreferences(
    val engineMode: AssistantEngineMode = AssistantEngineMode.CLOUD_WHEN_CONNECTED,
    val activeProvider: CloudAiProvider? = null,
    val openRouterModelId: String = CloudAiCatalog.OPENROUTER_GEMMA_4_31B_FREE_ID,
    val geminiModelId: String = CloudAiCatalog.GEMINI_HYDROGEN_ID,
    /**
     * When `true` (default), Gemini 4 Hydrogen (~20 RPD free tier) is reserved for explicit
     * one-off Deep Analysis and one-off Deep follow-ups rather than routine Pinch-to-Summarize.
     */
    val reserveGeminiForDeepAnalysis: Boolean = true,
)

/** Fully-resolved request target (provider + model + secret key). */
data class CloudAiTarget(
    val model: CloudAiModel,
    val apiKey: String,
) {
    val provider: CloudAiProvider get() = model.provider

    override fun toString(): String = "CloudAiTarget(model=${model.modelId}, apiKey=***)"
}
