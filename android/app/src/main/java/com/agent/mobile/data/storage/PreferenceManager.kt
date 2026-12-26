package com.agent.mobile.data.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.SecurityPreset
import com.agent.mobile.data.model.ProviderType
import java.security.GeneralSecurityException

class PreferenceManager(
    private val context: Context,
    prefsOverride: SharedPreferences? = null
) {

    /** Context window of the on-device model as set up by AMC (tokens); the smallest supported one if unknown. */
    fun loadLocalContextTokens(): Int {
        val store = com.agent.mobile.local.LocalSetupStore(
            context.getSharedPreferences(com.agent.mobile.local.LocalSetupStore.PREFS_NAME, Context.MODE_PRIVATE)
        )
        return store.load().ctx.takeIf { it > 0 } ?: com.agent.mobile.local.LocalModelCatalog.MIN_CTX
    }

    private val prefs: SharedPreferences = prefsOverride ?: try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            context,
            "amc_encrypted_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: GeneralSecurityException) {
        Log.e(TAG, "Android Keystore is inaccessible or secure storage could not be initialized: ${e.message}", e)
        throw IllegalStateException("Secure storage is unavailable. Unlock the device and try again. Credentials were not saved.", e)
    } catch (e: IllegalStateException) {
        Log.e(TAG, "Keystore or secure preferences in illegal state: ${e.message}", e)
        throw IllegalStateException("Secure storage is unavailable. Unlock the device and try again. Credentials were not saved.", e)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize encrypted preferences: ${e.message}", e)
        throw IllegalStateException("Secure storage is unavailable. Unlock the device and try again. Credentials were not saved.", e)
    }

    companion object {
        private const val TAG = "PreferenceManager"
        private const val KEY_PROVIDER = "key_provider"
        private const val KEY_MODEL = "key_model"
        private const val KEY_API_KEY = "key_api_key"
        private const val KEY_BASE_URL = "key_base_url"
        private const val KEY_API_KEY_PREFIX = "pref_api_key_"
        private const val KEY_BASE_URL_PREFIX = "pref_base_url_"
        private const val KEY_MODEL_PREFIX = "pref_model_"
        private const val KEY_FALLBACK_PROVIDER = "key_fallback_provider"
        private const val KEY_FALLBACK_MODEL = "key_fallback_model"
        private const val KEY_FALLBACK_API_KEY = "key_fallback_api_key"
        private const val KEY_FALLBACK_BASE_URL = "key_fallback_base_url"
        private const val KEY_SECURITY_PRESET = "key_security_preset"
        private const val KEY_LEGACY_EXEC_MODE = "key_exec_mode"
        private const val KEY_AUTH_TOKEN = "key_auth_token"
        private const val KEY_WHITELIST = "key_whitelist"
        private const val KEY_PROMPT_TEMPLATES = "key_prompt_templates"
        private const val KEY_BLACKLIST = "key_blacklist"
        private const val KEY_STRICT_MODE = "key_strict_mode"
        private const val KEY_ACTIVE_SESSION_ID = "key_active_session_id"
        private const val KEY_HAS_COMPLETED_TUTORIAL = "key_has_completed_tutorial"
        private const val KEY_MAX_STEPS = "key_agent_max_steps"
        private const val KEY_HEARTBEAT_ENABLED = "key_heartbeat_enabled"
        private const val KEY_HEARTBEAT_INTERVAL_MIN = "key_heartbeat_interval_min"
        private const val KEY_HEARTBEAT_CHECKLIST = "key_heartbeat_checklist"
        private const val KEY_ACCEPTED_LEGAL_VERSION = "key_accepted_legal_version"
        private const val KEY_ACCEPTED_LEGAL_AT = "key_accepted_legal_at"
        private const val KEY_TELEGRAM_BOT_TOKEN = "key_telegram_bot_token"
        private const val KEY_TELEGRAM_ENABLED = "key_telegram_enabled"
        private const val KEY_TELEGRAM_DELIVERY = "telegram_delivery"
        private const val KEY_TELEGRAM_STATE = "key_telegram_state"
        private const val KEY_PHONE_BLOCKLIST = "key_phone_blocklist"
        private const val KEY_PHONE_ALLOWED = "key_phone_allowed"
        private const val KEY_PHONE_REMOTE = "key_phone_control_remote"
        private const val KEY_APPROVAL_TIMEOUT_MIN = "approval_timeout_minutes"
        const val DEFAULT_APPROVAL_TIMEOUT_MIN = 10
        private const val KEY_PHONE_BACKGROUND = "key_phone_control_background"
        private const val KEY_NOTIFICATION_TRIGGERS = "key_notification_triggers"
        private const val LEGACY_PRESET_TURBO = "TURBO"
        private const val KEY_UNATTENDED_CONSENT = "key_unattended_consent_version"
        private const val KEY_UNATTENDED_CONSENT_AT = "key_unattended_consent_at"
        private const val KEY_UNATTENDED_SETTINGS = "key_unattended_settings"
        private const val KEY_AUDIT_RETENTION_DAYS = "key_audit_retention_days"
        private const val KEY_DAILY_REPORT = "key_daily_report"
        val AUDIT_RETENTION_CHOICES = listOf(30, 90, 365)

        const val DEFAULT_MAX_STEPS = 30
        const val MIN_MAX_STEPS = 5
        const val MAX_MAX_STEPS = 100
        const val DEFAULT_HEARTBEAT_INTERVAL_MIN = 60L
    }

    data class ProviderProfile(
        val apiKey: String,
        val baseUrl: String,
        val modelName: String
    )

    init {
        migrateOldPrefs(context)
    }

    private fun migrateOldPrefs(context: Context) {
        try {
            val oldPrefs = context.getSharedPreferences("amc_secure_prefs", Context.MODE_PRIVATE)
            if (oldPrefs.all.isNotEmpty() && prefs !== oldPrefs) {
                val editor = prefs.edit()
                oldPrefs.all.forEach { (key, value) ->
                    when (value) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                    }
                }
                editor.apply()
                oldPrefs.edit().clear().apply()
            }
        } catch (e: Exception) {
            // Ignore migration failure if old prefs inaccessible
        }
    }

    fun saveProviderProfile(provider: ProviderType, apiKey: String, baseUrl: String, modelName: String) {
        prefs.edit().apply {
            putString("${KEY_API_KEY_PREFIX}${provider.name}", apiKey)
            putString("${KEY_BASE_URL_PREFIX}${provider.name}", baseUrl)
            putString("${KEY_MODEL_PREFIX}${provider.name}", modelName)
            apply()
        }
    }

    fun loadProviderProfile(provider: ProviderType): ProviderProfile {
        val apiKey = prefs.getString("${KEY_API_KEY_PREFIX}${provider.name}", "") ?: ""
        val baseUrl = prefs.getString("${KEY_BASE_URL_PREFIX}${provider.name}", provider.defaultBaseUrl) ?: provider.defaultBaseUrl
        var model = prefs.getString("${KEY_MODEL_PREFIX}${provider.name}", provider.defaultModel) ?: provider.defaultModel
        // Migrate deprecated defaults
        if (provider == ProviderType.GEMINI && model == "gemini-2.0-flash") {
            model = provider.defaultModel
        } else if (provider == ProviderType.CLAUDE && model == "claude-3-7-sonnet-20250219") {
            model = provider.defaultModel
        }
        return ProviderProfile(apiKey = apiKey, baseUrl = baseUrl, modelName = model)
    }

    fun saveModelConfig(config: ModelConfig) {
        saveProviderProfile(config.provider, config.apiKey, config.baseUrl, config.modelName)
        prefs.edit().apply {
            putString(KEY_PROVIDER, config.provider.name)
            putString(KEY_MODEL, config.modelName)
            putString(KEY_API_KEY, config.apiKey)
            putString(KEY_BASE_URL, config.baseUrl)
            putString(KEY_FALLBACK_PROVIDER, config.fallbackProvider?.name ?: "")
            putString(KEY_FALLBACK_MODEL, config.fallbackModelName)
            putString(KEY_FALLBACK_API_KEY, config.fallbackApiKey)
            putString(KEY_FALLBACK_BASE_URL, config.fallbackBaseUrl)
            apply()
        }
    }

    fun loadModelConfig(): ModelConfig {
        val providerName = prefs.getString(KEY_PROVIDER, ProviderType.GEMINI.name) ?: ProviderType.GEMINI.name
        val provider = try {
            ProviderType.valueOf(providerName)
        } catch (e: Exception) {
            ProviderType.GEMINI
        }
        val profile = loadProviderProfile(provider)
        var effectiveBaseUrl = profile.baseUrl
        var effectiveModelName = profile.modelName
        val legacyProvider = prefs.getString(KEY_PROVIDER, "")
        if (legacyProvider == provider.name) {
            val legacyBaseUrl = prefs.getString(KEY_BASE_URL, "") ?: ""
            if (legacyBaseUrl.isNotEmpty() && !prefs.contains("${KEY_BASE_URL_PREFIX}${provider.name}")) {
                effectiveBaseUrl = legacyBaseUrl
            }
            val legacyModel = prefs.getString(KEY_MODEL, "") ?: ""
            if (legacyModel.isNotEmpty() && !prefs.contains("${KEY_MODEL_PREFIX}${provider.name}")) {
                effectiveModelName = legacyModel
            }
        }
        val effectiveApiKey = profile.apiKey.ifEmpty {
            val legacyKey = prefs.getString(KEY_API_KEY, "") ?: ""
            if (legacyKey.isNotEmpty() && legacyProvider == provider.name) {
                saveProviderProfile(provider, legacyKey, effectiveBaseUrl, effectiveModelName)
                legacyKey
            } else ""
        }

        val fallbackProviderName = prefs.getString(KEY_FALLBACK_PROVIDER, "") ?: ""
        val fallbackProvider = if (fallbackProviderName.isNotEmpty()) {
            try { ProviderType.valueOf(fallbackProviderName) } catch (e: Exception) { null }
        } else null
        val fallbackModelName = prefs.getString(KEY_FALLBACK_MODEL, "") ?: ""
        val fallbackApiKey = prefs.getString(KEY_FALLBACK_API_KEY, "") ?: ""
        val fallbackBaseUrl = prefs.getString(KEY_FALLBACK_BASE_URL, "") ?: ""

        return ModelConfig(
            provider = provider,
            modelName = effectiveModelName,
            apiKey = effectiveApiKey,
            baseUrl = effectiveBaseUrl,
            fallbackProvider = fallbackProvider,
            fallbackModelName = fallbackModelName,
            fallbackApiKey = fallbackApiKey,
            fallbackBaseUrl = fallbackBaseUrl
        )
    }

    fun saveSecurityPreset(preset: SecurityPreset) {
        prefs.edit().putString(KEY_SECURITY_PRESET, preset.name).apply()
    }

    fun loadSecurityPreset(): SecurityPreset {
        val presetName = prefs.getString(KEY_SECURITY_PRESET, null)
        if (presetName == LEGACY_PRESET_TURBO) {
            // "Unattended (Turbo)" became part of Autonomous. Who had accepted that nothing asks
            // there does not have to confirm it again.
            if (loadUnattendedConsentVersion() == 1) {
                saveUnattendedConsent(com.agent.mobile.unattended.UnattendedPolicy.CONSENT_VERSION)
            }
            saveSecurityPreset(SecurityPreset.AUTONOMOUS)
            return SecurityPreset.AUTONOMOUS
        }
        if (presetName != null) {
            return try {
                SecurityPreset.valueOf(presetName)
            } catch (e: Exception) {
                SecurityPreset.AUTONOMOUS
            }
        }
        val legacyMode = prefs.getString(KEY_LEGACY_EXEC_MODE, null)
        if (legacyMode != null) {
            val migrated = if (legacyMode == "AUTOPILOT") SecurityPreset.AUTONOMOUS else SecurityPreset.DEFAULT
            saveSecurityPreset(migrated)
            prefs.edit().remove(KEY_LEGACY_EXEC_MODE).apply()
            return migrated
        }
        return SecurityPreset.AUTONOMOUS
    }

    fun saveAuthToken(token: String) {
        prefs.edit().putString(KEY_AUTH_TOKEN, token).apply()
    }

    fun loadAuthToken(): String {
        return prefs.getString(KEY_AUTH_TOKEN, "") ?: ""
    }

    fun saveWhitelist(patterns: List<String>) {
        prefs.edit().putString(KEY_WHITELIST, patterns.joinToString("\n")).apply()
    }

    fun loadWhitelist(): List<String> {
        val raw = prefs.getString(KEY_WHITELIST, "") ?: ""
        return if (raw.isBlank()) emptyList() else raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Prompts the user saved for the quick action bar. */
    fun savePromptTemplates(templates: List<com.agent.mobile.data.model.PromptTemplate>) {
        prefs.edit().putString(KEY_PROMPT_TEMPLATES, com.agent.mobile.data.model.PromptTemplate.toJson(templates).toString()).apply()
    }

    fun loadPromptTemplates(): List<com.agent.mobile.data.model.PromptTemplate> =
        com.agent.mobile.data.model.PromptTemplate.parse(prefs.getString(KEY_PROMPT_TEMPLATES, null))

    fun saveBlacklist(patterns: List<String>) {
        prefs.edit().putString(KEY_BLACKLIST, patterns.joinToString("\n")).apply()
    }

    fun loadBlacklist(): List<String> {
        val raw = prefs.getString(KEY_BLACKLIST, "") ?: ""
        return if (raw.isBlank()) emptyList() else raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun saveStrictMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRICT_MODE, enabled).apply()
    }

    fun loadStrictMode(): Boolean {
        return prefs.getBoolean(KEY_STRICT_MODE, false)
    }

    fun saveActiveSessionId(sessionId: String) {
        prefs.edit().putString(KEY_ACTIVE_SESSION_ID, sessionId).apply()
    }

    fun loadActiveSessionId(): String? {
        return prefs.getString(KEY_ACTIVE_SESSION_ID, null)
    }

    fun hasCompletedTutorial(): Boolean {
        return prefs.getBoolean(KEY_HAS_COMPLETED_TUTORIAL, false)
    }

    fun setTutorialCompleted(completed: Boolean = true) {
        prefs.edit().putBoolean(KEY_HAS_COMPLETED_TUTORIAL, completed).apply()
    }

    // --- Autonomy ---------------------------------------------------------------------------

    fun saveMaxSteps(steps: Int) {
        prefs.edit().putInt(KEY_MAX_STEPS, steps.coerceIn(MIN_MAX_STEPS, MAX_MAX_STEPS)).apply()
    }

    fun loadMaxSteps(): Int =
        prefs.getInt(KEY_MAX_STEPS, DEFAULT_MAX_STEPS).coerceIn(MIN_MAX_STEPS, MAX_MAX_STEPS)

    fun saveHeartbeatEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HEARTBEAT_ENABLED, enabled).apply()
    }

    fun loadHeartbeatEnabled(): Boolean = prefs.getBoolean(KEY_HEARTBEAT_ENABLED, false)

    fun saveHeartbeatIntervalMinutes(minutes: Long) {
        prefs.edit().putLong(KEY_HEARTBEAT_INTERVAL_MIN, minutes.coerceAtLeast(15L)).apply()
    }

    fun loadHeartbeatIntervalMinutes(): Long =
        prefs.getLong(KEY_HEARTBEAT_INTERVAL_MIN, DEFAULT_HEARTBEAT_INTERVAL_MIN).coerceAtLeast(15L)

    fun saveHeartbeatChecklist(checklist: String) {
        prefs.edit().putString(KEY_HEARTBEAT_CHECKLIST, checklist).apply()
    }

    fun loadHeartbeatChecklist(): String =
        prefs.getString(KEY_HEARTBEAT_CHECKLIST, null) ?: com.agent.mobile.agent.AgentPrompts.DEFAULT_HEARTBEAT_CHECKLIST

    // --- Messaging channels (Telegram) ---------------------------------------------------------

    fun saveTelegramBotToken(token: String) {
        prefs.edit().putString(KEY_TELEGRAM_BOT_TOKEN, token.trim()).apply()
    }

    fun loadTelegramBotToken(): String = prefs.getString(KEY_TELEGRAM_BOT_TOKEN, "") ?: ""

    fun saveTelegramEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TELEGRAM_ENABLED, enabled).apply()
    }

    fun loadTelegramEnabled(): Boolean = prefs.getBoolean(KEY_TELEGRAM_ENABLED, false)

    /**
     * Also send background results, agent notifications and approval questions of background runs
     * to the paired Telegram accounts (off by default: content then passes through Telegram).
     */
    fun saveTelegramDelivery(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TELEGRAM_DELIVERY, enabled).apply()
    }

    fun loadTelegramDelivery(): Boolean = prefs.getBoolean(KEY_TELEGRAM_DELIVERY, false)

    /** Paired accounts, sessions and update offset of the Telegram channel, as JSON. */
    fun saveTelegramState(json: String) {
        prefs.edit().putString(KEY_TELEGRAM_STATE, json).apply()
    }

    fun loadTelegramState(): String? = prefs.getString(KEY_TELEGRAM_STATE, null)

    // --- Phone control ------------------------------------------------------------------------

    /** Apps the agent may not operate. Defaults to [PackageBlocklist.DEFAULT_ENTRIES] until edited. */
    fun loadPhoneBlocklist(): com.agent.mobile.phone.PackageBlocklist {
        val stored = prefs.getString(KEY_PHONE_BLOCKLIST, null)
        val entries = if (stored == null) com.agent.mobile.phone.PackageBlocklist.DEFAULT_ENTRIES
        else com.agent.mobile.phone.PackageBlocklist.parseEntries(stored)
        val allowed = prefs.getString(KEY_PHONE_ALLOWED, "").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return com.agent.mobile.phone.PackageBlocklist(entries, allowed)
    }

    fun savePhoneBlocklist(list: com.agent.mobile.phone.PackageBlocklist) {
        prefs.edit()
            .putString(KEY_PHONE_BLOCKLIST, list.entries.joinToString("\n"))
            .putString(KEY_PHONE_ALLOWED, list.allowed.sorted().joinToString("\n"))
            .apply()
    }

    /** Screen control in Telegram conversations. Off by default; when on, every action asks. */
    fun loadPhoneControlRemote(): Boolean = prefs.getBoolean(KEY_PHONE_REMOTE, false)

    /** How long an interactive approval waits for an answer before it counts as rejected (1–60 min). */
    fun loadApprovalTimeoutMs(): Long = prefs.getInt(KEY_APPROVAL_TIMEOUT_MIN, DEFAULT_APPROVAL_TIMEOUT_MIN).coerceIn(1, 60) * 60_000L

    fun saveApprovalTimeoutMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_APPROVAL_TIMEOUT_MIN, minutes.coerceIn(1, 60)).apply()
    }

    fun savePhoneControlRemote(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PHONE_REMOTE, enabled).apply()
    }

    /** Screen control in scheduled/background runs. Off by default. */
    fun loadPhoneControlBackground(): Boolean = prefs.getBoolean(KEY_PHONE_BACKGROUND, false)

    fun savePhoneControlBackground(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PHONE_BACKGROUND, enabled).apply()
    }

    fun loadNotificationTriggers(): List<com.agent.mobile.phone.NotificationTrigger> =
        com.agent.mobile.phone.NotificationTriggers.parse(prefs.getString(KEY_NOTIFICATION_TRIGGERS, null))

    fun saveNotificationTriggers(triggers: List<com.agent.mobile.phone.NotificationTrigger>) {
        prefs.edit().putString(KEY_NOTIFICATION_TRIGGERS, com.agent.mobile.phone.NotificationTriggers.serialize(triggers)).apply()
    }

    // --- Autonomous rules (package unattended) -------------------------------------------------

    /** Version of the confirmation "Autonomous never asks" the user accepted (0: never). */
    fun loadUnattendedConsentVersion(): Int = prefs.getInt(KEY_UNATTENDED_CONSENT, 0)

    fun saveUnattendedConsent(version: Int) {
        prefs.edit().putInt(KEY_UNATTENDED_CONSENT, version).putLong(KEY_UNATTENDED_CONSENT_AT, System.currentTimeMillis()).apply()
    }

    fun loadUnattendedSettings(): com.agent.mobile.unattended.UnattendedSettings =
        com.agent.mobile.unattended.UnattendedSettings.fromJson(prefs.getString(KEY_UNATTENDED_SETTINGS, null))

    fun saveUnattendedSettings(settings: com.agent.mobile.unattended.UnattendedSettings) {
        prefs.edit().putString(KEY_UNATTENDED_SETTINGS, settings.toJson()).apply()
    }

    /** Whether the user confirmed once that Autonomous acts without asking. */
    fun isAutonomyConfirmed(): Boolean =
        loadUnattendedConsentVersion() >= com.agent.mobile.unattended.UnattendedPolicy.CONSENT_VERSION

    /**
     * True while nothing asks: the Autonomous preset after its one-time confirmation. Without the
     * confirmation Autonomous behaves like Balanced (sensitive actions ask).
     */
    fun isUnattendedActive(): Boolean = loadSecurityPreset() == SecurityPreset.AUTONOMOUS && isAutonomyConfirmed()

    /** The block list the phone tools apply right now: with the floor of the Autonomous rules while nothing asks. */
    fun loadEffectivePhoneBlocklist(): com.agent.mobile.phone.PackageBlocklist {
        val raw = loadPhoneBlocklist()
        return if (isUnattendedActive()) com.agent.mobile.unattended.SecurityFloor.blocklist(raw) else raw
    }

    // --- Audit log ----------------------------------------------------------------------------

    fun loadAuditRetentionDays(): Int =
        prefs.getInt(KEY_AUDIT_RETENTION_DAYS, com.agent.mobile.audit.AuditLogger.DEFAULT_RETENTION_DAYS).let { d ->
            if (d in AUDIT_RETENTION_CHOICES) d else com.agent.mobile.audit.AuditLogger.DEFAULT_RETENTION_DAYS
        }

    fun saveAuditRetentionDays(days: Int) {
        prefs.edit().putInt(KEY_AUDIT_RETENTION_DAYS, days).apply()
    }

    /** Daily summary of all runs (notification, and Telegram when delivery is on). Off by default. */
    fun loadDailyReport(): Boolean = prefs.getBoolean(KEY_DAILY_REPORT, false)

    fun saveDailyReport(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DAILY_REPORT, enabled).apply()
    }

    // --- Legal consent ------------------------------------------------------------------------

    /** Records acceptance of the terms/privacy notice in [version], with a timestamp. */
    fun saveAcceptedLegalVersion(version: Int) {
        prefs.edit()
            .putInt(KEY_ACCEPTED_LEGAL_VERSION, version)
            .putLong(KEY_ACCEPTED_LEGAL_AT, System.currentTimeMillis())
            .apply()
    }

    fun loadAcceptedLegalVersion(): Int = prefs.getInt(KEY_ACCEPTED_LEGAL_VERSION, 0)

    fun loadAcceptedLegalAt(): Long = prefs.getLong(KEY_ACCEPTED_LEGAL_AT, 0L)
}
