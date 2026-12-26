package com.agent.mobile.data.repository

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import com.agent.mobile.data.model.*
import com.agent.mobile.data.storage.db.AppDatabase
import com.agent.mobile.data.storage.db.entity.ChatMessageEntity
import com.agent.mobile.data.storage.db.entity.ChatSession
import com.agent.mobile.data.storage.db.entity.CommandAuditEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class ChatRepository(
    private val database: AppDatabase
) {
    val allSessions: Flow<List<ChatSession>> = database.chatSessionDao().getAllSessions()

    /** Tamper-evident log of every tool call (replaces command_audits, whose rows were copied over). */
    val auditLogger = com.agent.mobile.audit.AuditLogger(database)

    fun getMessagesForSession(sessionId: String): Flow<List<ChatMessage>> {
        return database.chatMessageDao().getMessagesForSession(sessionId).map { list ->
            list.map { it.toDomain() }
        }
    }

    suspend fun getMessagesForSessionSync(sessionId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        database.chatMessageDao().getMessagesForSessionSync(sessionId).map { it.toDomain() }
    }

    /** Latest agent runs (background, handed-off chat runs), newest first, for the run overview. */
    fun recentRunsFlow(limit: Int = 30) = database.agentQueueDao().recentRunsFlow(limit)

    suspend fun getSessionById(sessionId: String): ChatSession? = withContext(Dispatchers.IO) {
        database.chatSessionDao().getSessionById(sessionId)
    }

    suspend fun createNewSession(
        title: String = "New chat",
        provider: String = "GEMINI",
        model: String = "gemini-2.0-flash"
    ): ChatSession = withContext(Dispatchers.IO) {
        val session = ChatSession(
            id = UUID.randomUUID().toString(),
            title = title,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            modelProvider = provider,
            modelName = model
        )
        database.chatSessionDao().insertSession(session)
        session
    }

    suspend fun updateSessionTitle(sessionId: String, title: String) = withContext(Dispatchers.IO) {
        database.chatSessionDao().updateTitle(sessionId, title, System.currentTimeMillis())
    }

    suspend fun renameSession(sessionId: String, title: String) = withContext(Dispatchers.IO) {
        database.chatSessionDao().renameSession(sessionId, title)
    }

    suspend fun setPinned(sessionId: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        database.chatSessionDao().setPinned(sessionId, pinned)
    }

    suspend fun deleteMessages(messageIds: List<String>) = withContext(Dispatchers.IO) {
        // SQLite limits the number of variables per statement.
        messageIds.chunked(500).forEach { database.chatMessageDao().deleteMessagesByIds(it) }
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        database.chatSessionDao().deleteSessionById(sessionId)
    }

    suspend fun saveMessage(sessionId: String, message: ChatMessage) = withContext(Dispatchers.IO) {
        database.chatMessageDao().insertMessage(message.toEntity(sessionId))
        database.chatSessionDao().touchSession(sessionId = sessionId, updatedAt = System.currentTimeMillis())
    }

    suspend fun saveMessages(sessionId: String, messages: List<ChatMessage>) = withContext(Dispatchers.IO) {
        database.chatMessageDao().insertMessages(messages.map { it.toEntity(sessionId) })
        database.chatSessionDao().touchSession(sessionId = sessionId, updatedAt = System.currentTimeMillis())
    }

    suspend fun addMetrics(
        sessionId: String,
        promptTokens: Int,
        completionTokens: Int,
        cost: Double
    ) = withContext(Dispatchers.IO) {
        database.chatSessionDao().addMetrics(sessionId, promptTokens, completionTokens, cost, System.currentTimeMillis())
    }

    suspend fun searchMessages(query: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        database.chatMessageDao().searchMessages(query).map { it.toDomain() }
    }

    /** One match of [searchHistory]. */
    data class HistoryHit(
        val sessionId: String,
        val sessionTitle: String,
        val role: MessageRole,
        val text: String,
        val timestamp: Long,
        val messageId: String = ""
    )

    /**
     * Searches earlier conversations (user and agent messages, not tool output) for [query],
     * newest first. Used by the agent's `search_history` tool.
     */
    suspend fun searchHistory(query: String, limit: Int = 8, excludeSessionId: String? = null): List<HistoryHit> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isEmpty()) return@withContext emptyList()
            val rows = database.chatMessageDao().searchConversationText(q, excludeSessionId ?: "", limit.coerceIn(1, 30))
            val titles = mutableMapOf<String, String>()
            rows.map { row ->
                val title = titles.getOrPut(row.sessionId) {
                    database.chatSessionDao().getSessionById(row.sessionId)?.title ?: "Chat"
                }
                HistoryHit(
                    sessionId = row.sessionId,
                    sessionTitle = title,
                    role = try { MessageRole.valueOf(row.role) } catch (e: Exception) { MessageRole.USER },
                    text = row.text,
                    timestamp = row.timestamp,
                    messageId = row.id
                )
            }
        }

    suspend fun recordAudit(audit: CommandAuditEntity) = withContext(Dispatchers.IO) {
        database.commandAuditDao().insertAudit(audit)
    }

    suspend fun clearAudits() = withContext(Dispatchers.IO) {
        database.commandAuditDao().clearAudits()
    }

    fun generateConciseTitle(userPrompt: String): String {
        val clean = userPrompt.trim()
            .replace(Regex("^[#!?/><*+\\s]+"), "")
            .lines().firstOrNull()?.trim() ?: "New chat"

        return if (clean.length <= 35) {
            clean.ifEmpty { "New chat" }
        } else {
            val cut = clean.substring(0, 32)
            val lastSpace = cut.lastIndexOf(' ')
            if (lastSpace in 15..32) {
                "${cut.substring(0, lastSpace)}..."
            } else {
                "$cut..."
            }
        }
    }

    fun exportToMarkdown(session: ChatSession, messages: List<ChatMessage>): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ENGLISH)
        val sb = StringBuilder()
        sb.append("# ${session.title}\n\n")
        sb.append("- **Session ID:** `${session.id}`\n")
        sb.append("- **Created:** ${dateFormat.format(Date(session.createdAt))}\n")
        sb.append("- **Model:** ${session.modelProvider} (${session.modelName})\n")
        sb.append("- **Tokens:** Prompt: ${session.totalPromptTokens} | Completion: ${session.totalCompletionTokens}\n")
        sb.append("- **Estimated cost:** \$${String.format(Locale.US, "%.5f", session.estimatedCostUsd)}\n\n")
        sb.append("---\n\n")

        for (m in messages) {
            val time = dateFormat.format(Date(m.timestamp))
            when (m.role) {
                MessageRole.USER -> {
                    sb.append("### 👤 User ($time)\n\n${m.text}\n\n")
                }
                MessageRole.ASSISTANT -> {
                    sb.append("### 🤖 AMC Agent ($time)\n\n")
                    if (m.text.isNotEmpty()) {
                        sb.append("${m.text}\n\n")
                    }
                    val calls = m.toolCalls.ifEmpty { listOfNotNull(m.toolCall) }
                    for (call in calls) {
                        sb.append("**Tool `${call.name}`:**\n```bash\n${com.agent.mobile.agent.AgentTools.describe(call)}\n```\n\n")
                    }
                }
                MessageRole.TOOL -> {
                    sb.append("### 💻 Terminal output ($time)\n\n")
                    val out = m.toolResult?.stdout?.ifEmpty { null } ?: m.text
                    if (out.isNotEmpty()) {
                        sb.append("```bash\n$out\n```\n\n")
                    }
                    if (!m.toolResult?.stderr.isNullOrEmpty()) {
                        sb.append("**Error / stderr:**\n```bash\n${m.toolResult?.stderr}\n```\n\n")
                    }
                    if (m.toolResult != null && m.toolResult.exitCode != 0) {
                        sb.append("**Exit code:** `${m.toolResult.exitCode}`\n\n")
                    }
                }
                MessageRole.SYSTEM -> {
                    sb.append("### ℹ️ System ($time)\n\n${m.text}\n\n")
                }
            }
            if (m.imageBase64 != null) {
                sb.append("🖼️ *[Attached image: ${m.imageMimeType ?: "image/jpeg"}]*\n\n")
            }
        }
        return sb.toString()
    }

    fun exportToJson(session: ChatSession, messages: List<ChatMessage>): String {
        val root = JSONObject()
        root.put("id", session.id)
        root.put("title", session.title)
        root.put("created_at", session.createdAt)
        root.put("updated_at", session.updatedAt)
        root.put("provider", session.modelProvider)
        root.put("model", session.modelName)
        root.put("prompt_tokens", session.totalPromptTokens)
        root.put("completion_tokens", session.totalCompletionTokens)
        root.put("cost_usd", session.estimatedCostUsd)

        val msgsArr = JSONArray()
        for (m in messages) {
            val mObj = JSONObject()
            mObj.put("id", m.id)
            mObj.put("role", m.role.name)
            mObj.put("text", m.text)
            mObj.put("timestamp", m.timestamp)
            mObj.put("status", m.status.name)
            val allCalls = if (m.toolCalls.isNotEmpty()) m.toolCalls else if (m.toolCall != null) listOf(m.toolCall) else emptyList()
            if (allCalls.isNotEmpty()) {
                val tcArr = JSONArray()
                for (tc in allCalls) {
                    tcArr.put(JSONObject().apply {
                        put("id", tc.id)
                        put("name", tc.name)
                        put("command", com.agent.mobile.agent.AgentTools.describe(tc))
                        put("arguments", JSONObject(tc.arguments))
                        put("risk_level", tc.riskLevel)
                        put("risk_reason", tc.riskReason)
                        if (tc.thoughtSignature != null) {
                            put("thought_signature", tc.thoughtSignature)
                        }
                    })
                }
                mObj.put("tool_calls", tcArr)
                mObj.put("tool_call", tcArr.getJSONObject(0))
            }
            if (m.toolResult != null) {
                mObj.put("tool_result", JSONObject().apply {
                    put("tool_call_id", m.toolResult.toolCallId)
                    put("command", m.toolResult.command)
                    put("stdout", m.toolResult.stdout)
                    put("stderr", m.toolResult.stderr)
                    put("exit_code", m.toolResult.exitCode)
                    put("is_error", m.toolResult.isError)
                })
            }
            if (m.imageBase64 != null) {
                mObj.put("image_base64", m.imageBase64)
                mObj.put("image_mime_type", m.imageMimeType)
            }
            if (m.streamingTerminalOutput.isNotEmpty()) {
                mObj.put("streaming_output", m.streamingTerminalOutput)
            }
            msgsArr.put(mObj)
        }
        root.put("messages", msgsArr)
        return root.toString(2)
    }

    suspend fun saveExportToUri(
        context: Context,
        uri: Uri,
        content: String
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                os.write(content.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            true
        } catch (e: Exception) {
            Log.e("ChatRepository", "Failed to write export to URI: ${e.message}", e)
            false
        }
    }

    suspend fun saveExportFile(
        context: Context,
        filename: String,
        content: String
    ): File = withContext(Dispatchers.IO) {
        val docsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: context.filesDir
        if (!docsDir.exists()) docsDir.mkdirs()
        val file = File(docsDir, filename)
        file.writeText(content, Charsets.UTF_8)
        file
    }

    private fun ChatMessage.toEntity(sessionId: String): ChatMessageEntity {
        val allCalls = if (toolCalls.isNotEmpty()) toolCalls else if (toolCall != null) listOf(toolCall) else emptyList()
        val toolCallJson = if (allCalls.isNotEmpty()) {
            val arr = JSONArray()
            for (tc in allCalls) {
                arr.put(JSONObject().apply {
                    put("id", tc.id)
                    put("name", tc.name)
                    put("arguments", JSONObject(tc.arguments))
                    put("rawJson", tc.rawJson)
                    put("riskLevel", tc.riskLevel)
                    put("riskReason", tc.riskReason)
                    if (tc.thoughtSignature != null) {
                        put("thoughtSignature", tc.thoughtSignature)
                    }
                })
            }
            arr.toString()
        } else null

        val toolResultJson = toolResult?.let { tr ->
            JSONObject().apply {
                put("toolCallId", tr.toolCallId)
                put("command", tr.command)
                put("toolName", tr.toolName)
                put("stdout", tr.stdout)
                put("stderr", tr.stderr)
                put("exitCode", tr.exitCode)
                put("isError", tr.isError)
            }.toString()
        }

        return ChatMessageEntity(
            id = id,
            sessionId = sessionId,
            role = role.name,
            text = text,
            toolCallJson = toolCallJson,
            toolResultJson = toolResultJson,
            streamingTerminalOutput = streamingTerminalOutput,
            timestamp = timestamp,
            status = status.name,
            imageBase64 = imageBase64,
            imageMimeType = imageMimeType
        )
    }

    private fun ChatMessageEntity.toDomain(): ChatMessage {
        val parsedRole = try {
            MessageRole.valueOf(role)
        } catch (e: Exception) {
            MessageRole.ASSISTANT
        }

        val parsedStatus = try {
            MessageStatus.valueOf(status)
        } catch (e: Exception) {
            MessageStatus.COMPLETED
        }

        val parsedToolCalls = toolCallJson?.let { jsonStr ->
            try {
                val trimmed = jsonStr.trim()
                if (trimmed.startsWith("[")) {
                    val arr = JSONArray(trimmed)
                    val list = mutableListOf<ToolCall>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val argsMap = mutableMapOf<String, String>()
                        val argsObj = obj.optJSONObject("arguments")
                        argsObj?.keys()?.forEach { k ->
                            argsMap[k] = argsObj.optString(k, "")
                        }
                        val sig = if (obj.has("thoughtSignature") && !obj.isNull("thoughtSignature")) {
                            obj.getString("thoughtSignature")
                        } else null
                        list.add(
                            ToolCall(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                name = obj.optString("name", "execute_command"),
                                arguments = argsMap,
                                rawJson = obj.optString("rawJson", ""),
                                riskLevel = obj.optString("riskLevel", "LOW"),
                                riskReason = obj.optString("riskReason", ""),
                                thoughtSignature = sig
                            )
                        )
                    }
                    list
                } else {
                    val obj = JSONObject(trimmed)
                    val argsMap = mutableMapOf<String, String>()
                    val argsObj = obj.optJSONObject("arguments")
                    argsObj?.keys()?.forEach { k ->
                        argsMap[k] = argsObj.optString(k, "")
                    }
                    val sig = if (obj.has("thoughtSignature") && !obj.isNull("thoughtSignature")) {
                        obj.getString("thoughtSignature")
                    } else null
                    listOf(
                        ToolCall(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            name = obj.optString("name", "execute_command"),
                            arguments = argsMap,
                            rawJson = obj.optString("rawJson", ""),
                            riskLevel = obj.optString("riskLevel", "LOW"),
                            riskReason = obj.optString("riskReason", ""),
                            thoughtSignature = sig
                        )
                    )
                }
            } catch (e: Exception) {
                emptyList()
            }
        } ?: emptyList()

        val parsedToolResult = toolResultJson?.let { jsonStr ->
            try {
                val obj = JSONObject(jsonStr)
                ToolResult(
                    toolCallId = obj.optString("toolCallId", ""),
                    command = obj.optString("command", ""),
                    toolName = obj.optString("toolName", "execute_command"),
                    stdout = obj.optString("stdout", ""),
                    stderr = obj.optString("stderr", ""),
                    exitCode = obj.optInt("exitCode", 0),
                    isError = obj.optBoolean("isError", false)
                )
            } catch (e: Exception) {
                null
            }
        }

        return ChatMessage(
            id = id,
            role = parsedRole,
            text = text,
            toolCall = parsedToolCalls.firstOrNull(),
            toolCalls = parsedToolCalls,
            toolResult = parsedToolResult,
            streamingTerminalOutput = streamingTerminalOutput,
            timestamp = timestamp,
            status = parsedStatus,
            imageBase64 = imageBase64,
            imageMimeType = imageMimeType
        )
    }
}
