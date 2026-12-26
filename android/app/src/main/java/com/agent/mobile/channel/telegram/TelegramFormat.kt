package com.agent.mobile.channel.telegram

/**
 * Converts the agent's Markdown replies into the small HTML subset Telegram understands and
 * splits long replies into messages below Telegram's 4096 character limit.
 */
object TelegramFormat {
    const val MAX_MESSAGE_CHARS = 3_800

    private val FENCE = Regex("```[a-zA-Z0-9_+-]*\\n?(.*?)```", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_CODE = Regex("`([^`\\n]+)`")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_UNDERSCORE = Regex("(?<![A-Za-z0-9])__(.+?)__(?![A-Za-z0-9])")
    private val HEADING = Regex("^#{1,6}\\s+(.+)$", RegexOption.MULTILINE)
    private val LINK = Regex("\\[([^\\]\\n]+)]\\((https?://[^)\\s]+)\\)")
    private val BULLET = Regex("^(\\s*)[*-]\\s+", RegexOption.MULTILINE)

    fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    /** Markdown (as produced by LLMs) to Telegram HTML. Unknown syntax stays as plain text. */
    fun toHtml(markdown: String): String {
        val placeholders = mutableListOf<String>()
        fun hold(html: String): String {
            placeholders += html
            return "\u0000${placeholders.size - 1}\u0000"
        }
        var s = FENCE.replace(markdown) { m -> hold("<pre>" + escape(m.groupValues[1].trimEnd()) + "</pre>") }
        s = INLINE_CODE.replace(s) { m -> hold("<code>" + escape(m.groupValues[1]) + "</code>") }
        s = LINK.replace(s) { m ->
            hold("<a href=\"" + escape(m.groupValues[2]).replace("\"", "&quot;") + "\">" + escape(m.groupValues[1]) + "</a>")
        }
        s = escape(s)
        s = HEADING.replace(s) { m -> "<b>" + m.groupValues[1].trim() + "</b>" }
        s = BOLD.replace(s) { m -> "<b>" + m.groupValues[1] + "</b>" }
        s = BOLD_UNDERSCORE.replace(s) { m -> "<b>" + m.groupValues[1] + "</b>" }
        s = BULLET.replace(s) { m -> m.groupValues[1] + "• " }
        return Regex("\u0000(\\d+)\u0000").replace(s) { m -> placeholders[m.groupValues[1].toInt()] }
    }

    /**
     * Splits [text] into chunks of at most [max] characters, preferring paragraph and line breaks.
     * A code block that does not fit is closed at the end of a chunk and opened again in the next.
     */
    fun split(text: String, max: Int = MAX_MESSAGE_CHARS): List<String> {
        val chunks = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > max) {
            var chunk = rest.substring(0, cutPoint(rest, max))
            var fence = openFence(chunk)
            if (fence != null && chunk.trim().length + FENCE_END.length > max) {
                chunk = rest.substring(0, cutPoint(rest, max - FENCE_END.length))
                fence = openFence(chunk)
            }
            val tail = rest.substring(chunk.length)
            if (fence == null) {
                chunks += chunk.trim()
                rest = tail.trim()
            } else {
                chunks += chunk.trim() + FENCE_END
                val body = tail.trimStart('\n').trimEnd()
                // Cut right before the closing fence: nothing of the block is left.
                rest = if (body.startsWith("```")) body.removePrefix("```").trim() else "$fence\n$body"
            }
        }
        if (rest.isNotEmpty()) chunks += rest
        return chunks.ifEmpty { listOf("(empty reply)") }
    }

    private const val FENCE_END = "\n```"

    private fun cutPoint(text: String, max: Int): Int {
        val window = text.substring(0, max)
        val cut = listOf(window.lastIndexOf("\n\n"), window.lastIndexOf('\n'), window.lastIndexOf(". "), window.lastIndexOf(' '))
            .firstOrNull { it > max / 2 } ?: max
        // Never between the two halves of an emoji.
        return if (cut > 1 && text[cut - 1].isHighSurrogate()) cut - 1 else cut
    }

    /** The opening line (```lang) of a code block that [chunk] starts but does not finish, or null. */
    private fun openFence(chunk: String): String? {
        var open: String? = null
        for (line in chunk.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("```")) continue
            open = if (open != null) null else if (trimmed.indexOf("```", 3) >= 0) null else trimmed.take(20)
        }
        return open
    }
}
