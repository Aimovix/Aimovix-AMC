package com.agent.mobile.data.network

import android.util.Log
import com.agent.mobile.data.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.net.UnknownHostException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

class LlmClient(
    /**
     * Cloud providers. readTimeout is the idle timeout between two streamed chunks: a stalled
     * stream fails after a minute (and the fallback provider takes over) instead of after minutes.
     * callTimeout caps one model step.
     */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(CLOUD_IDLE_TIMEOUT_S, TimeUnit.SECONDS)
        .callTimeout(CLOUD_STEP_TIMEOUT_S, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val TAG = "LlmClient"

        /**
         * Argument key of a tool call whose argument JSON could not be parsed (malformed, or cut off
         * at the output token limit). The engine answers such a call with a tool error the model can
         * fix instead of ending the run; the value explains what went wrong.
         */
        const val INVALID_ARGUMENTS_KEY = "__amc_invalid_arguments__"

        /**
         * Errors reported inside an open stream that go away by themselves: rate limits, overload,
         * server errors. Everything else (invalid request, auth) is final.
         */
        internal fun isRetryableStreamError(type: String, message: String): Boolean =
            type in setOf("rate_limit_error", "overloaded_error", "api_error", "server_error", "service_unavailable", "timeout_error") ||
                Regex("overloaded|temporarily unavailable|try again|server error|internal error|timed? ?out|capacity", RegexOption.IGNORE_CASE)
                    .containsMatchIn(message)

        /** HTTP statuses worth another try: request timeout, rate limit, server errors. */
        internal fun isRetryableStatus(code: Int): Boolean = code == 408 || code == 429 || code >= 500

        const val CLOUD_IDLE_TIMEOUT_S = 60L
        const val CLOUD_STEP_TIMEOUT_S = 6 * 60L
        /** On-device models: prompt prefill of a long context can take minutes before the first token. */
        const val LOCAL_FIRST_TOKEN_TIMEOUT_S = 600L
        const val LOCAL_STEP_TIMEOUT_S = 15 * 60L

        /**
         * Wait time the provider asked for: `retry-after-ms` (OpenAI), else `Retry-After` in
         * seconds or as an HTTP date. 0 when absent or unreadable.
         */
        fun parseRetryAfterMillis(retryAfterMs: String?, retryAfter: String?, nowMs: Long = System.currentTimeMillis()): Long {
            retryAfterMs?.trim()?.toDoubleOrNull()?.let { if (it > 0) return it.toLong() }
            val value = retryAfter?.trim().orEmpty()
            if (value.isEmpty()) return 0L
            value.toDoubleOrNull()?.let { return if (it > 0) (it * 1000).toLong() else 0L }
            return try {
                val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse(value)
                (date!!.time - nowMs).coerceAtLeast(0L)
            } catch (e: Exception) {
                0L
            }
        }
    }

    /** Separate client for the LOCAL provider (llama-server on 127.0.0.1). */
    private val localClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(LOCAL_FIRST_TOKEN_TIMEOUT_S, TimeUnit.SECONDS)
            .callTimeout(LOCAL_STEP_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
    }

    sealed class LlmResponse {
        data class Message(
            val text: String,
            val promptTokens: Int = 0,
            val completionTokens: Int = 0,
            val costUsd: Double = 0.0
        ) : LlmResponse()

        data class Action(
            val thought: String,
            val toolCall: ToolCall,
            val promptTokens: Int = 0,
            val completionTokens: Int = 0,
            val costUsd: Double = 0.0
        ) : LlmResponse()

        data class Error(
            val message: String,
            val statusCode: Int = 0,
            val isRetryable: Boolean = true
        ) : LlmResponse()
    }

    sealed class LlmStreamEvent {
        data class Token(val textChunk: String) : LlmStreamEvent()
        data class ToolCallDetected(
            val thought: String,
            val toolCall: ToolCall,
            val toolCalls: List<ToolCall> = listOf(toolCall),
            val promptTokens: Int = 0,
            val completionTokens: Int = 0,
            val estimatedCostUsd: Double = 0.0
        ) : LlmStreamEvent()
        data class Completed(
            val fullText: String,
            val promptTokens: Int = 0,
            val completionTokens: Int = 0,
            val estimatedCostUsd: Double = 0.0,
            /** The reply stopped at the output token limit, not because the model was done. */
            val truncated: Boolean = false
        ) : LlmStreamEvent()
        data class Error(
            val message: String,
            val statusCode: Int = 0,
            val isRetryable: Boolean = true,
            /** How long the provider asked us to wait (Retry-After), 0 when it did not say. */
            val retryAfterMs: Long = 0L
        ) : LlmStreamEvent()
    }

    private fun retryAfterMillis(response: okhttp3.Response): Long =
        parseRetryAfterMillis(response.header("retry-after-ms"), response.header("Retry-After"))

    /**
     * Streams tokens in real time via Server-Sent Events (SSE).
     */
    fun streamRequest(
        config: ModelConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        excludedTools: Set<String> = emptySet()
    ): Flow<LlmStreamEvent> = flow {
        val providerMessages = messages.filter { it.role != MessageRole.SYSTEM }
        try {
            when (config.provider) {
                ProviderType.GEMINI -> streamGemini(config, systemPrompt, providerMessages, excludedTools) { emit(it) }
                ProviderType.CLAUDE -> streamClaude(config, systemPrompt, providerMessages, excludedTools) { emit(it) }
                ProviderType.OPENAI,
                ProviderType.GROQ,
                ProviderType.OPENROUTER,
                ProviderType.LOCAL -> streamOpenAiCompatible(config, systemPrompt, providerMessages, excludedTools) { emit(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnknownHostException) {
            emit(LlmStreamEvent.Error(
                "Cannot resolve the AI provider address (DNS). Check Wi-Fi/mobile data, " +
                    "VPN or Private DNS, and the provider URL. " +
                    "Termux Connected only confirms the local bridge connection.", 0, true
            ))
        } catch (e: Exception) {
            Log.e(TAG, "Exception during SSE streaming: ${e.message}", e)
            emit(LlmStreamEvent.Error(e.localizedMessage ?: "Connection error during SSE streaming", 0, true))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Non-streaming fallback invocation.
     */
    suspend fun sendRequest(
        config: ModelConfig,
        systemPrompt: String,
        messages: List<ChatMessage>
    ): LlmResponse = withContext(Dispatchers.IO) {
        var lastAction: LlmResponse.Action? = null
        var lastMessage: LlmResponse.Message? = null
        var errorOccurred: LlmResponse.Error? = null
        val textAccumulator = StringBuilder()

        try {
            streamRequest(config, systemPrompt, messages).collect { event ->
                when (event) {
                    is LlmStreamEvent.Token -> {
                        textAccumulator.append(event.textChunk)
                    }
                    is LlmStreamEvent.ToolCallDetected -> {
                        lastAction = LlmResponse.Action(
                            thought = event.thought,
                            toolCall = event.toolCall,
                            promptTokens = event.promptTokens,
                            completionTokens = event.completionTokens,
                            costUsd = event.estimatedCostUsd
                        )
                    }
                    is LlmStreamEvent.Completed -> {
                        lastMessage = LlmResponse.Message(
                            text = event.fullText.ifEmpty { textAccumulator.toString() },
                            promptTokens = event.promptTokens,
                            completionTokens = event.completionTokens,
                            costUsd = event.estimatedCostUsd
                        )
                    }
                    is LlmStreamEvent.Error -> {
                        errorOccurred = LlmResponse.Error(
                            message = event.message,
                            statusCode = event.statusCode,
                            isRetryable = event.isRetryable
                        )
                    }
                }
            }

            if (errorOccurred != null) return@withContext errorOccurred!!
            if (lastAction != null) return@withContext lastAction!!
            if (lastMessage != null) return@withContext lastMessage!!

            val fallbackText = textAccumulator.toString()
            val parsedTool = extractToolCallFromText(fallbackText)
            if (parsedTool != null) return@withContext parsedTool

            LlmResponse.Message(fallbackText)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LlmResponse.Error(e.localizedMessage ?: "Communication with the LLM failed")
        }
    }


    private suspend inline fun <T> executeCancellableCall(
        request: Request,
        httpClient: OkHttpClient = client,
        crossinline block: suspend (Response) -> T
    ): T {
        val call = httpClient.newCall(request)
        val response = suspendCancellableCoroutine<Response> { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    // Cancelled while the answer was on its way: nobody else closes the body.
                    if (continuation.isActive) continuation.resume(response) else response.close()
                }
            })
        }

        return try {
            response.use { resp ->
                block(resp)
            }
        } catch (t: Throwable) {
            call.cancel()
            throw t
        }
    }

    /** The text of [key]; empty when it is missing or JSON null (Android's optString returns "null" for it). */
    private fun JSONObject.textOrEmpty(key: String): String = if (isNull(key)) "" else optString(key, "")

    private class ToolCallAccumulator(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder()
    )

    /**
     * 1. OpenAI-Compatible SSE Streaming (OpenAI, Groq, OpenRouter, Local llama-server)
     */
    private suspend fun streamOpenAiCompatible(
        config: ModelConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        excludedTools: Set<String>,
        emit: suspend (LlmStreamEvent) -> Unit
    ) {
        val root = JSONObject()
        root.put("model", config.modelName)
        // Reasoning models (o-series, gpt-5) reject a custom temperature.
        if (!isReasoningModel(config.modelName)) {
            root.put("temperature", 0.3)
        }
        root.put("stream", true)
        if (config.provider != ProviderType.LOCAL) {
            root.put("stream_options", JSONObject().apply { put("include_usage", true) })
        }

        val msgs = JSONArray()
        msgs.put(JSONObject().apply {
            put("role", "system")
            put("content", systemPrompt)
        })

        for (m in messages) {
            val mObj = JSONObject()
            when (m.role) {
                MessageRole.USER -> {
                    mObj.put("role", "user")
                    if (m.imageBase64 != null) {
                        val contentArr = JSONArray()
                        if (m.text.isNotEmpty()) {
                            contentArr.put(JSONObject().apply {
                                put("type", "text")
                                put("text", m.text)
                            })
                        }
                        val mime = m.imageMimeType ?: "image/jpeg"
                        contentArr.put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:$mime;base64,${m.imageBase64}")
                            })
                        })
                        mObj.put("content", contentArr)
                    } else {
                        mObj.put("content", m.text)
                    }
                }
                MessageRole.ASSISTANT -> {
                    mObj.put("role", "assistant")
                    val calls = if (m.toolCalls.isNotEmpty()) m.toolCalls else if (m.toolCall != null) listOf(m.toolCall) else emptyList()
                    if (calls.isNotEmpty()) {
                        mObj.put("content", if (m.text.isNotEmpty()) m.text else null)
                        val toolCallsArr = JSONArray()
                        for (tc in calls) {
                            toolCallsArr.put(JSONObject().apply {
                                put("id", tc.id)
                                put("type", "function")
                                put("function", JSONObject().apply {
                                    put("name", tc.name)
                                    put("arguments", JSONObject(tc.arguments).toString())
                                })
                            })
                        }
                        mObj.put("tool_calls", toolCallsArr)
                    } else {
                        mObj.put("content", m.text)
                    }
                }
                MessageRole.TOOL -> {
                    mObj.put("role", "tool")
                    mObj.put("tool_call_id", m.toolResult?.toolCallId ?: "default")
                    val content = JSONObject().apply {
                        put("command", m.toolResult?.command ?: "")
                        put("stdout", m.toolResult?.stdout ?: "")
                        put("stderr", m.toolResult?.stderr ?: "")
                        put("exit_code", m.toolResult?.exitCode ?: 0)
                    }
                    mObj.put("content", content.toString())
                }
                else -> {}
            }
            msgs.put(mObj)
        }
        root.put("messages", msgs)
        // A request without tools (e.g. the context summary) must not send an empty list: providers reject it.
        com.agent.mobile.agent.AgentTools.openAiTools(excludedTools).takeIf { it.length() > 0 }?.let { root.put("tools", it) }

        val trimmedBase = config.baseUrl.trimEnd('/')
        val url = if (trimmedBase.endsWith("/chat/completions")) {
            trimmedBase
        } else {
            "$trimmedBase/chat/completions"
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .post(root.toString().toRequestBody("application/json".toMediaType()))

        if (config.apiKey.isNotEmpty()) {
            reqBuilder.addHeader("Authorization", "Bearer ${config.apiKey}")
        }
        if (config.provider == ProviderType.OPENROUTER) {
            reqBuilder.addHeader("HTTP-Referer", "https://github.com/Aimovix/Aimovix-AMC")
            reqBuilder.addHeader("X-Title", "AMC - AI Mobile Center")
        }

        executeCancellableCall(reqBuilder.build(), if (config.provider == ProviderType.LOCAL) localClient else client) { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string() ?: ""
                val isRetryable = isRetryableStatus(response.code)
                emit(LlmStreamEvent.Error("OpenAI API error (${response.code}): $errBody", response.code, isRetryable, retryAfterMillis(response)))
                return@executeCancellableCall
            }

            val body = response.body ?: return@executeCancellableCall
            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

            val accumulatedText = StringBuilder()
            val toolCallsMap = sortedMapOf<Int, ToolCallAccumulator>()
            var promptTokens = 0
            var completionTokens = 0
            var streamDone = false
            var finishReason = ""

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (l.isEmpty() || l.startsWith(":") || l == "event: ping") continue

                if (l.startsWith("data:")) {
                    val data = l.substring(5).trim()
                    if (data == "[DONE]") {
                        streamDone = true
                        break
                    }

                    try {
                        val json = JSONObject(data)

                        if (json.has("error")) {
                            val errObj = json.getJSONObject("error")
                            val errMsg = errObj.optString("message", "OpenAI stream error")
                            val isRetryable = isRetryableStreamError(errObj.optString("type"), errMsg)
                            emit(LlmStreamEvent.Error("OpenAI stream error: $errMsg", 0, isRetryable))
                            return@executeCancellableCall
                        }

                        if (json.has("usage") && !json.isNull("usage")) {
                            val u = json.getJSONObject("usage")
                            promptTokens = u.optInt("prompt_tokens", promptTokens)
                            completionTokens = u.optInt("completion_tokens", completionTokens)
                        }

                        val choices = json.optJSONArray("choices") ?: continue
                        if (choices.length() == 0) continue

                        val choice = choices.getJSONObject(0)
                        val reason = choice.optString("finish_reason", "")
                        if (reason.isNotEmpty() && reason != "null") finishReason = reason
                        val delta = choice.optJSONObject("delta") ?: continue

                        // Text streaming chunk
                        if (delta.has("content") && !delta.isNull("content")) {
                            val chunk = delta.getString("content")
                            if (chunk.isNotEmpty()) {
                                accumulatedText.append(chunk)
                                emit(LlmStreamEvent.Token(chunk))
                            }
                        }

                        // Tool call streaming chunk
                        val toolCalls = delta.optJSONArray("tool_calls")
                        if (toolCalls != null && toolCalls.length() > 0) {
                            for (i in 0 until toolCalls.length()) {
                                val tc = toolCalls.getJSONObject(i)
                                val idx = tc.optInt("index", i)
                                val acc = toolCallsMap.getOrPut(idx) { ToolCallAccumulator() }
                                // Some OpenAI-compatible servers repeat id/name in every chunk; keep the first.
                                val chunkId = tc.textOrEmpty("id")
                                if (chunkId.isNotEmpty() && acc.id.isEmpty()) acc.id = chunkId
                                val fn = tc.optJSONObject("function")
                                if (fn != null) {
                                    val chunkName = fn.textOrEmpty("name")
                                    if (chunkName.isNotEmpty() && acc.name.isEmpty()) acc.name = chunkName
                                    acc.arguments.append(fn.textOrEmpty("arguments"))
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // ignore chunk decode issue and continue
                    }
                }
            }

            // Some OpenAI-compatible servers end without [DONE]; a finish_reason means the reply is complete too.
            if (!streamDone && finishReason.isEmpty()) {
                emit(LlmStreamEvent.Error("OpenAI stream closed prematurely without [DONE] termination", 0, true))
                return@executeCancellableCall
            }

            val fullText = accumulatedText.toString()
            if (promptTokens == 0) {
                promptTokens = estimateTokens(systemPrompt) + messages.sumOf { estimateTokens(it.text) + if (it.imageBase64 != null) 1000 else 0 }
            }
            if (completionTokens == 0) completionTokens = estimateTokens(fullText)
            val cost = calculateEstimatedCost(config.provider, config.modelName, promptTokens, completionTokens)

            if (toolCallsMap.isNotEmpty()) {
                val detectedTools = buildToolCalls(toolCallsMap.values, truncated = finishReason == "length")
                if (detectedTools.isNotEmpty()) {
                    emit(
                        LlmStreamEvent.ToolCallDetected(
                            thought = fullText,
                            toolCall = detectedTools.first(),
                            toolCalls = detectedTools,
                            promptTokens = promptTokens,
                            completionTokens = completionTokens,
                            estimatedCostUsd = cost
                        )
                    )
                    return@executeCancellableCall
                }
            }

            // Fallback markdown tool block parsing
            val parsedBlock = extractToolCallFromText(fullText)
            if (parsedBlock != null) {
                emit(
                    LlmStreamEvent.ToolCallDetected(
                        thought = parsedBlock.thought,
                        toolCall = parsedBlock.toolCall,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        estimatedCostUsd = cost
                    )
                )
                return@executeCancellableCall
            }

            emit(LlmStreamEvent.Completed(fullText = fullText, promptTokens = promptTokens, completionTokens = completionTokens, estimatedCostUsd = cost, truncated = finishReason == "length"))
        }
    }

    /**
     * 2. Google Gemini SSE Streaming (streamGenerateContent?alt=sse)
     */
    private suspend fun streamGemini(
        config: ModelConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        excludedTools: Set<String>,
        emit: suspend (LlmStreamEvent) -> Unit
    ) {
        val root = JSONObject()
        root.put("system_instruction", JSONObject().apply {
            put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
        })

        val contents = JSONArray()
        for (m in messages) {
            val role = if (m.role == MessageRole.ASSISTANT) "model" else "user"
            val partsArr = JSONArray()

            if (m.imageBase64 != null) {
                partsArr.put(JSONObject().apply {
                    put("inlineData", JSONObject().apply {
                        put("mimeType", m.imageMimeType ?: "image/jpeg")
                        put("data", m.imageBase64)
                    })
                })
            }

            val calls = if (m.toolCalls.isNotEmpty()) m.toolCalls else if (m.toolCall != null) listOf(m.toolCall) else emptyList()
            when {
                calls.isNotEmpty() -> {
                    for (tc in calls) {
                        partsArr.put(JSONObject().apply {
                            put("functionCall", JSONObject().apply {
                                put("name", tc.name)
                                put("args", JSONObject(tc.arguments))
                            })
                            if (tc.thoughtSignature != null) {
                                put("thoughtSignature", tc.thoughtSignature)
                            }
                        })
                    }
                }
                m.toolResult != null -> {
                    partsArr.put(JSONObject().apply {
                        put("functionResponse", JSONObject().apply {
                            put("name", m.toolResult.toolName.ifEmpty { "execute_command" })
                            if (m.toolResult.toolCallId.isNotEmpty()) {
                                put("id", m.toolResult.toolCallId)
                            }
                            put("response", JSONObject().apply {
                                put("stdout", m.toolResult.stdout)
                                put("stderr", m.toolResult.stderr)
                                put("exit_code", m.toolResult.exitCode)
                            })
                        })
                    })
                }
                else -> {
                    if (m.text.isNotEmpty()) {
                        partsArr.put(JSONObject().put("text", m.text))
                    }
                }
            }

            if (partsArr.length() > 0) {
                if (m.toolResult != null && contents.length() > 0 && contents.getJSONObject(contents.length() - 1).getString("role") == "user") {
                    val prevObj = contents.getJSONObject(contents.length() - 1)
                    val prevParts = prevObj.getJSONArray("parts")
                    if (prevParts.length() > 0 && prevParts.getJSONObject(0).has("functionResponse")) {
                        for (pIdx in 0 until partsArr.length()) {
                            prevParts.put(partsArr.getJSONObject(pIdx))
                        }
                    } else {
                        contents.put(JSONObject().apply {
                            put("role", role)
                            put("parts", partsArr)
                        })
                    }
                } else {
                    contents.put(JSONObject().apply {
                        put("role", role)
                        put("parts", partsArr)
                    })
                }
            }
        }
        root.put("contents", contents)

        val funcDecls = com.agent.mobile.agent.AgentTools.geminiFunctionDeclarations(excludedTools)
        if (funcDecls.length() > 0) root.put("tools", JSONArray().put(JSONObject().put("function_declarations", funcDecls)))

        val cleanKey = config.apiKey.removePrefix("Bearer ").removePrefix("bearer ").trim()
        if (cleanKey.isEmpty()) {
            emit(LlmStreamEvent.Error(
                "No API key configured for Google Gemini. Please enter your Gemini API key in Settings (get a free key at aistudio.google.com/apikey).",
                401, false
            ))
            return
        }

        val isOAuthToken = cleanKey.startsWith("ya29.")
        // The key travels in a header only: URLs end up in proxy, router and server logs.
        val url = "${config.baseUrl.trimEnd('/')}/models/${config.modelName}:streamGenerateContent?alt=sse"

        val reqBuilder = Request.Builder()
            .url(url)
            .post(root.toString().toRequestBody("application/json".toMediaType()))

        if (isOAuthToken) {
            reqBuilder.addHeader("Authorization", "Bearer $cleanKey")
        } else {
            reqBuilder.addHeader("x-goog-api-key", cleanKey)
        }

        val req = reqBuilder.build()

        executeCancellableCall(req) { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string() ?: ""
                val isRetryable = isRetryableStatus(response.code)
                val displayError = when {
                    response.code == 401 && errBody.contains("ACCESS_TOKEN_TYPE_UNSUPPORTED") ->
                        "Invalid Google credential type. Please use a Gemini API key from Google AI Studio (starts with 'AIzaSy...'), not a Google Cloud OAuth client or access token. Get a free key at aistudio.google.com/apikey."
                    response.code == 400 && errBody.contains("API_KEY_INVALID") ->
                        "Invalid Gemini API key. Please verify your API key in Settings (aistudio.google.com/apikey)."
                    else ->
                        "Gemini API error (${response.code}): $errBody"
                }
                emit(LlmStreamEvent.Error(displayError, response.code, isRetryable, retryAfterMillis(response)))
                return@executeCancellableCall
            }

            val body = response.body ?: return@executeCancellableCall
            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

            val accumulatedText = StringBuilder()
            val detectedTools = mutableListOf<ToolCall>()
            var promptTokens = 0
            var completionTokens = 0
            // Gemini has no [DONE]: the last candidate carries a finishReason. Without one the
            // connection dropped mid-answer and the partial text must not count as a final reply.
            var finishReason = ""

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (l.isEmpty() || !l.startsWith("data:")) continue

                val data = l.substring(5).trim()
                try {
                    val json = JSONObject(data)
                    if (json.has("error")) {
                        val errObj = json.getJSONObject("error")
                        val msg = errObj.optString("message", "Gemini stream error")
                        val code = errObj.optInt("code", 0)
                        val retryable = code == 429 || code >= 500 || isRetryableStreamError(errObj.optString("status").lowercase(), msg)
                        emit(LlmStreamEvent.Error("Gemini stream error: $msg", code, retryable))
                        return@executeCancellableCall
                    }

                    if (json.has("promptFeedback")) {
                        val fb = json.getJSONObject("promptFeedback")
                        if (fb.has("blockReason")) {
                            val br = fb.optString("blockReason")
                            emit(LlmStreamEvent.Error("Gemini prompt blocked: $br", 0, false))
                            return@executeCancellableCall
                        }
                    }

                    val candidates = json.optJSONArray("candidates")

                    if (json.has("usageMetadata")) {
                        val meta = json.getJSONObject("usageMetadata")
                        promptTokens = meta.optInt("promptTokenCount", promptTokens)
                        completionTokens = meta.optInt("candidatesTokenCount", completionTokens)
                    }

                    if (candidates != null && candidates.length() > 0) {
                        val c = candidates.getJSONObject(0)
                        val reason = c.optString("finishReason", "")
                        if (reason.isNotEmpty() && reason != "null") finishReason = reason
                        if (reason == "SAFETY" || reason == "RECITATION" || reason == "BLOCKLIST" || reason == "PROHIBITED_CONTENT") {
                            emit(LlmStreamEvent.Error("Gemini response blocked by content filter ($reason)", 0, false))
                            return@executeCancellableCall
                        }

                        val content = c.optJSONObject("content")
                        val parts = content?.optJSONArray("parts")

                        if (parts != null) {
                            for (i in 0 until parts.length()) {
                                val p = parts.getJSONObject(i)
                                // Thought summaries are not part of the answer.
                                if (p.has("text") && !p.optBoolean("thought", false)) {
                                    val chunk = p.getString("text")
                                    accumulatedText.append(chunk)
                                    emit(LlmStreamEvent.Token(chunk))
                                }
                                if (p.has("functionCall")) {
                                    val fc = p.getJSONObject("functionCall")
                                    val name = fc.getString("name")
                                    val id = if (fc.has("id")) fc.getString("id")
                                        else if (p.has("id")) p.getString("id")
                                        else UUID.randomUUID().toString()
                                    val argsObj = fc.optJSONObject("args")
                                    val argsMap = mutableMapOf<String, String>()
                                    argsObj?.keys()?.forEach { k -> argsMap[k] = argsObj.optString(k, "") }
                                    val signature = if (p.has("thoughtSignature")) p.getString("thoughtSignature")
                                        else if (fc.has("thoughtSignature")) fc.getString("thoughtSignature")
                                        else null
                                    detectedTools.add(
                                        ToolCall(
                                            id = id,
                                            name = name,
                                            arguments = argsMap,
                                            thoughtSignature = signature
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Ignore single parse error in stream
                }
            }

            val fullText = accumulatedText.toString()
            if (promptTokens == 0) {
                promptTokens = estimateTokens(systemPrompt) + messages.sumOf { estimateTokens(it.text) + if (it.imageBase64 != null) 1000 else 0 }
            }
            if (completionTokens == 0) completionTokens = estimateTokens(fullText)
            val cost = calculateEstimatedCost(config.provider, config.modelName, promptTokens, completionTokens)

            if (detectedTools.isEmpty() && fullText.isEmpty()) {
                emit(LlmStreamEvent.Error("Gemini stream completed with empty response", 0, true))
                return@executeCancellableCall
            }
            if (finishReason.isEmpty()) {
                emit(LlmStreamEvent.Error("Gemini stream closed prematurely without a finish reason (connection dropped)", 0, true))
                return@executeCancellableCall
            }

            if (detectedTools.isNotEmpty()) {
                emit(
                    LlmStreamEvent.ToolCallDetected(
                        thought = fullText,
                        toolCall = detectedTools.first(),
                        toolCalls = detectedTools,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        estimatedCostUsd = cost
                    )
                )
                return@executeCancellableCall
            }

            val fallbackParsed = extractToolCallFromText(fullText)
            if (fallbackParsed != null) {
                emit(
                    LlmStreamEvent.ToolCallDetected(
                        thought = fallbackParsed.thought,
                        toolCall = fallbackParsed.toolCall,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        estimatedCostUsd = cost
                    )
                )
                return@executeCancellableCall
            }

            emit(LlmStreamEvent.Completed(fullText = fullText, promptTokens = promptTokens, completionTokens = completionTokens, estimatedCostUsd = cost, truncated = finishReason == "MAX_TOKENS"))
        }
    }

    /**
     * 3. Anthropic Claude SSE Streaming (/messages with stream: true)
     */
    private suspend fun streamClaude(
        config: ModelConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        excludedTools: Set<String>,
        emit: suspend (LlmStreamEvent) -> Unit
    ) {
        val root = JSONObject()
        root.put("model", config.modelName)
        root.put("max_tokens", 16000)
        // The system prompt and tools are identical for every step of a task, so cache them.
        root.put("system", JSONArray().put(JSONObject().apply {
            put("type", "text")
            put("text", systemPrompt)
            put("cache_control", JSONObject().put("type", "ephemeral"))
        }))
        root.put("stream", true)

        val toolsArr = com.agent.mobile.agent.AgentTools.claudeTools(excludedTools)
        if (toolsArr.length() > 0) root.put("tools", toolsArr)

        val msgs = JSONArray()
        for (m in messages) {
            when (m.role) {
                MessageRole.USER -> {
                    val contentArr = JSONArray()
                    // The API rejects text blocks that are empty or only whitespace.
                    if (m.text.isNotBlank()) {
                        contentArr.put(JSONObject().apply {
                            put("type", "text")
                            put("text", m.text)
                        })
                    }
                    if (m.imageBase64 != null) {
                        contentArr.put(JSONObject().apply {
                            put("type", "image")
                            put("source", JSONObject().apply {
                                put("type", "base64")
                                put("media_type", m.imageMimeType ?: "image/jpeg")
                                put("data", m.imageBase64)
                            })
                        })
                    }
                    if (contentArr.length() == 0) {
                        contentArr.put(JSONObject().put("type", "text").put("text", "..."))
                    }
                    if (msgs.length() > 0 && msgs.getJSONObject(msgs.length() - 1).getString("role") == "user") {
                        val prevContent = msgs.getJSONObject(msgs.length() - 1).getJSONArray("content")
                        for (idx in 0 until contentArr.length()) {
                            prevContent.put(contentArr.get(idx))
                        }
                    } else {
                        msgs.put(JSONObject().apply {
                            put("role", "user")
                            put("content", contentArr)
                        })
                    }
                }
                MessageRole.ASSISTANT -> {
                    val contentArr = JSONArray()
                    // The API rejects text blocks that are empty or only whitespace.
                    if (m.text.isNotBlank()) {
                        contentArr.put(JSONObject().apply {
                            put("type", "text")
                            put("text", m.text)
                        })
                    }
                    val calls = if (m.toolCalls.isNotEmpty()) m.toolCalls else if (m.toolCall != null) listOf(m.toolCall) else emptyList()
                    if (calls.isNotEmpty()) {
                        for (tc in calls) {
                            contentArr.put(JSONObject().apply {
                                put("type", "tool_use")
                                put("id", tc.id)
                                put("name", tc.name)
                                put("input", JSONObject(tc.arguments))
                            })
                        }
                    }
                    if (contentArr.length() == 0) {
                        contentArr.put(JSONObject().apply {
                            put("type", "text")
                            put("text", "...")
                        })
                    }
                    if (msgs.length() > 0 && msgs.getJSONObject(msgs.length() - 1).getString("role") == "assistant") {
                        val prevContent = msgs.getJSONObject(msgs.length() - 1).getJSONArray("content")
                        for (idx in 0 until contentArr.length()) {
                            prevContent.put(contentArr.get(idx))
                        }
                    } else {
                        msgs.put(JSONObject().apply {
                            put("role", "assistant")
                            put("content", contentArr)
                        })
                    }
                }
                MessageRole.TOOL -> {
                    val toolResultBlock = JSONObject().apply {
                        put("type", "tool_result")
                        put("tool_use_id", m.toolResult?.toolCallId ?: "default")
                        val resContent = JSONObject().apply {
                            put("command", m.toolResult?.command ?: "")
                            put("stdout", m.toolResult?.stdout ?: "")
                            put("stderr", m.toolResult?.stderr ?: "")
                            put("exit_code", m.toolResult?.exitCode ?: 0)
                        }
                        put("content", resContent.toString())
                        if (m.toolResult?.isError == true) {
                            put("is_error", true)
                        }
                    }
                    if (msgs.length() > 0 && msgs.getJSONObject(msgs.length() - 1).getString("role") == "user") {
                        val prevContent = msgs.getJSONObject(msgs.length() - 1).getJSONArray("content")
                        prevContent.put(toolResultBlock)
                    } else {
                        msgs.put(JSONObject().apply {
                            put("role", "user")
                            put("content", JSONArray().put(toolResultBlock))
                        })
                    }
                }
                else -> {}
            }
        }
        root.put("messages", msgs)

        val req = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/messages")
            .addHeader("x-api-key", config.apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .post(root.toString().toRequestBody("application/json".toMediaType()))
            .build()

        executeCancellableCall(req) { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string() ?: ""
                val isRetryable = isRetryableStatus(response.code)
                emit(LlmStreamEvent.Error("Claude API error (${response.code}): $errBody", response.code, isRetryable, retryAfterMillis(response)))
                return@executeCancellableCall
            }

            val body = response.body ?: return@executeCancellableCall
            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

            val accumulatedText = StringBuilder()
            var promptTokens = 0
            var completionTokens = 0
            var cacheWriteTokens = 0
            var cacheReadTokens = 0
            val toolCallsMap = mutableMapOf<Int, ToolCallAccumulator>()
            var currentBlockIndex = -1
            var streamDone = false
            var stopReason = ""

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (!l.startsWith("data:")) continue

                val data = l.substring(5).trim()
                try {
                    val json = JSONObject(data)
                    val type = json.optString("type")

                    when (type) {
                        "error" -> {
                            val err = json.optJSONObject("error")
                            val errMsg = err?.optString("message", "Claude stream error") ?: "Claude stream error"
                            val isRetryable = isRetryableStreamError(err?.optString("type").orEmpty(), errMsg)
                            emit(LlmStreamEvent.Error(errMsg, 0, isRetryable))
                            return@executeCancellableCall
                        }
                        "message_start" -> {
                            val msgObj = json.optJSONObject("message")
                            val usage = msgObj?.optJSONObject("usage")
                            if (usage != null) {
                                // input_tokens is only the part of the prompt that did not go through the cache.
                                cacheWriteTokens = usage.optInt("cache_creation_input_tokens", 0)
                                cacheReadTokens = usage.optInt("cache_read_input_tokens", 0)
                                promptTokens = usage.optInt("input_tokens", 0) + cacheWriteTokens + cacheReadTokens
                            }
                        }
                        "content_block_start" -> {
                            val idx = json.optInt("index", currentBlockIndex + 1)
                            currentBlockIndex = idx
                            val block = json.optJSONObject("content_block")
                            if (block != null && block.optString("type") == "tool_use") {
                                val id = block.optString("id", UUID.randomUUID().toString())
                                val name = block.optString("name", "execute_command")
                                toolCallsMap[idx] = ToolCallAccumulator(id = id, name = name)
                            }
                        }
                        "content_block_delta" -> {
                            val idx = json.optInt("index", currentBlockIndex)
                            val delta = json.optJSONObject("delta")
                            if (delta != null) {
                                val deltaType = delta.optString("type")
                                if (deltaType == "text_delta") {
                                    val chunk = delta.optString("text", "")
                                    if (chunk.isNotEmpty()) {
                                        accumulatedText.append(chunk)
                                        emit(LlmStreamEvent.Token(chunk))
                                    }
                                } else if (deltaType == "input_json_delta") {
                                    val partial = delta.optString("partial_json", "")
                                    toolCallsMap[idx]?.arguments?.append(partial)
                                }
                            }
                        }
                        "message_delta" -> {
                            val usage = json.optJSONObject("usage")
                            completionTokens = usage?.optInt("output_tokens", completionTokens) ?: completionTokens
                            val reason = json.optJSONObject("delta")?.optString("stop_reason", "").orEmpty()
                            if (reason.isNotEmpty() && reason != "null") stopReason = reason
                        }
                        "message_stop" -> {
                            streamDone = true
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Ignore single chunk decode issue
                }
            }

            if (!streamDone) {
                emit(LlmStreamEvent.Error("Claude stream closed prematurely without message_stop", 0, true))
                return@executeCancellableCall
            }
            if (stopReason == "model_context_window_exceeded") {
                emit(LlmStreamEvent.Error("The conversation no longer fits into the model's context window. Start a new chat or use a model with a larger context.", 0, false))
                return@executeCancellableCall
            }
            if (stopReason == "refusal") {
                emit(LlmStreamEvent.Error("Claude declined this request (refusal). Rephrase the task or use another model.", 0, false))
                return@executeCancellableCall
            }

            val fullText = accumulatedText.toString()
            if (promptTokens == 0) {
                promptTokens = estimateTokens(systemPrompt) + messages.sumOf { estimateTokens(it.text) + if (it.imageBase64 != null) 1000 else 0 }
            }
            if (completionTokens == 0) completionTokens = estimateTokens(fullText)
            val cost = calculateEstimatedCost(config.provider, config.modelName, promptTokens, completionTokens, cacheWriteTokens, cacheReadTokens)

            if (toolCallsMap.isNotEmpty()) {
                val detectedTools = buildToolCalls(toolCallsMap.toSortedMap().values, truncated = stopReason == "max_tokens")
                if (detectedTools.isNotEmpty()) {
                    emit(
                        LlmStreamEvent.ToolCallDetected(
                            thought = fullText,
                            toolCall = detectedTools.first(),
                            toolCalls = detectedTools,
                            promptTokens = promptTokens,
                            completionTokens = completionTokens,
                            estimatedCostUsd = cost
                        )
                    )
                    return@executeCancellableCall
                }
            }

            val parsedTool = extractToolCallFromText(fullText)
            if (parsedTool != null) {
                emit(
                    LlmStreamEvent.ToolCallDetected(
                        thought = parsedTool.thought,
                        toolCall = parsedTool.toolCall,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        estimatedCostUsd = cost
                    )
                )
                return@executeCancellableCall
            }

            emit(LlmStreamEvent.Completed(fullText = fullText, promptTokens = promptTokens, completionTokens = completionTokens, estimatedCostUsd = cost, truncated = stopReason == "max_tokens"))
        }
    }

    /**
     * Turns the accumulated tool calls into [ToolCall]s. A call whose arguments do not parse is kept
     * with [INVALID_ARGUMENTS_KEY] so the model gets a fixable tool error (one bad call must neither
     * end the run nor silently drop the call).
     */
    private fun buildToolCalls(accumulators: Collection<ToolCallAccumulator>, truncated: Boolean): List<ToolCall> =
        accumulators.filter { it.name.isNotEmpty() }.map { acc ->
            val raw = acc.arguments.toString()
            val idStr = acc.id.ifEmpty { UUID.randomUUID().toString() }
            val parsed = parseArgumentsJson(raw)
            if (parsed != null) {
                ToolCall(id = idStr, name = acc.name, arguments = parsed, rawJson = raw)
            } else {
                val why = when {
                    truncated -> "Your tool call was cut off at the output token limit, so its arguments are incomplete " +
                        "(${raw.length} characters arrived). Nothing was executed. Split the work into smaller calls, " +
                        "e.g. write a large file in parts (first part with write_file, the rest appended with a command)."
                    runCatching { JSONObject(raw.trim()) }.isSuccess -> "The 'command' argument was empty. Nothing was executed."
                    else -> "The tool call arguments were not valid JSON (${raw.length} characters). Nothing was executed. " +
                        "Send the call again with a valid JSON object; keep large contents smaller."
                }
                ToolCall(id = idStr, name = acc.name, arguments = mapOf(INVALID_ARGUMENTS_KEY to why), rawJson = "")
            }
        }

    private fun parseArgumentsJson(rawJson: String): Map<String, String>? {
        val trimmed = rawJson.trim()
        // Tools without parameters may arrive with no argument JSON at all.
        if (trimmed.isEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(trimmed)
            val argsMap = mutableMapOf<String, String>()
            obj.keys().forEach { k -> argsMap[k] = obj.optString(k, "") }
            val cmd = argsMap["command"]
            if (cmd != null && cmd.trim().isEmpty()) {
                return null
            }
            argsMap
        } catch (e: Exception) {
            null
        }
    }

    private fun estimateTokens(text: String): Int {
        return (text.length / 4).coerceAtLeast(1)
    }

    fun calculateEstimatedCost(
        provider: ProviderType,
        model: String,
        promptTokens: Int,
        completionTokens: Int,
        /** Parts of [promptTokens] written to and read from Claude's prompt cache (billed at other rates). */
        cacheWriteTokens: Int = 0,
        cacheReadTokens: Int = 0
    ): Double {
        val m = model.lowercase()
        val (promptRatePerM, completionRatePerM) = when (provider) {
            ProviderType.GEMINI -> when {
                m.contains("flash-lite") -> Pair(0.10, 0.40)
                m.contains("pro") -> Pair(1.25, 10.00)
                else -> Pair(0.30, 2.50)
            }
            ProviderType.OPENAI -> when {
                m.contains("4o-mini") -> Pair(0.15, 0.60)
                m.contains("4.1-nano") || m.contains("5-nano") -> Pair(0.10, 0.40)
                m.contains("4.1-mini") -> Pair(0.40, 1.60)
                m.contains("5-mini") -> Pair(0.25, 2.00)
                m.contains("gpt-5") -> Pair(1.25, 10.00)
                m.contains("4.1") -> Pair(2.00, 8.00)
                m.startsWith("o1") -> Pair(15.00, 60.00)
                m.startsWith("o3") || m.startsWith("o4") -> Pair(1.10, 4.40)
                else -> Pair(2.50, 10.00)
            }
            ProviderType.CLAUDE -> when {
                m.contains("fable-5-2") || m.contains("mythos-5-2") -> Pair(8.00, 40.00)
                m.contains("fable") || m.contains("mythos") -> Pair(10.00, 50.00)
                m.contains("opus-5-5") || m.contains("opus-5-6") -> Pair(4.00, 20.00)
                m.contains("opus") -> Pair(5.00, 25.00)
                m.contains("haiku-5") -> Pair(0.10, 0.50)
                m.contains("haiku") -> Pair(1.00, 5.00)
                m.contains("sonnet-5") -> Pair(2.00, 10.00)
                else -> Pair(3.00, 15.00)
            }
            ProviderType.OPENROUTER -> Pair(0.50, 1.50)
            ProviderType.GROQ, ProviderType.LOCAL -> Pair(0.0, 0.0)
        }
        val cacheReadFactor = when {
            m.contains("fable-5-1") || m.contains("fable-5-2") || m.contains("mythos-5-1") || m.contains("mythos-5-2") -> 0.025
            m.contains("opus-5-5") || m.contains("opus-5-6") || m.contains("sonnet-5-5") || m.contains("sonnet-5-6") -> 0.05
            else -> 0.1
        }
        val uncached = (promptTokens - cacheWriteTokens - cacheReadTokens).coerceAtLeast(0)
        val billedPrompt = uncached + cacheWriteTokens * 1.25 + cacheReadTokens * cacheReadFactor
        return (billedPrompt * promptRatePerM + completionTokens * completionRatePerM) / 1_000_000.0
    }

    fun extractToolCallFromText(content: String): LlmResponse.Action? {
        val p1 = Pattern.compile("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```")
        val m1 = p1.matcher(content)
        while (m1.find()) {
            val jsonCandidate = m1.group(1) ?: continue
            try {
                val obj = JSONObject(jsonCandidate)
                if (obj.has("tool")) {
                    val toolName = obj.getString("tool")
                    val argsMap = mutableMapOf<String, String>()
                    if (obj.has("args")) {
                        val argsObj = obj.getJSONObject("args")
                        argsObj.keys().forEach { k -> argsMap[k] = argsObj.optString(k) }
                    } else if (obj.has("command")) {
                        argsMap["command"] = obj.getString("command")
                    }
                    val thought = content.substring(0, m1.start()).trim()
                    return LlmResponse.Action(
                        thought = thought,
                        toolCall = ToolCall(name = toolName, arguments = argsMap)
                    )
                }
            } catch (e: Exception) {
                // Ignore parse errors
            }
        }
        return null
    }

    private fun isReasoningModel(model: String): Boolean {
        val m = model.lowercase().substringAfterLast('/')
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.startsWith("gpt-5")
    }
}
