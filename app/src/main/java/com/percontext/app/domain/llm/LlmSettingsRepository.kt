package com.percontext.app.domain.llm

import kotlinx.coroutines.flow.Flow

data class LlmSettings(
    val providerId: String = LlmProviderPresets.deepSeek.id,
    val hasApiKey: Boolean = false,
    val baseUrl: String = "",
    val model: String = "",
)

class LlmConnection(val settings: LlmSettings, apiKey: String?) {
    val apiKey = apiKey?.takeIf { settings.hasApiKey && it.isNotBlank() }
    val preset = LlmProviderPresets.find(settings.providerId)
        ?: throw LlmConfigurationException("Unknown LLM provider")
    val configuration = if (preset.id == LlmProviderPresets.custom.id) {
        try {
            validateCustomLlmConfiguration(settings.baseUrl, settings.model)
        } catch (_: IllegalArgumentException) {
            throw LlmConfigurationException("Invalid custom model configuration")
        }
    } else {
        CustomLlmConfiguration(preset.baseUrl, preset.defaultModel)
    }
}

interface LlmSettingsRepository {
    val settings: Flow<LlmSettings>

    suspend fun current(): LlmSettings

    suspend fun connection(): LlmConnection

    suspend fun save(providerId: String, apiKey: String?, baseUrl: String = "", model: String = "")

    suspend fun apiKey(providerId: String): String?

    suspend fun clearApiKey(providerId: String)
}
