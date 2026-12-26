package com.agent.mobile.data.storage

import com.agent.mobile.agent.MemoryStore
import com.agent.mobile.agent.TextFileStore
import com.agent.mobile.data.model.PromptTemplate
import com.agent.mobile.data.model.ProviderType
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Settings in a file, for a new phone or a reinstall. The file is readable text, so it never holds
 * secrets: no API keys, bridge token, Telegram data or custom server addresses. It also holds
 * nothing that decides what the agent may do (security mode, allowed commands, unattended mode,
 * phone control, accepted terms): a file from somebody else must not be able to loosen that.
 */
class SettingsBackup(
    private val prefs: PreferenceManager,
    private val memory: MemoryStore,
    private val persona: TextFileStore
) {
    /** What a file contains, already checked. A null part is missing or empty in the file and stays as it is. */
    data class Content(
        val provider: ProviderType? = null,
        val models: Map<ProviderType, String> = emptyMap(),
        val maxSteps: Int? = null,
        val approvalTimeoutMinutes: Int? = null,
        val heartbeatIntervalMinutes: Long? = null,
        val heartbeatChecklist: String? = null,
        val prompts: List<PromptTemplate>? = null,
        val persona: String? = null,
        val memory: List<String>? = null,
        val blockedCommands: List<String>? = null
    ) {
        /** One line per part, for the question before restoring. */
        fun summary(): List<String> = buildList {
            provider?.let { add("AI provider: ${it.displayName}" + (models[it]?.let { m -> " ($m)" } ?: "")) }
            if (maxSteps != null) add("Step limit: $maxSteps")
            if (approvalTimeoutMinutes != null) add("Approval timeout: $approvalTimeoutMinutes min")
            if (heartbeatChecklist != null || heartbeatIntervalMinutes != null) add("Heartbeat checklist and interval")
            prompts?.let { add("Saved prompts: ${it.size}") }
            if (persona != null) add("Persona and standing instructions")
            memory?.let { add("Memory entries: ${it.size}") }
            blockedCommands?.let { add("Blocked commands: ${it.size} (added to yours)") }
        }
    }

    fun export(now: Long = System.currentTimeMillis()): String {
        val config = prefs.loadModelConfig()
        val models = JSONObject()
        ProviderType.entries.forEach { p ->
            val model = if (p == config.provider) config.modelName else prefs.loadProviderProfile(p).modelName
            if (model.isNotBlank() && model != p.defaultModel) models.put(p.name, model)
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("created_at", now)
            .put("provider", config.provider.name)
            .put("models", models)
            .put("max_steps", prefs.loadMaxSteps())
            .put("approval_timeout_minutes", (prefs.loadApprovalTimeoutMs() / 60_000L).toInt())
            .put("heartbeat_interval_minutes", prefs.loadHeartbeatIntervalMinutes())
            .put("heartbeat_checklist", prefs.loadHeartbeatChecklist())
            .put("prompts", PromptTemplate.toJson(prefs.loadPromptTemplates()))
            .put("persona", persona.read())
            .put("memory", JSONArray(memory.entries()))
            .put("blocked_commands", JSONArray(prefs.loadBlacklist()))
            .toString(2)
    }

    /** Writes [content] over the current settings. API keys stay as they are on this device. */
    fun restore(content: Content) {
        content.models.forEach { (p, model) ->
            val current = prefs.loadProviderProfile(p)
            prefs.saveProviderProfile(p, current.apiKey, current.baseUrl, model)
        }
        val config = prefs.loadModelConfig()
        val provider = content.provider ?: config.provider
        val profile = prefs.loadProviderProfile(provider)
        val sameAsFallback = config.fallbackProvider == provider
        prefs.saveModelConfig(
            config.copy(
                provider = provider,
                modelName = content.models[provider] ?: if (provider == config.provider) config.modelName else profile.modelName,
                apiKey = if (provider == config.provider) config.apiKey else profile.apiKey,
                baseUrl = if (provider == config.provider) config.baseUrl else profile.baseUrl,
                fallbackProvider = if (sameAsFallback) null else config.fallbackProvider,
                fallbackModelName = if (sameAsFallback) "" else config.fallbackModelName,
                fallbackApiKey = if (sameAsFallback) "" else config.fallbackApiKey,
                fallbackBaseUrl = if (sameAsFallback) "" else config.fallbackBaseUrl
            )
        )
        content.maxSteps?.let { prefs.saveMaxSteps(it) }
        content.approvalTimeoutMinutes?.let { prefs.saveApprovalTimeoutMinutes(it) }
        content.heartbeatIntervalMinutes?.let { prefs.saveHeartbeatIntervalMinutes(it) }
        content.heartbeatChecklist?.let { prefs.saveHeartbeatChecklist(it) }
        content.prompts?.let { prefs.savePromptTemplates(it) }
        content.persona?.let { persona.write(it) }
        content.memory?.let { memory.replaceAll(it.joinToString("\n")) }
        content.blockedCommands?.let { prefs.saveBlacklist((prefs.loadBlacklist() + it).distinct()) }
    }

    companion object {
        private const val FORMAT = "amc-settings"
        private const val VERSION = 1
        const val MAX_FILE_CHARS = 1_000_000
        const val FILE_NAME = "amc-settings.json"

        /** Reads a settings file; null when it is not one. Unknown and unusable parts are left out. */
        fun parse(text: String): Content? {
            if (text.length > MAX_FILE_CHARS) return null
            val root = try {
                JSONObject(text)
            } catch (e: JSONException) {
                return null
            }
            if (root.optString("format") != FORMAT || root.optInt("version", 0) !in 1..VERSION) return null
            val models = root.optJSONObject("models")
            return Content(
                provider = ProviderType.entries.firstOrNull { it.name == root.optString("provider") },
                models = ProviderType.entries.mapNotNull { p ->
                    val model = models?.optString(p.name).orEmpty().trim()
                    if (model.isEmpty() || model.length > 200 || model.any { it.isWhitespace() }) null else p to model
                }.toMap(),
                maxSteps = root.optInt("max_steps", 0).takeIf { it in PreferenceManager.MIN_MAX_STEPS..PreferenceManager.MAX_MAX_STEPS },
                approvalTimeoutMinutes = root.optInt("approval_timeout_minutes", 0).takeIf { it in 1..60 },
                heartbeatIntervalMinutes = root.optLong("heartbeat_interval_minutes", 0L).takeIf { it in 15L..10_080L },
                heartbeatChecklist = root.optString("heartbeat_checklist").trim().take(8_000).ifEmpty { null },
                prompts = PromptTemplate.fromJson(root.optJSONArray("prompts")).ifEmpty { null },
                persona = root.optString("persona").trim().ifEmpty { null },
                memory = strings(root.optJSONArray("memory"), 2_000),
                blockedCommands = strings(root.optJSONArray("blocked_commands"), 500)
            )
        }

        private fun strings(array: JSONArray?, maxChars: Int): List<String>? =
            (0 until minOf(array?.length() ?: 0, 500))
                .map { array!!.optString(it).replace(Regex("\\s+"), " ").trim().take(maxChars) }
                .filter { it.isNotEmpty() }
                .ifEmpty { null }
    }
}
