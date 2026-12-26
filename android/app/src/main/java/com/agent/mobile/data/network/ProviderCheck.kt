package com.agent.mobile.data.network

import com.agent.mobile.agent.AgentTools
import com.agent.mobile.data.model.ChatMessage
import com.agent.mobile.data.model.MessageRole
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * "Does my AI provider work?" in one tap. Lists the models the key may use (free of charge) and then
 * sends one tiny real request, because only that shows a used-up credit or a model that is not
 * available. Every outcome is one plain sentence that says what to do next.
 */
class ProviderCheck(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val llm: LlmClient = LlmClient(),
    private val requestTimeoutMs: Long = 45_000L
) {
    enum class Outcome { OK, NO_KEY, OTHER_PROVIDER, WRONG_KEY, NOT_ALLOWED, NO_CREDIT, RATE_LIMIT, UNKNOWN_MODEL, OFFLINE, PROVIDER_DOWN, OTHER }

    /** [models] holds the chat models the key may use, when the provider listed them. */
    data class Result(
        val outcome: Outcome,
        val message: String,
        val models: List<String> = emptyList(),
        val suggestedProvider: ProviderType? = null
    ) {
        val ok: Boolean get() = outcome == Outcome.OK
        /** The key itself was accepted, so keeping it makes sense even though a request fails right now. */
        val keyAccepted: Boolean get() = outcome in setOf(Outcome.OK, Outcome.NO_CREDIT, Outcome.RATE_LIMIT, Outcome.UNKNOWN_MODEL)
    }

    suspend fun check(config: ModelConfig): Result {
        val name = config.provider.displayName
        if (ProviderKeys.isMissing(config.provider, config.apiKey)) {
            return Result(Outcome.NO_KEY, "Enter an API key for $name first.")
        }
        if (config.apiKey.any { it !in '!'..'~' }) {
            return Result(Outcome.WRONG_KEY, "The key contains characters that do not belong in a key. Copy it again in full.")
        }
        // Never send a key to a provider it does not belong to. Own servers may use any key format.
        val owner = ProviderKeys.detect(config.apiKey)
        if (owner != null && owner != config.provider && config.provider != ProviderType.LOCAL &&
            config.baseUrl.trimEnd('/') == config.provider.defaultBaseUrl
        ) {
            return Result(
                Outcome.OTHER_PROVIDER,
                "This looks like a key for ${owner.displayName}, not for $name. Nothing was sent.",
                suggestedProvider = owner
            )
        }

        var models = emptyList<String>()
        try {
            models = listModels(config)
        } catch (e: HttpFailure) {
            val failure = classify(config, e.code, e.body)
            // Own servers often have no model list; the real request below decides then.
            if (failure.outcome == Outcome.WRONG_KEY || failure.outcome == Outcome.NOT_ALLOWED || config.provider == ProviderType.LOCAL) return failure
        } catch (e: IOException) {
            return offline(config, e)
        } catch (e: IllegalArgumentException) {
            return Result(Outcome.OTHER, "The base URL is not a valid address. Check it under 'Advanced endpoint settings'.")
        } catch (e: JSONException) {
            // Not a model list; the real request below decides.
        }
        if (config.provider == ProviderType.LOCAL) {
            return Result(Outcome.OK, "The local server answers" + (models.firstOrNull()?.let { " with the model $it." } ?: "."), models)
        }

        val answer = withTimeoutOrNull(requestTimeoutMs) {
            llm.streamRequest(
                config.copy(fallbackProvider = null),
                "This is a connection test. Answer with the single word OK.",
                listOf(ChatMessage(role = MessageRole.USER, text = "Answer with OK.")),
                excludedTools = AgentTools.ALL.map { it.name }.toSet()
            ).first()
        } ?: return Result(Outcome.PROVIDER_DOWN, "$name did not answer in time. Try again in a moment.", models)

        if (answer is LlmClient.LlmStreamEvent.Error) return classify(config, answer.statusCode, answer.message).copy(models = models)
        return Result(Outcome.OK, "It works. ${config.modelName} answered.", models)
    }

    /** The chat models the key may use. Throws [IOException] without a connection, [HttpFailure] on an error status. */
    internal suspend fun listModels(config: ModelConfig): List<String> {
        val base = config.baseUrl.trim().trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/messages")
        // OpenRouter's model list is public, so it says nothing about the key; this endpoint does.
        if (config.provider == ProviderType.OPENROUTER) get("$base/key", config)
        val url = when (config.provider) {
            ProviderType.GEMINI -> "$base/models?pageSize=1000"
            ProviderType.CLAUDE -> "$base/models?limit=1000"
            else -> "$base/models"
        }
        return parseModels(config.provider, get(url, config))
    }

    private suspend fun get(url: String, config: ModelConfig): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).apply {
            val key = config.apiKey
            when {
                key.isEmpty() -> Unit
                config.provider == ProviderType.CLAUDE -> addHeader("x-api-key", key).addHeader("anthropic-version", "2023-06-01")
                config.provider == ProviderType.GEMINI && !key.startsWith("ya29.") -> addHeader("x-goog-api-key", key)
                else -> addHeader("Authorization", "Bearer $key")
            }
        }.build()
        runInterruptible {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw HttpFailure(response.code, body)
                body
            }
        }
    }

    internal class HttpFailure(val code: Int, val body: String) : Exception("HTTP $code")

    private fun offline(config: ModelConfig, e: IOException): Result = when {
        config.provider == ProviderType.LOCAL ->
            Result(Outcome.OFFLINE, "No local server answers at ${config.baseUrl}. Start the model first (Settings, Local model).")
        e is UnknownHostException -> Result(Outcome.OFFLINE, OFFLINE_TEXT)
        else -> Result(Outcome.OFFLINE, "${config.provider.displayName} could not be reached. Check your internet connection, VPN or Private DNS.")
    }

    companion object {
        private const val OFFLINE_TEXT = "No internet connection, or the address could not be found. Check Wi-Fi or mobile data, VPN and Private DNS."
        private val BILLING = Regex("quota|credit|billing|balance|spend[_ ]limit|insufficient|payment", RegexOption.IGNORE_CASE)
        private val BAD_KEY = Regex("api[_ ]key[_ ]invalid|api key not valid|invalid (gemini )?api key|incorrect api key|api key expired|invalid x-api-key|invalid google credential", RegexOption.IGNORE_CASE)
        private val BAD_MODEL = Regex("model[^.]{0,80}(not found|does not exist|not supported|not a valid|invalid)|no endpoints found|(unknown|invalid) model|model_not_found|decommissioned", RegexOption.IGNORE_CASE)
        /** Models that cannot chat; hidden from the pick list only. */
        private val NOT_CHAT = Regex("embed|whisper|tts|dall-e|moderation|image|audio|realtime|transcribe|sora|guard|orpheus|veo|imagen", RegexOption.IGNORE_CASE)

        private val URL = Regex("https?://\\S+")

        internal fun classify(config: ModelConfig, status: Int, body: String): Result {
            val name = config.provider.displayName
            // Rate limit messages often link to a billing page; that link is not a billing problem.
            val billing = BILLING.containsMatchIn(body.replace(URL, " "))
            return when {
                status == 401 || BAD_KEY.containsMatchIn(body) ->
                    Result(Outcome.WRONG_KEY, "$name does not accept this key. Copy it again in full, or create a new one.")
                status == 402 || ((status == 429 || status == 400 || status == 403) && billing) ->
                    Result(Outcome.NO_CREDIT, "The key is valid, but its credit or quota is used up. Check billing and limits at $name, or pick another model.")
                status == 429 ->
                    Result(Outcome.RATE_LIMIT, "The key is valid, but $name is limiting requests right now. Wait a minute and try again.")
                status == 404 || ((status == 400 || status == 403) && BAD_MODEL.containsMatchIn(body)) ->
                    Result(Outcome.UNKNOWN_MODEL, "$name does not offer the model '${config.modelName}' for this key. Pick another model.")
                status == 403 ->
                    Result(Outcome.NOT_ALLOWED, "$name refuses this key here. It may be restricted, or the service is not available in your country.")
                status == 408 || status >= 500 ->
                    Result(Outcome.PROVIDER_DOWN, "$name has a problem right now (error $status). Try again in a moment.")
                body.contains("(DNS)") -> Result(Outcome.OFFLINE, OFFLINE_TEXT)
                else -> Result(Outcome.OTHER, "$name reported an error" + (if (status > 0) " ($status)" else "") + ": " + shortReason(body))
            }
        }

        /** The provider's own message out of its JSON error, shortened to one line. */
        private fun shortReason(body: String): String {
            val json = body.indexOf('{').takeIf { it >= 0 }?.let { body.substring(it) }
            val message = try {
                json?.let { JSONObject(it).optJSONObject("error")?.optString("message") }
            } catch (e: JSONException) {
                null
            }
            return (message?.takeIf { it.isNotBlank() } ?: body).replace(Regex("\\s+"), " ").trim().take(200)
        }

        internal fun parseModels(provider: ProviderType, json: String): List<String> {
            val root = JSONObject(json)
            val gemini = provider == ProviderType.GEMINI
            val items = root.optJSONArray(if (gemini) "models" else "data") ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val id = (if (gemini) item.optString("name").removePrefix("models/") else item.optString("id")).trim()
                if (id.isEmpty()) continue
                if (gemini) {
                    val methods = item.optJSONArray("supportedGenerationMethods")
                    if (methods != null && (0 until methods.length()).none { methods.optString(it) == "generateContent" }) continue
                }
                if (provider != ProviderType.LOCAL && NOT_CHAT.containsMatchIn(id)) continue
                out += id
            }
            return out.distinct()
        }
    }
}
