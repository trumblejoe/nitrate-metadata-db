package dev.nitrate.metadata

import java.net.URLEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Pictures on Wikimedia Commons, which Wikidata names on its items: a film's or series' poster
// (P3383) and logo (P154), a person's photo (P18). The database links to them and never copies
// them; it keeps each one's license and author, as its Commons page states them, so whoever shows
// the picture can credit it. Commons holds only freely licensed files, and a file whose license
// isn't one we may link to (ALLOWED_IMAGE_LICENSES) is left out.

internal const val COMMONS = "wikimedia-commons"

/** What Commons says about a file: its license (as [ALLOWED_IMAGE_LICENSES] names it), author and size. */
internal data class CommonsFile(val license: String, val author: String?, val width: Int?, val height: Int?)

class Commons(private val http: Http) {
    private val cache = hashMapOf<String, CommonsFile?>()

    /** The files among [names] (without `File:`) with a license we may link to, read 50 at a time. */
    internal fun files(names: Collection<String>): Map<String, CommonsFile> {
        names.filter { it !in cache }.distinct().chunked(50).forEach { chunk ->
            val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2&maxlag=5" +
                "&prop=imageinfo&iiprop=extmetadata%7Csize&iiextmetadatafilter=LicenseShortName%7CArtist%7CAttributionRequired" +
                "&titles=" + URLEncoder.encode(chunk.joinToString("|") { "File:$it" }, Charsets.UTF_8)
            val body = http.get(url) ?: return@forEach
            val query = DataJson.parseToJsonElement(body).jsonObject["query"]?.jsonObject ?: return@forEach
            // Commons gives files back under their normalized names (spaces for underscores, a capital first letter).
            val asked = query["normalized"]?.jsonArray.orEmpty().associate { it.jsonObject.string("to") to it.jsonObject.string("from").removePrefix("File:") }
            query["pages"]?.jsonArray.orEmpty().forEach { page ->
                val p = page.jsonObject
                val title = p.string("title").removePrefix("File:")
                val name = asked["File:$title"] ?: title
                cache[name] = p["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject?.let(::parse)
            }
            chunk.forEach { cache.putIfAbsent(it, null) }
        }
        return names.mapNotNull { n -> cache[n]?.let { n to it } }.toMap()
    }

    private fun parse(info: JsonObject): CommonsFile? {
        val meta = info["extmetadata"]?.jsonObject ?: return null
        fun value(key: String) = meta[key]?.jsonObject?.get("value")?.jsonPrimitive?.content
        val license = commonsLicense(value("LicenseShortName")) ?: return null
        val free = license == "CC0" || license == "Public domain"
        // A long "author" is usually a note on why the file is free, not a name: a free file needs no credit,
        // and a name is cut at a word.
        val author = value("Artist")?.let(::withoutMarkup)?.takeIf { it.isNotEmpty() }
            ?.let { if (it.length <= MAX_AUTHOR) it else if (free) null else it.take(MAX_AUTHOR).substringBeforeLast(' ').trimEnd(',', ';', ' ') }
        // A license that asks for credit needs someone to credit.
        if (author == null && !free) return null
        return CommonsFile(license, author, info["width"]?.jsonPrimitive?.content?.toIntOrNull(), info["height"]?.jsonPrimitive?.content?.toIntOrNull())
    }

    private fun JsonObject.string(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()
}

/**
 * A license as Commons names it, in the form [ALLOWED_IMAGE_LICENSES] uses, or null when it isn't
 * one we may link to. Ported licenses (`CC BY-SA 3.0 de`) count as the license they port.
 */
internal fun commonsLicense(name: String?): String? {
    val n = name?.trim()?.replace(Regex("\\s+"), " ") ?: return null
    if (n.equals("Public domain", ignoreCase = true) || n.startsWith("PD", ignoreCase = true)) return "Public domain"
    if (n.equals("CC0", ignoreCase = true) || n.startsWith("CC0 ", ignoreCase = true) || n.startsWith("CC-zero", ignoreCase = true)) return "CC0"
    val m = Regex("^CC[ -](BY(?:-SA)?)[ -]([1-4]\\.[05])(?:[ -][a-z]{2,3}(?:-[a-z]+)?)?$", RegexOption.IGNORE_CASE).find(n) ?: return null
    return "CC ${m.groupValues[1].uppercase()} ${m.groupValues[2]}".takeIf { it in ALLOWED_IMAGE_LICENSES }
}

private const val MAX_AUTHOR = 200

/** Commons' author field without its links and markup, as plain text. */
internal fun withoutMarkup(html: String): String? =
    plainText(html.replace(Regex("<[^>]*>"), " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim())

/** The pictures Wikidata names on [e] of the [kinds] wanted, with what Commons says about them, best first. */
internal fun imagesOf(e: WdEntity, commons: Commons, kinds: Map<String, ImageKind>): List<Image> {
    val named = kinds.flatMap { (property, kind) -> e.strings(property).map { it.trim() to kind } }
        .filter { (file, _) -> COMMONS_FILE.matches(file) }.distinctBy { it.first }
    val found = commons.files(named.map { it.first })
    return named.mapNotNull { (file, kind) -> found[file]?.let { Image(kind, file, it.license, it.author, it.width, it.height) } }
}

/** Wikidata's properties for each kind of picture. */
internal val TITLE_IMAGES = mapOf("P3383" to ImageKind.POSTER, "P154" to ImageKind.LOGO)
internal val PERSON_IMAGES = mapOf("P18" to ImageKind.PHOTO)
