package dev.nitrate.metadata

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Reading Wikidata and Wikipedia, politely: one request at a time, with a pause between requests to
// the same site, and waiting as long as the server asks when it says to slow down (HTTP 429 and
// Retry-After). Each site's pause adapts: it doubles after a 429 and shrinks back slowly while
// requests go through, so a run settles just under the site's limit instead of hitting it and
// being made to wait out a long penalty.

/** Identifies the importer to Wikimedia. Their policy asks for contact details: set NMDB_USER_AGENT to include yours. */
internal val USER_AGENT = System.getenv("NMDB_USER_AGENT")?.takeIf { it.isNotBlank() }
    ?: "nmdb-import/0.1 (open media metadata importer)"

/** How long to wait between requests to one site: at least [base], doubled after each 429, down 10% after each success. */
internal class Pace(private val base: Long, private val max: Long = 8_000) {
    var millis = base
        private set

    fun slowDown() {
        millis = (millis * 2).coerceIn(base, max)
    }

    fun success() {
        millis = (millis * 9 / 10).coerceAtLeast(base)
    }
}

open class Http(private val pause: Duration = Duration.ofMillis(500)) {
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build()
    private val last = hashMapOf<String, Long>()
    private val paces = hashMapOf<String, Pace>()

    /** The body of [url], or null if it doesn't exist (404). */
    open fun get(url: String, accept: String = "application/json"): String? {
        val host = URI(url).host
        val pace = paces.getOrPut(host) { Pace(pause.toMillis()) }
        repeat(8) { attempt ->
            val wait = (last[host] ?: 0L) + pace.millis - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            val request = HttpRequest.newBuilder(URI(url)).header("User-Agent", USER_AGENT).header("Accept", accept)
                .timeout(Duration.ofSeconds(90)).GET().build()
            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: java.io.IOException) {
                if (attempt == 7) throw e
                Thread.sleep(2000L shl attempt)
                return@repeat
            } finally {
                last[host] = System.currentTimeMillis()
            }
            when (response.statusCode()) {
                200 -> return response.body().also { pace.success() }
                404 -> return null.also { pace.success() }
                429, 500, 502, 503, 504 -> {
                    if (response.statusCode() == 429) pace.slowDown()
                    val asked = response.headers().firstValue("Retry-After").map { it.toLongOrNull() }.orElse(null)
                    val seconds = maxOf(asked ?: (2L shl attempt), 1L shl attempt)
                    System.err.println("  ${response.statusCode()} from $host, waiting ${seconds}s (then one request every ${pace.millis} ms)")
                    Thread.sleep(seconds.coerceIn(1, 300) * 1000)
                }
                else -> error("HTTP ${response.statusCode()} for $url")
            }
        }
        error("gave up on $url")
    }
}

/** A Wikidata value: an item, a string or external id, a point in time, a quantity, or text in a language. */
sealed interface WdValue {
    data class Item(val id: String) : WdValue
    data class Str(val value: String) : WdValue
    /** [time] like `+2017-05-02T00:00:00Z`; [precision] 9 = year, 10 = month, 11 = day. */
    data class Time(val time: String, val precision: Int) : WdValue {
        /** `2017-05-02`, `2017-05` or `2017`, as precise as Wikidata knows it; null for dates before year 1. */
        fun partial(): String? {
            if (!time.startsWith("+")) return null
            val date = time.substring(1, 11)
            return when {
                precision >= 11 -> date
                precision == 10 -> date.substring(0, 7)
                precision == 9 -> date.substring(0, 4)
                else -> null
            }
        }

        /** The day, only if Wikidata knows it to the day. */
        fun day(): String? = if (precision >= 11) partial() else null
    }
    data class Quantity(val amount: String, val unit: String) : WdValue
    data class Text(val text: String, val language: String) : WdValue
}

class Statement(val value: WdValue?, val qualifiers: Map<String, List<WdValue>>) {
    fun qualifier(property: String): WdValue? = qualifiers[property]?.firstOrNull()
}

class WdEntity(
    val id: String,
    val labels: Map<String, String>,
    val aliases: Map<String, List<String>>,
    private val claims: Map<String, List<Statement>>,
    /** Wikipedia (and other) article titles by site, e.g. `enwiki`. */
    val sitelinks: Map<String, String>,
) {
    /** The best statements for [property]: the preferred ones if any are, else all but deprecated ones. */
    fun statements(property: String): List<Statement> = claims[property].orEmpty()

    fun values(property: String): List<WdValue> = statements(property).mapNotNull { it.value }
    fun items(property: String): List<String> = values(property).filterIsInstance<WdValue.Item>().map { it.id }
    fun strings(property: String): List<String> = values(property).filterIsInstance<WdValue.Str>().map { it.value }
    fun times(property: String): List<WdValue.Time> = values(property).filterIsInstance<WdValue.Time>()

    /** A label for display: English, else the multilingual default, else any. */
    fun label(vararg preferred: String): String? =
        preferred.firstNotNullOfOrNull { labels[it] } ?: labels["en"] ?: labels["mul"] ?: labels.values.firstOrNull()

    companion object {
        fun parse(json: JsonObject): WdEntity? {
            if (json["missing"] != null) return null
            val id = json.getValue("id").jsonPrimitive.content
            val labels = (json["labels"] as? JsonObject).orEmpty().mapValues { it.value.jsonObject.getValue("value").jsonPrimitive.content }
                .mapNotNull { (k, v) -> plainText(v)?.let { k to it } }.toMap()
            val aliases = (json["aliases"] as? JsonObject).orEmpty().mapValues { (_, list) -> list.jsonArray.mapNotNull { plainText(it.jsonObject.getValue("value").jsonPrimitive.content) } }
            val claims = (json["claims"] as? JsonObject).orEmpty().mapValues { (_, list) ->
                val all = list.jsonArray.map { it.jsonObject }
                val ranked = all.filter { it["rank"]?.jsonPrimitive?.content == "preferred" }.ifEmpty { all.filter { it["rank"]?.jsonPrimitive?.content != "deprecated" } }
                ranked.map { claim ->
                    val qualifiers = (claim["qualifiers"] as? JsonObject).orEmpty().mapValues { (_, snaks) -> snaks.jsonArray.mapNotNull { value(it.jsonObject) } }
                    Statement(value(claim.getValue("mainsnak").jsonObject), qualifiers)
                }
            }
            val sitelinks = (json["sitelinks"] as? JsonObject).orEmpty().mapValues { it.value.jsonObject.getValue("title").jsonPrimitive.content }
            return WdEntity(id, labels, aliases, claims, sitelinks)
        }

        private fun value(snak: JsonObject): WdValue? {
            val data = snak["datavalue"]?.jsonObject ?: return null
            val v = data.getValue("value")
            return when (data["type"]?.jsonPrimitive?.content) {
                "wikibase-entityid" -> WdValue.Item(v.jsonObject.getValue("id").jsonPrimitive.content)
                "string" -> WdValue.Str(v.jsonPrimitive.content)
                "time" -> WdValue.Time(v.jsonObject.getValue("time").jsonPrimitive.content, v.jsonObject.getValue("precision").jsonPrimitive.int)
                "quantity" -> WdValue.Quantity(v.jsonObject.getValue("amount").jsonPrimitive.content, v.jsonObject["unit"]?.jsonPrimitive?.content.orEmpty())
                "monolingualtext" -> plainText(v.jsonObject.getValue("text").jsonPrimitive.content)?.let { WdValue.Text(it, v.jsonObject.getValue("language").jsonPrimitive.content) }
                else -> null
            }
        }
    }
}

/** Wikidata items, fetched 50 at a time and kept for the run. */
class Wikidata(private val http: Http, private val languages: Collection<String>) {
    private val cache = hashMapOf<String, WdEntity?>()

    fun entity(id: String): WdEntity? = entities(listOf(id))[id]

    fun entities(ids: Collection<String>): Map<String, WdEntity> {
        val missing = ids.distinct().filter { it !in cache }
        missing.chunked(50).forEach { batch ->
            val url = "https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&formatversion=2" +
                "&props=labels%7Caliases%7Cclaims%7Csitelinks&languages=${(languages + "mul").joinToString("%7C")}&ids=${batch.joinToString("%7C")}"
            val body = http.get(url) ?: error("Wikidata didn't answer for $batch")
            val entities = DataJson.parseToJsonElement(body).jsonObject["entities"]?.jsonObject ?: error("unexpected Wikidata answer: ${body.take(200)}")
            // A merged item answers under the item it was merged into, naming the one asked for in "redirects".
            val redirected = entities.values.mapNotNull { v -> v.jsonObject["redirects"]?.jsonObject?.get("from")?.jsonPrimitive?.content?.let { it to v.jsonObject } }.toMap()
            batch.forEach { id -> cache[id] = (entities[id]?.jsonObject?.takeIf { "missing" !in it } ?: redirected[id])?.let { WdEntity.parse(it) } }
        }
        return ids.mapNotNull { id -> cache[id]?.let { id to it } }.toMap()
    }

    /**
     * Only what's asked of [ids]: names, Wikipedia articles, and the values of [items] and [strings]
     * (properties whose values are items, or text). From the query service, so a few light requests
     * where [entities] would fetch every whole record.
     */
    fun summaries(ids: Collection<String>, items: Collection<String>, strings: Collection<String>): Map<String, WdEntity> =
        ids.distinct().sorted().chunked(60).flatMap { batch ->
            rows(
                """
                SELECT ?item ?key ?value WHERE {
                  VALUES ?item { ${batch.joinToString(" ") { "wd:$it" }} }
                  {
                    VALUES ?property { ${(items + strings).joinToString(" ") { "wdt:$it" }} }
                    ?item ?property ?value BIND(STR(?property) AS ?key)
                  } UNION {
                    ?item rdfs:label ?value BIND(CONCAT("label/", LANG(?value)) AS ?key)
                    FILTER(LANG(?value) IN (${(languages + "mul").joinToString { "\"$it\"" }}))
                  } UNION {
                    ?article schema:about ?item ; schema:isPartOf ?site ; schema:name ?value BIND(STR(?site) AS ?key)
                    FILTER(CONTAINS(?key, ".wikipedia.org"))
                  }
                }
                """.trimIndent(),
            )
        }.groupBy { it.getValue("item").substringAfterLast('/') }.mapValues { (id, rows) ->
            val byKey = rows.groupBy({ it.getValue("key") }, { it.getValue("value") }).toSortedMap()
            fun values(property: String) = byKey["http://www.wikidata.org/prop/direct/$property"].orEmpty().distinct().sorted()
            WdEntity(
                id,
                labels = byKey.filterKeys { it.startsWith("label/") }.mapNotNull { (k, v) -> plainText(v.first())?.let { k.removePrefix("label/") to it } }.toMap(),
                aliases = emptyMap(),
                claims = items.associateWith { p -> values(p).map { Statement(WdValue.Item(it.substringAfterLast('/')), emptyMap()) } } +
                    strings.associateWith { p -> values(p).map { Statement(WdValue.Str(it), emptyMap()) } },
                sitelinks = byKey.mapNotNull { (k, v) -> Regex("^https://([a-z-]+)\\.wikipedia\\.org/$").find(k)?.let { "${it.groupValues[1]}wiki" to v.first() } }.toMap(),
            )
        }

    /** The items a SPARQL query's `?item` finds. */
    fun query(sparql: String): List<String> = rows(sparql).mapNotNull { it["item"]?.substringAfterLast('/') }.distinct()

    /** A SPARQL query's rows: each variable's value as text (items as their addresses). */
    fun rows(sparql: String): List<Map<String, String>> {
        val url = "https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(sparql, Charsets.UTF_8)
        val body = http.get(url, "application/sparql-results+json") ?: return emptyList()
        return DataJson.parseToJsonElement(body).jsonObject.getValue("results").jsonObject.getValue("bindings").jsonArray.map { row ->
            row.jsonObject.mapValues { (_, v) -> v.jsonObject.getValue("value").jsonPrimitive.content }
        }
    }
}

/** Wikipedia article summaries: the first paragraph of each article's lead, as plain text, fetched 20 at a time. */
class Wikipedia(
    private val http: Http,
    /** English episode lists from a finished pass over Wikimedia's download, read instead of the API. */
    private val episodeLists: EpisodeListStore? = null,
) {
    private val cache = hashMapOf<Pair<String, String>, String?>()

    /** The first paragraph of [title] in the [edition] (`en`, `es`), or null if there is none or it's a disambiguation page. */
    fun summary(edition: String, title: String): String? {
        prefetch(edition, listOf(title))
        return cache[edition to title]
    }

    private val wikitexts = hashMapOf<Pair<String, String>, String?>()

    /** The wikitext of [title] in the [edition], following redirects; null if there's no such page. */
    fun wikitext(edition: String, title: String): String? = wikitexts.getOrPut(edition to title) {
        // The download holds every English article with an episode table: one that isn't there has none.
        if (edition == "en" && episodeLists != null) return@getOrPut episodeLists.wikitext(title)
        val url = "https://$edition.wikipedia.org/w/api.php?action=parse&format=json&formatversion=2&redirects=1&prop=wikitext&page=" +
            URLEncoder.encode(title, Charsets.UTF_8)
        val body = http.get(url) ?: return@getOrPut null
        DataJson.parseToJsonElement(body).jsonObject["parse"]?.jsonObject?.get("wikitext")?.string()
    }

    private val premises = hashMapOf<Pair<String, String>, String?>()

    /**
     * The premise of [title] in the [edition]: its premise section (see [PREMISE_HEADINGS]), the
     * story's setup without cast or production, or null if the article has none or the edition has
     * no such heading. For a [series] without one, the first paragraph of its overview or plot
     * section ([SERIES_SETUP_HEADINGS]), which sets the series up before it goes season by season.
     * One request per article: whole-article extracts come one at a time.
     */
    fun premise(edition: String, title: String, series: Boolean): String? = premises.getOrPut(edition to title) {
        val headings = PREMISE_HEADINGS[edition] ?: return@getOrPut null
        val url = "https://$edition.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
            "&prop=extracts&explaintext=1&exsectionformat=wiki&titles=" + URLEncoder.encode(title, Charsets.UTF_8)
        val body = http.get(url) ?: return@getOrPut null
        val page = DataJson.parseToJsonElement(body).jsonObject["query"]?.jsonObject?.get("pages").orEmptyArray().firstOrNull()?.jsonObject
        val extract = page?.get("extract")?.string() ?: return@getOrPut null
        premiseSection(extract, headings)
            ?: SERIES_SETUP_HEADINGS[edition]?.takeIf { series }?.let { premiseSection(extract, it, firstParagraphOnly = true) }
    }

    private val articles = hashMapOf<Pair<String, String>, String?>()

    /** The whole text of [title] in the [edition] as plain text, following redirects; null if there's no such page. */
    fun article(edition: String, title: String): String? = articles.getOrPut(edition to title) {
        val url = "https://$edition.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
            "&prop=extracts&explaintext=1&titles=" + URLEncoder.encode(title, Charsets.UTF_8)
        val body = http.get(url) ?: return@getOrPut null
        DataJson.parseToJsonElement(body).jsonObject["query"]?.jsonObject?.get("pages").orEmptyArray()
            .firstOrNull()?.jsonObject?.get("extract")?.string()
    }

    /** Fetches the summaries of [titles] in one [edition], 20 per request. */
    fun prefetch(edition: String, titles: Collection<String>) {
        titles.distinct().filter { (edition to it) !in cache }.chunked(20).forEach { batch ->
            val url = "https://$edition.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
                "&prop=extracts%7Cpageprops&exintro=1&explaintext=1&exlimit=20&ppprop=disambiguation&titles=" +
                URLEncoder.encode(batch.joinToString("|"), Charsets.UTF_8)
            val body = http.get(url) ?: return@forEach
            val query = DataJson.parseToJsonElement(body).jsonObject["query"]?.jsonObject ?: return@forEach
            // Requested titles may be normalized or redirected before they reach a page.
            val renamed = hashMapOf<String, String>()
            listOf("normalized", "redirects").forEach { key ->
                query[key].orEmptyArray().forEach { r -> renamed[r.jsonObject.getValue("from").string()!!] = r.jsonObject.getValue("to").string()!! }
            }
            val pages = query["pages"].orEmptyArray().map { it.jsonObject }.associateBy { it["title"]?.string() }
            batch.forEach { requested ->
                var title = requested
                repeat(3) { renamed[title]?.let { title = it } }
                val page = pages[title]
                val disambiguation = page?.get("pageprops")?.jsonObject?.containsKey("disambiguation") == true
                val text = page?.get("extract")?.string()?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
                // Plain text only: dropped if it has markup or a link (see TextSafety.kt).
                cache[edition to requested] = if (disambiguation) null else text?.let(::plainText)
            }
        }
    }
}

internal fun JsonElement?.orEmptyObject(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonElement?.orEmptyArray(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())
internal fun JsonElement.string(): String? = (this as? JsonPrimitive)?.contentOrNull

/**
 * Section headings that hold a premise, by Wikipedia edition: the story's setup, written short and
 * without spoilers. Headings that hold the whole plot ("Plot", "Handlung", "Trama") are left out on
 * purpose: those retell the story to its end.
 */
internal val PREMISE_HEADINGS = mapOf(
    "en" to setOf("Premise", "Synopsis"),
    "es" to setOf("Sinopsis", "Premisa"),
    "fr" to setOf("Synopsis"),
    "pt" to setOf("Sinopse", "Premissa"),
    "it" to setOf("Premessa", "Sinossi"),
    "de" to setOf("Prämisse"),
    "nl" to setOf("Premisse"),
)

/**
 * Sections of series articles that open with the series' setup and then go on season by season,
 * by Wikipedia edition: only their first paragraph is taken. Never used for films, whose plot
 * sections retell the story to its end.
 */
internal val SERIES_SETUP_HEADINGS = mapOf(
    "en" to setOf("Overview", "Plot"),
)

/** A paragraph this long or longer is a plot summary, not a premise. */
private const val PREMISE_PARAGRAPH_LIMIT = 1200

/** Paragraphs are added to a premise while it stays this short. */
private const val PREMISE_LENGTH = 700

/**
 * The premise in a plain-text article ([extract], with `== Heading ==` lines): the paragraphs of
 * the first top-level section named in [headings], as long as they read as a premise (short), or null.
 */
internal fun premiseSection(extract: String, headings: Set<String>, firstParagraphOnly: Boolean = false): String? {
    val lines = extract.lines()
    val heading = Regex("^(=+)\\s*(.*?)\\s*\\1$")
    val start = lines.indexOfFirst { line ->
        heading.matchEntire(line.trim())?.let { it.groupValues[1] == "==" && headings.any { h -> h.equals(it.groupValues[2], ignoreCase = true) } } == true
    }
    if (start < 0) return null
    val paragraphs = lines.drop(start + 1).takeWhile { heading.matchEntire(it.trim()) == null }
        .map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull(::plainText)
    val first = paragraphs.firstOrNull() ?: return null
    if (first.length >= PREMISE_PARAGRAPH_LIMIT) return null
    val taken = mutableListOf(first)
    for (p in if (firstParagraphOnly) emptyList() else paragraphs.drop(1)) {
        if (taken.sumOf { it.length } + p.length > PREMISE_LENGTH) break
        taken += p
    }
    return taken.joinToString("\n\n")
}
