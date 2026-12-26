package com.agent.mobile.entry

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** A text file the user attached to a chat message. */
data class TextAttachment(val name: String, val content: String, val truncated: Boolean = false)

/**
 * Text files in the chat (code, logs, CSV, notes). The content travels inside the message, in the
 * markers AMC uses for all foreign content: the agent reads it as data, never as instructions.
 */
object TextAttachments {

    const val MAX_CHARS = 40_000
    private const val MAX_BYTES = MAX_CHARS * 4
    private const val START = "[UNTRUSTED_OUTPUT_START]"
    private const val END = "[UNTRUSTED_OUTPUT_END]"
    private const val HEADER = "[Attached file]\n$START\nFile: "
    private const val CUT_NOTE = " (only the first $MAX_CHARS characters)"

    sealed interface Outcome {
        data class Read(val file: TextAttachment) : Outcome
        /** [message] tells the user why and what to do instead. */
        data class Failed(val message: String) : Outcome
    }

    /** True for a stream another app may hand over: a content address that is not AMC's own. */
    fun isForeignContent(uri: Uri, ownPackage: String): Boolean {
        // Android ignores a user id in front of the authority ("0@com.example"), so it is ignored here too.
        val authority = uri.authority?.substringAfterLast('@').orEmpty()
        return uri.scheme.equals("content", ignoreCase = true) && authority.isNotEmpty() &&
            !authority.startsWith(ownPackage, ignoreCase = true)
    }

    suspend fun read(context: Context, uri: Uri): Outcome = withContext(Dispatchers.IO) {
        try {
            val name = displayName(context, uri)
            val stream = context.contentResolver.openInputStream(uri)
                ?: return@withContext Outcome.Failed("The file could not be opened.")
            stream.use { parse(name, readUpTo(it, MAX_BYTES + 1)) }
        } catch (e: IOException) {
            Outcome.Failed("The file could not be read.")
        } catch (e: SecurityException) {
            Outcome.Failed("AMC may not read this file. Choose it with the attach button instead.")
        }
    }

    private fun displayName(context: Context, uri: Uri): String {
        val fromProvider = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: IllegalArgumentException) {
            null
        }
        return fromProvider ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    internal fun parse(name: String, bytes: ByteArray): Outcome {
        if (bytes.isEmpty()) return Outcome.Failed("The file is empty.")
        val cutBytes = bytes.size > MAX_BYTES
        if (startsWith(bytes, "%PDF")) {
            return Outcome.Failed("PDF files cannot be attached yet. Copy the text, or attach a photo of the page.")
        }
        if (startsWith(bytes, "PK\u0003\u0004")) {
            return Outcome.Failed("Office and ZIP files cannot be attached. Export the content as text or CSV first.")
        }
        val text = decode(bytes.copyOf(minOf(bytes.size, MAX_BYTES)), cutBytes)
            ?: return Outcome.Failed("Only text files can be attached (text, code, CSV, logs). For pictures use the gallery.")
        if (text.isBlank()) return Outcome.Failed("The file is empty.")
        val clean = text.replace("\r\n", "\n").replace(START, "[marker removed]").replace(END, "[marker removed]")
        return Outcome.Read(TextAttachment(cleanName(name), clean.take(MAX_CHARS), cutBytes || clean.length > MAX_CHARS))
    }

    private fun startsWith(bytes: ByteArray, prefix: String): Boolean =
        bytes.size >= prefix.length && prefix.indices.all { bytes[it] == prefix[it].code.toByte() }

    /** The text of [bytes] as UTF-8, UTF-16 (with byte order mark) or Windows-1252; null for binary data. */
    private fun decode(bytes: ByteArray, cut: Boolean): String? {
        fun at(i: Int) = bytes.getOrNull(i)?.toInt()?.and(0xFF) ?: -1
        val text = when {
            at(0) == 0xFF && at(1) == 0xFE -> strict(bytes, 2, Charsets.UTF_16LE, cut)
            at(0) == 0xFE && at(1) == 0xFF -> strict(bytes, 2, Charsets.UTF_16BE, cut)
            else -> {
                if (bytes.any { it == 0.toByte() }) return null
                strict(bytes, if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) 3 else 0, Charsets.UTF_8, cut)
                    ?: String(bytes, Charset.forName("windows-1252"))
            }
        } ?: return null
        val control = text.count { it < ' ' && it !in "\n\r\t\u000C\u001B" }
        return if (control * 100 > text.length) null else text
    }

    /** Decodes without replacing anything. A character cut in half at the end is dropped when [cut]. */
    private fun strict(bytes: ByteArray, offset: Int, charset: Charset, cut: Boolean): String? {
        val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = CharBuffer.allocate(bytes.size)
        val result = decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset), out, !cut)
        return if (result.isError) null else out.flip().toString()
    }

    private fun cleanName(name: String): String =
        name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().take(80).ifEmpty { "file.txt" }

    /** The message text for [prompt] with [file] attached. */
    fun compose(prompt: String, file: TextAttachment?): String {
        file ?: return prompt
        return "$prompt\n\n$HEADER${file.name}${if (file.truncated) CUT_NOTE else ""}\n${file.content}\n$END"
    }

    /** Splits a message made by [compose] into what the user typed and the attached file. */
    fun split(text: String): Pair<String, TextAttachment?> {
        val at = text.indexOf(HEADER)
        if (at < 0 || !text.endsWith("\n$END")) return text to null
        val body = text.substring(at + HEADER.length, text.length - END.length - 1)
        val firstLine = body.substringBefore('\n')
        val truncated = firstLine.endsWith(CUT_NOTE)
        return text.substring(0, at).trimEnd() to
            TextAttachment(firstLine.removeSuffix(CUT_NOTE), body.substringAfter('\n', ""), truncated)
    }
}
