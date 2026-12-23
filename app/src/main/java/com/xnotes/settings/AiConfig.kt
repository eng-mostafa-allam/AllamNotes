package com.xnotes.settings

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Easy presets for OpenAI-compatible chat-completion endpoints.
 * No API keys are ever hardcoded; users supply their own keys locally on-device.
 */
enum class AiProviderPreset(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val defaultSupportsVision: Boolean,
    val defaultMaxContextChars: Int,
) {
    GEMINI(
        id = "gemini",
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-3.8-flash",
        defaultSupportsVision = true,
        defaultMaxContextChars = 400_000,
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        defaultSupportsVision = false,
        defaultMaxContextChars = 80_000,
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "nvidia/nemotron-3.5-super-vl:free",
        defaultSupportsVision = true,
        defaultMaxContextChars = 240_000,
    ),
    DEEPSEEK(
        id = "deepseek",
        displayName = "DeepSeek",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        defaultSupportsVision = false,
        defaultMaxContextChars = 160_000,
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom",
        defaultBaseUrl = "",
        defaultModel = "",
        defaultSupportsVision = false,
        defaultMaxContextChars = 100_000,
    );

    companion object {
        fun fromId(id: String?): AiProviderPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CUSTOM
    }

    /** Curated clickable model suggestions for [AiApiEditDialog] so users never have to type Model IDs manually (Item 33). */
    fun suggestedModels(): List<AiModelSuggestion> = when (this) {
        GEMINI -> listOf(
            AiModelSuggestion("gemini-4-hydrogen", "Gemini 4 Hydrogen", supportsVision = true, roleHint = AiRoleHint.FAST, maxContextChars = 400_000),
            AiModelSuggestion("gemini-3.8-flash", "Gemini 3.8 Flash", supportsVision = true, roleHint = AiRoleHint.ANY, maxContextChars = 400_000),
            AiModelSuggestion("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", supportsVision = true, roleHint = AiRoleHint.FAST, maxContextChars = 400_000),
            AiModelSuggestion("gemma-4-31b-it", "Gemma 4 31B", supportsVision = true, roleHint = AiRoleHint.ANY, maxContextChars = 128_000),
        )
        GROQ -> listOf(
            AiModelSuggestion("qwen/qwen3.8-27b", "Groq Qwen 3.8 Vision", supportsVision = true, roleHint = AiRoleHint.FAST, maxContextChars = 80_000),
            AiModelSuggestion("openai/gpt-oss-120b", "Groq GPT-OSS 120B", supportsVision = false, roleHint = AiRoleHint.ANY, maxContextChars = 80_000),
        )
        OPENROUTER -> listOf(
            AiModelSuggestion("nvidia/nemotron-3-ultra-550b-a55b:free", "OpenRouter Nemotron 550B", supportsVision = false, roleHint = AiRoleHint.HEAVY, maxContextChars = 240_000),
            AiModelSuggestion("nvidia/nemotron-3.5-super-vl:free", "OpenRouter Nemotron VL", supportsVision = true, roleHint = AiRoleHint.HEAVY, maxContextChars = 240_000),
            AiModelSuggestion("openrouter/free", "OpenRouter Free", supportsVision = false, roleHint = AiRoleHint.ANY, maxContextChars = 120_000),
        )
        DEEPSEEK -> listOf(
            AiModelSuggestion("deepseek-chat", "DeepSeek Chat", supportsVision = false, roleHint = AiRoleHint.ANY, maxContextChars = 160_000),
            AiModelSuggestion("deepseek-reasoner", "DeepSeek Reasoner", supportsVision = false, roleHint = AiRoleHint.HEAVY, maxContextChars = 160_000),
        )
        CUSTOM -> emptyList()
    }
}

/** One clickable model preset shown inside [AiApiEditDialog] (Item 33). */
data class AiModelSuggestion(
    val model: String,
    val suggestedLabel: String,
    val supportsVision: Boolean,
    val roleHint: AiRoleHint,
    val maxContextChars: Int,
)

/** How configured AI APIs are executed when the user manually triggers AI features. */
enum class AiExecutionMode(val id: String) {
    /** Tries configured APIs in priority order if one fails or hits a rate limit. */
    FALLBACK("fallback"),

    /** First configured model proposes the output; second reviews and refines it. */
    TWO_MODEL_REVIEW("review");

    companion object {
        fun fromId(id: String?): AiExecutionMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FALLBACK
    }
}

/**
 * Optional lightweight task-role preference for an [AiApiConfig] (Item 30).
 * Keeps the single priority list simple while letting fast models run first for Auto-Organize
 * and Quick Ask AI, and heavy models run first for Study Summaries and Mind Maps — with all
 * remaining usable APIs staying in the automatic fallback chain.
 */
enum class AiRoleHint(val id: String) {
    /** General purpose (default; backward-compatible for older settings). */
    ANY("any"),

    /** Prioritized for quick tasks: Quick Ask AI and Folder Auto-Organize. */
    FAST("fast"),

    /** Prioritized for heavy synthesis tasks: Study Summaries and Mind Maps. */
    HEAVY("heavy");

    companion object {
        fun fromId(id: String?): AiRoleHint =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ANY
    }
}

/**
 * One locally stored BYOK API configuration for AllamNotes AI features (Auto-Organize,
 * Vision Markdown extraction, Quick Ask AI, Summaries, and Mind Maps).
 * Stored only in local app settings JSON on-device (excluded from settings backups).
 */
data class AiApiConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val preset: AiProviderPreset = AiProviderPreset.GEMINI,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    val supportsVision: Boolean = preset.defaultSupportsVision,
    val maxContextChars: Int = preset.defaultMaxContextChars,
    val roleHint: AiRoleHint = AiRoleHint.ANY,
) {
    val isUsable: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()

    /**
     * Conservative usable prompt character budget based on explicit config, preset, and model ID,
     * leaving safe headroom for system prompts and model output.
     */
    fun effectiveMaxContextChars(): Int {
        if (maxContextChars > 0 && maxContextChars != preset.defaultMaxContextChars) {
            return maxContextChars.coerceAtLeast(16_000)
        }
        val m = model.lowercase()
        val inferred = when {
            "gemini" in m -> 400_000
            "claude" in m -> 300_000
            "nemotron" in m -> 240_000
            "gpt-4.1" in m || "gpt-4o" in m || OPENAI_O_SERIES_REGEX.containsMatchIn(m) -> 240_000
            "deepseek" in m -> 160_000
            "gemma-4" in m -> 128_000
            "qwen" in m || "llama" in m || "mixtral" in m || "gemma" in m -> 80_000
            else -> maxContextChars.takeIf { it > 0 } ?: preset.defaultMaxContextChars
        }
        val bounded = if (preset == AiProviderPreset.CUSTOM) {
            inferred
        } else {
            inferred.coerceAtMost(preset.defaultMaxContextChars)
        }
        return bounded.coerceAtLeast(16_000)
    }

    /**
     * Conservative maximum `max_tokens` accepted by this model/provider endpoint so large study
     * requests (e.g., `EXAM_COMPREHENSIVE` requesting `11_000`) never trigger HTTP 400.
     */
    fun effectiveMaxOutputTokens(): Int {
        val m = model.lowercase()
        return when {
            "deepseek-chat" in m -> 8_192
            "deepseek-reasoner" in m -> 32_768
            preset == AiProviderPreset.GROQ -> 8_192
            "gemma" in m -> 8_192
            "llama-3" in m || "mixtral" in m -> 8_192
            "gemini" in m -> 32_768
            "nemotron" in m -> 16_384
            "claude" in m -> 16_384
            else -> 16_384
        }
    }

    fun maskedKey(): String {
        val k = apiKey.trim()
        if (k.length <= 4) return "••••"
        return "••••${k.takeLast(4)}"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("preset", preset.id)
        .put("base_url", baseUrl)
        .put("model", model)
        .put("api_key", apiKey)
        .put("supports_vision", supportsVision)
        .put("max_context_chars", maxContextChars)
        .put("role_hint", roleHint.id)

    companion object {
        private val OPENAI_O_SERIES_REGEX = Regex("""(?:^|[/:\-_])o[34](?:$|[/:\-_.\d])""")

        fun fromJson(o: JSONObject?): AiApiConfig? {
            if (o == null) return null
            val preset = AiProviderPreset.fromId(o.optString("preset"))
            val baseUrl = o.optString("base_url").trim()
            val model = o.optString("model").trim()
            val apiKey = o.optString("api_key").trim()
            val name = o.optString("name").trim().ifEmpty { preset.displayName }
            val id = o.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
            if (baseUrl.isEmpty() && model.isEmpty() && apiKey.isEmpty()) return null
            val supportsVision = if (o.has("supports_vision")) {
                o.optBoolean("supports_vision", preset.defaultSupportsVision)
            } else {
                preset.defaultSupportsVision
            }
            val maxContextChars = o.optInt("max_context_chars", preset.defaultMaxContextChars)
                .takeIf { it >= 8_000 } ?: preset.defaultMaxContextChars
            val roleHint = AiRoleHint.fromId(o.optString("role_hint"))
            return AiApiConfig(
                id = id,
                name = name,
                preset = preset,
                baseUrl = baseUrl,
                model = model,
                apiKey = apiKey,
                supportsVision = supportsVision,
                maxContextChars = maxContextChars,
                roleHint = roleHint,
            )
        }

        /**
         * Stable priority ordering by optional [preferred] role hint while keeping every config
         * in the list as automatic fallback:
         * - [AiRoleHint.FAST]: `FAST` first -> `ANY` -> `HEAVY`
         * - [AiRoleHint.HEAVY]: `HEAVY` first -> `ANY` -> `FAST`
         * - [AiRoleHint.ANY]: original user order unchanged.
         */
        fun prioritizedFor(configs: List<AiApiConfig>, preferred: AiRoleHint): List<AiApiConfig> {
            if (configs.size <= 1 || preferred == AiRoleHint.ANY) return configs
            return when (preferred) {
                AiRoleHint.FAST -> configs.sortedBy {
                    when (it.roleHint) {
                        AiRoleHint.FAST -> 0
                        AiRoleHint.ANY -> 1
                        AiRoleHint.HEAVY -> 2
                    }
                }
                AiRoleHint.HEAVY -> configs.sortedBy {
                    when (it.roleHint) {
                        AiRoleHint.HEAVY -> 0
                        AiRoleHint.ANY -> 1
                        AiRoleHint.FAST -> 2
                    }
                }
                AiRoleHint.ANY -> configs
            }
        }

        fun listFromJson(arr: JSONArray?): List<AiApiConfig> {
            if (arr == null) return emptyList()
            val out = ArrayList<AiApiConfig>(arr.length())
            for (i in 0 until arr.length()) {
                fromJson(arr.optJSONObject(i))?.let { out.add(it) }
            }
            return out
        }

        fun listToJson(list: List<AiApiConfig>): JSONArray = JSONArray().apply {
            list.forEach { put(it.toJson()) }
        }

        /**
         * Builds the curated, cleanly ordered recommended API list using ONLY the user's already-saved
         * API keys for Gemini, Groq, and OpenRouter (Item 33), without requesting or inventing missing keys,
         * while preserving any existing DeepSeek or Custom entries at the end.
         */
        fun buildRecommendedList(existing: List<AiApiConfig>): List<AiApiConfig> {
            val out = ArrayList<AiApiConfig>()

            fun keySource(preset: AiProviderPreset): AiApiConfig? =
                existing.firstOrNull { it.preset == preset && it.apiKey.isNotBlank() }

            keySource(AiProviderPreset.GEMINI)?.let { src ->
                val url = src.baseUrl.trim().ifEmpty { AiProviderPreset.GEMINI.defaultBaseUrl }
                val key = src.apiKey.trim()
                out.add(
                    AiApiConfig(
                        name = "Gemini 4 Hydrogen",
                        preset = AiProviderPreset.GEMINI,
                        baseUrl = url,
                        model = "gemini-4-hydrogen",
                        apiKey = key,
                        supportsVision = true,
                        maxContextChars = 400_000,
                        roleHint = AiRoleHint.FAST,
                    ),
                )
                out.add(
                    AiApiConfig(
                        name = "Gemini 3.8 Flash",
                        preset = AiProviderPreset.GEMINI,
                        baseUrl = url,
                        model = "gemini-3.8-flash",
                        apiKey = key,
                        supportsVision = true,
                        maxContextChars = 400_000,
                        roleHint = AiRoleHint.ANY,
                    ),
                )
                out.add(
                    AiApiConfig(
                        name = "Gemma 4 31B",
                        preset = AiProviderPreset.GEMINI,
                        baseUrl = url,
                        model = "gemma-4-31b-it",
                        apiKey = key,
                        supportsVision = true,
                        maxContextChars = 128_000,
                        roleHint = AiRoleHint.ANY,
                    ),
                )
            }

            keySource(AiProviderPreset.GROQ)?.let { src ->
                val url = src.baseUrl.trim().ifEmpty { AiProviderPreset.GROQ.defaultBaseUrl }
                val key = src.apiKey.trim()
                out.add(
                    AiApiConfig(
                        name = "Groq Qwen 3.8 Vision",
                        preset = AiProviderPreset.GROQ,
                        baseUrl = url,
                        model = "qwen/qwen3.8-27b",
                        apiKey = key,
                        supportsVision = true,
                        maxContextChars = 80_000,
                        roleHint = AiRoleHint.FAST,
                    ),
                )
                out.add(
                    AiApiConfig(
                        name = "Groq GPT-OSS 120B",
                        preset = AiProviderPreset.GROQ,
                        baseUrl = url,
                        model = "openai/gpt-oss-120b",
                        apiKey = key,
                        supportsVision = false,
                        maxContextChars = 80_000,
                        roleHint = AiRoleHint.ANY,
                    ),
                )
            }

            keySource(AiProviderPreset.OPENROUTER)?.let { src ->
                val url = src.baseUrl.trim().ifEmpty { AiProviderPreset.OPENROUTER.defaultBaseUrl }
                val key = src.apiKey.trim()
                out.add(
                    AiApiConfig(
                        name = "OpenRouter Nemotron 550B",
                        preset = AiProviderPreset.OPENROUTER,
                        baseUrl = url,
                        model = "nvidia/nemotron-3-ultra-550b-a55b:free",
                        apiKey = key,
                        supportsVision = false,
                        maxContextChars = 240_000,
                        roleHint = AiRoleHint.HEAVY,
                    ),
                )
                out.add(
                    AiApiConfig(
                        name = "OpenRouter Nemotron VL",
                        preset = AiProviderPreset.OPENROUTER,
                        baseUrl = url,
                        model = "nvidia/nemotron-3.5-super-vl:free",
                        apiKey = key,
                        supportsVision = true,
                        maxContextChars = 240_000,
                        roleHint = AiRoleHint.HEAVY,
                    ),
                )
            }

            // Preserve any existing DeepSeek or Custom configs untouched at the end.
            for (cfg in existing) {
                if (cfg.preset == AiProviderPreset.DEEPSEEK || cfg.preset == AiProviderPreset.CUSTOM) {
                    out.add(cfg)
                }
            }
            return out
        }

        fun hasRecommendedSeedKeys(existing: List<AiApiConfig>): Boolean =
            existing.any {
                it.apiKey.isNotBlank() && (
                    it.preset == AiProviderPreset.GEMINI ||
                        it.preset == AiProviderPreset.GROQ ||
                        it.preset == AiProviderPreset.OPENROUTER
                    )
            }
    }
}
