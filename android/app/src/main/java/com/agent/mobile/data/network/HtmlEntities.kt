package com.agent.mobile.data.network

/** Decodes the HTML entities web pages actually use (named, decimal and hexadecimal) in one pass. */
internal object HtmlEntities {
    private val ENTITY = Regex("&(#[xX][0-9a-fA-F]{1,6}|#\\d{1,7}|[a-zA-Z][a-zA-Z0-9]{1,9});")

    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "auml" to "ä", "ouml" to "ö", "uuml" to "ü", "Auml" to "Ä", "Ouml" to "Ö", "Uuml" to "Ü", "szlig" to "ß",
        "eacute" to "é", "egrave" to "è", "ecirc" to "ê", "agrave" to "à", "aacute" to "á", "acirc" to "â",
        "ccedil" to "ç", "ntilde" to "ñ", "oacute" to "ó", "uacute" to "ú", "iacute" to "í",
        "euro" to "€", "pound" to "£", "cent" to "¢", "sect" to "§", "deg" to "°", "copy" to "©", "reg" to "®", "trade" to "™",
        "ndash" to "–", "mdash" to "—", "hellip" to "…", "middot" to "·", "bull" to "•", "times" to "×", "plusmn" to "±",
        "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“", "rdquo" to "”", "bdquo" to "„",
        "laquo" to "«", "raquo" to "»", "larr" to "←", "rarr" to "→", "shy" to "", "thinsp" to " ", "ensp" to " ", "emsp" to " "
    )

    /** Each entity is decoded once, so an escaped entity (`&amp;lt;`) stays readable as `&lt;`. */
    fun decode(text: String): String = ENTITY.replace(text) { m ->
        val name = m.groupValues[1]
        val code = when {
            !name.startsWith("#") -> return@replace NAMED[name] ?: m.value
            name[1] == 'x' || name[1] == 'X' -> name.substring(2).toIntOrNull(16)
            else -> name.substring(1).toIntOrNull()
        }
        when {
            code == null || code == 0 || !Character.isValidCodePoint(code) -> m.value
            code == 0xA0 -> " "
            else -> String(Character.toChars(code))
        }
    }
}
