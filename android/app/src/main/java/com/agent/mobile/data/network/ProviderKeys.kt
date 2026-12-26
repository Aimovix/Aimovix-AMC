package com.agent.mobile.data.network

import com.agent.mobile.data.model.ProviderType

/** Where a provider hands out API keys, and which provider a pasted key belongs to. */
object ProviderKeys {

    /** The provider's own page for creating a key, or null when it needs none. */
    fun keyPageUrl(provider: ProviderType): String? = when (provider) {
        ProviderType.GEMINI -> "https://aistudio.google.com/apikey"
        ProviderType.OPENAI -> "https://platform.openai.com/api-keys"
        ProviderType.CLAUDE -> "https://platform.claude.com/settings/keys"
        ProviderType.GROQ -> "https://console.groq.com/keys"
        ProviderType.OPENROUTER -> "https://openrouter.ai/keys"
        ProviderType.LOCAL -> null
    }

    /** The provider whose key format [key] clearly has, or null when the format says nothing. */
    fun detect(key: String): ProviderType? = when {
        key.startsWith("sk-ant-") -> ProviderType.CLAUDE
        key.startsWith("sk-or-") -> ProviderType.OPENROUTER
        key.startsWith("sk-proj-") || key.startsWith("sk-svcacct-") -> ProviderType.OPENAI
        key.startsWith("gsk_") -> ProviderType.GROQ
        key.startsWith("AIza") -> ProviderType.GEMINI
        else -> null
    }

    /** A key as it is often pasted: with line breaks, quotes or a leading "Bearer". */
    fun clean(raw: String): String = raw.trim()
        .trim('"', '\'', '`')
        .replace(Regex("^bearer\\s+", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+"), "")

    /** True when [provider] cannot answer yet because its key is missing. */
    fun isMissing(provider: ProviderType, key: String): Boolean = provider != ProviderType.LOCAL && key.isBlank()
}
