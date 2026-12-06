package dev.nitrate.metadata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// What text in the data may hold. The database feeds media servers and apps that show its text,
// often in web pages, so text is plain text only: no markup or scripts a page could run (stored
// cross-site scripting), no invisible characters that make text read differently from what it is
// (Trojan Source, spoofed names), and no links, which also keeps fan cuts metadata only. Every
// string in every data file is checked, whoever or whatever wrote it.

private const val MAX_TEXT = 10_000

private val MARKUP = Regex("<\\s*/?\\s*[A-Za-z!?]")
private val ENTITY = Regex("&(#[0-9]+|#[xX][0-9A-Fa-f]+|[A-Za-z][A-Za-z0-9]*);")
private val SCRIPT_URL = Regex("(?i)\\b(javascript|vbscript|data)\\s*:")
private val LINK = Regex("(?i)\\b(https?|ftp|magnet|ed2k|ipfs)\\s*:|\\bwww\\.[a-z0-9-]+\\.|\\.onion\\b")

/** Characters that change how text reads without being seen: bidirectional overrides and isolates, zero-width spaces, byte order marks, line separators. */
private fun invisible(c: Int): Boolean =
    c in 0x202A..0x202E || c in 0x2066..0x2069 || c == 0x200B || c == 0xFEFF || c == 0x2028 || c == 0x2029 || c == 0x061C

private fun control(c: Int): Boolean = (c < 0x20 && c != '\n'.code) || c in 0x7F..0x9F

/**
 * Imported text made safe, or null if it can't be: invisible and control characters removed
 * (Wikipedia's text often has zero-width spaces), spaces tidied; null if it still has markup or a link.
 */
fun plainText(value: String): String? {
    val sb = StringBuilder(value.length)
    for (c in value.codePoints().toArray()) {
        when {
            c == '\n'.code || c == '\t'.code || c == 0x2028 || c == 0x2029 -> sb.append(' ')
            control(c) || invisible(c) -> Unit
            else -> sb.appendCodePoint(c)
        }
    }
    val text = sb.toString().replace(Regex("\\s+"), " ").trim()
    return text.takeIf { it.isNotEmpty() && unsafeText(it) == null }
}

/** Why [value] isn't allowed in the data, or null if it is. [linksAllowed] only for the addresses in data/sources.json. */
fun unsafeText(value: String, linksAllowed: Boolean = false): String? {
    if (value.length > MAX_TEXT) return "longer than $MAX_TEXT characters"
    for (c in value.codePoints().toArray()) {
        if (control(c)) return "holds a control character (U+%04X)".format(c)
        if (invisible(c)) return "holds an invisible formatting character (U+%04X) that can make text read differently from what it is".format(c)
    }
    if (MARKUP.containsMatchIn(value)) return "looks like HTML or XML markup: text must be plain"
    if (ENTITY.containsMatchIn(value)) return "holds an HTML entity (${ENTITY.find(value)!!.value}): write the character itself"
    if (SCRIPT_URL.containsMatchIn(value)) return "holds a script address (${SCRIPT_URL.find(value)!!.value})"
    if (!linksAllowed && LINK.containsMatchIn(value)) return "holds a link (${LINK.find(value)!!.value}): links aren't allowed in the data"
    return null
}

/** Every string in [json] (keys included) that isn't allowed, as (path, reason). Links are allowed only under keys named in [linkKeys]. */
fun unsafeStrings(json: JsonElement, linkKeys: Set<String> = emptySet(), path: String = ""): List<Pair<String, String>> = when (json) {
    is JsonObject -> json.flatMap { (key, value) ->
        val at = if (path.isEmpty()) key else "$path.$key"
        val keyProblem = unsafeText(key)?.let { listOf(at to "key $it") }.orEmpty()
        keyProblem + if (key in linkKeys && value is JsonPrimitive && value.isString) {
            unsafeText(value.content, linksAllowed = true)?.let { listOf(at to it) }.orEmpty()
        } else {
            unsafeStrings(value, linkKeys, at)
        }
    }
    is JsonArray -> json.flatMapIndexed { i, v -> unsafeStrings(v, linkKeys, "$path[$i]") }
    is JsonPrimitive -> if (json.isString) unsafeText(json.content)?.let { listOf(path to it) }.orEmpty() else emptyList()
}
