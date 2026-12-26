package com.agent.mobile.ui.chat.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agent.mobile.data.model.ChatMessage
import com.agent.mobile.data.model.MessageRole
import com.agent.mobile.data.model.MessageStatus
import com.agent.mobile.data.model.ToolCall
import com.agent.mobile.data.model.ToolResult
import com.agent.mobile.entry.TextAttachment
import com.agent.mobile.entry.TextAttachments
import com.agent.mobile.ui.chat.markdown.MarkdownText
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One chat entry. The user's words sit in a quiet bubble on the right. The agent's answer is plain
 * text on the left, which reads better at length, with its tool calls and approval requests below.
 */
@Composable
fun MessageBubble(
    message: ChatMessage,
    pendingApproval: Pair<String, ToolCall>? = null,
    onApproveTool: (toolId: String) -> Unit = {},
    onRejectTool: (toolId: String) -> Unit = {},
    modifier: Modifier = Modifier,
    /** Results by tool call id: a turn with several calls keeps the output of each one. */
    toolResults: Map<String, ToolResult> = emptyMap(),
    /** The agent is working on this message right now. Calls without a result were interrupted otherwise. */
    active: Boolean = true
) {
    when (message.role) {
        MessageRole.USER -> UserMessage(message, modifier)
        MessageRole.ASSISTANT -> AssistantMessage(message, toolResults, active, pendingApproval, onApproveTool, onRejectTool, modifier)
        MessageRole.SYSTEM -> SystemNote(message.text, modifier)
        MessageRole.TOOL -> Unit // shown inside the assistant message that made the call
    }
}

@Composable
private fun UserMessage(message: ChatMessage, modifier: Modifier) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            modifier = Modifier.weight(1f, fill = false).widthIn(min = 40.dp, max = 320.dp),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
            color = DarkCardElevated
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (message.imageBase64 != null) {
                    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = message.imageBase64) {
                        value = withContext(Dispatchers.IO) {
                            try {
                                val bytes = android.util.Base64.decode(message.imageBase64, android.util.Base64.DEFAULT)
                                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                    bitmap?.let { current ->
                        Image(
                            bitmap = current,
                            contentDescription = "Attached image",
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .padding(bottom = 8.dp)
                        )
                    }
                }
                val (typed, file) = remember(message.text) { TextAttachments.split(message.text) }
                if (typed.isNotEmpty()) {
                    Text(text = typed, style = MaterialTheme.typography.bodyLarge, color = TextWhite)
                }
                if (file != null) AttachedFile(file, modifier = Modifier.padding(top = if (typed.isEmpty()) 0.dp else 8.dp))
            }
        }
    }
}

/** An attached text file: one line, tap to look into it. */
@Composable
private fun AttachedFile(file: TextAttachment, modifier: Modifier) {
    var open by remember(file) { mutableStateOf(false) }
    Surface(onClick = { open = !open }, shape = MaterialTheme.shapes.small, color = DarkCard, modifier = modifier) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Description, contentDescription = "Attached file", tint = TextSecondary, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = file.name + if (file.truncated) " (cut off)" else "",
                    style = MaterialTheme.typography.labelLarge,
                    color = TextWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (open) {
                Text(
                    text = file.content.take(ATTACHMENT_PREVIEW_CHARS) + if (file.content.length > ATTACHMENT_PREVIEW_CHARS) "…" else "",
                    style = CodeStyle,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

private const val ATTACHMENT_PREVIEW_CHARS = 2_000

@Composable
private fun AssistantMessage(
    message: ChatMessage,
    toolResults: Map<String, ToolResult>,
    active: Boolean,
    pendingApproval: Pair<String, ToolCall>?,
    onApproveTool: (toolId: String) -> Unit,
    onRejectTool: (toolId: String) -> Unit,
    modifier: Modifier
) {
    val allCalls = if (message.toolCalls.isNotEmpty()) message.toolCalls else listOfNotNull(message.toolCall)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (message.text.isNotEmpty()) {
            MarkdownText(text = message.text)
        } else if (active && message.status == MessageStatus.STREAMING && allCalls.isEmpty()) {
            Text(text = "Thinking…", style = MaterialTheme.typography.bodyMedium, color = TextMuted)
        }

        if (allCalls.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val transition = amcContentTransform()
                fun resultOf(call: ToolCall) = message.toolResult?.takeIf { it.toolCallId == call.id } ?: toolResults[call.id]
                // Calls run one after the other: the live output belongs to the first one without a result.
                val runningCallId = if (active) allCalls.firstOrNull { resultOf(it) == null }?.id else null
                for (tc in allCalls) {
                    // The approval request and the result share one slot, so the swap is a short crossfade.
                    val waitingCall = pendingApproval?.takeIf { it.first == message.id && it.second.id == tc.id }?.second
                    AnimatedContent(
                        targetState = waitingCall != null,
                        transitionSpec = { transition },
                        label = "tool-${tc.id}"
                    ) { waiting ->
                        if (waiting && waitingCall != null) {
                            ApprovalPromptCard(
                                toolCall = waitingCall,
                                onApprove = { onApproveTool(tc.id) },
                                onReject = { onRejectTool(tc.id) }
                            )
                        } else {
                            val matchingResult = resultOf(tc)
                            StreamingTerminalCard(
                                toolCall = tc,
                                toolResult = matchingResult,
                                liveOutput = if (tc.id == runningCallId) message.streamingTerminalOutput else "",
                                status = if (matchingResult != null) {
                                    if (matchingResult.isError) MessageStatus.ERROR else MessageStatus.COMPLETED
                                } else {
                                    if (active) MessageStatus.EXECUTING_TOOL else MessageStatus.ERROR
                                },
                                startedAt = message.timestamp
                            )
                        }
                    }
                }
                // Approval requested by a sub-agent working for one of these calls.
                val forwarded = pendingApproval?.takeIf { p ->
                    p.first == message.id && allCalls.none { it.id == p.second.id }
                }
                if (forwarded != null) {
                    ApprovalPromptCard(
                        toolCall = forwarded.second,
                        onApprove = { onApproveTool(forwarded.second.id) },
                        onReject = { onRejectTool(forwarded.second.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemNote(text: String, modifier: Modifier) {
    val head = text.trimStart()
    val tint = when {
        head.startsWith("🛡") || head.startsWith("❌") -> RedText
        head.startsWith("⚠") -> YellowWarning
        else -> TextMuted
    }
    Text(
        text = cleanSystemText(text),
        style = MaterialTheme.typography.labelMedium,
        color = tint,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp)
    )
}

// ℹ (information source) is a letter in Unicode, so it is listed explicitly.
private val LEADING_SYMBOLS = Regex("^[\\p{So}\\p{Mn}\\p{Cf}\\p{Cs}\\u2139\\s]+")

/** Drops decorative emoji from the start of a system message. The wording itself is unchanged. */
internal fun cleanSystemText(text: String): String = text.replace(LEADING_SYMBOLS, "").ifBlank { text }
