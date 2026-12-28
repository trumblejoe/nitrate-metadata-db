package dev.nitrate.metadata

import java.net.URLEncoder
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Filling the import queue without naming every show by hand: by title (Wikidata's search), or by
// genre or country (Wikidata's best-known series or films of it). Either way an item already in data/ or
// already on an import list is left out, so nothing is queued twice, and the list gets a line in
// imports/queue.txt from its first new entry, which the Import workflow then works through.

/** Films on Wikidata (instance of): films, animated films, animated feature films, anime films, television films. */
internal val FILM_CLASSES_FOR_QUEUE = listOf("Q11424", "Q202866", "Q29168811", ANIME_FILM, TELEVISION_FILM)

internal const val TELEVISION_FILM = "Q506240"

/**
 * Wikidata's "television program": talk, variety and reality shows it doesn't call series. It also
 * covers award ceremonies and song contests, so a programme counts only with a number of seasons
 * or episodes (P2437, P1113) and none of [EVENT_CLASSES].
 */
internal const val TELEVISION_PROGRAM = "Q15416"

/** Events Wikidata also calls television programmes: ceremonies, contests, festivals, recurring events. */
internal val EVENT_CLASSES = listOf(
    "Q1656682", "Q15275719", "Q11483816", "Q2627975", "Q4504495", "Q132241", "Q868557",
    "Q1955280", "Q106594041", "Q60723717", "Q62584801", "Q16510064", "Q18608583",
)

/**
 * Parts of a series that Wikidata may also call films: episodes (of one part, two or five, Star
 * Trek's, Doctor Who's serials, an animated series', a finale) and seasons. They come with their
 * series and are never titles of their own, whatever TMDB lists them as. Kept as a list, since
 * Wikidata's subclasses of an episode take in real specials too ("Halloween episode").
 */
internal val PART_OF_SERIES_CLASSES = setOf(
    "Q21191270", "Q21664088", "Q99079902", "Q61220733", "Q28225717", "Q116048824", "Q125359117", "Q3252662", "Q3464665", "Q100269041",
)

/** Anime on Wikidata (instance of): anime television series, anime films. */
internal const val ANIME_SERIES = "Q63952888"
internal const val ANIME_FILM = "Q20650540"

internal enum class QueueKind(val word: String, val classes: List<String>) {
    SERIES("series", SERIES_CLASSES + TELEVISION_PROGRAM),
    MOVIE("movie", FILM_CLASSES_FOR_QUEUE),
}

/**
 * Whether a title Wikidata's class matched is one to import, checked on the item itself rather than
 * in the query (which would come too near Wikidata's time limit): a television programme needs a
 * number of seasons or episodes; nothing in [EVENT_CLASSES] or [PART_OF_SERIES_CLASSES] is a title; a television film that is part of a
 * series is imported with the series, as a special, not as a movie.
 */
internal fun QueueKind.accepts(e: WdEntity, wikidata: Wikidata): Boolean = accepts(e) { wikidata.entities(it) }

/** The same, with what a title is part of read by [read]. */
internal fun QueueKind.accepts(e: WdEntity, read: (List<String>) -> Map<String, WdEntity>): Boolean {
    val classes = e.items("P31")
    if (classes.any { it in EVENT_CLASSES || it in PART_OF_SERIES_CLASSES }) return false
    return when (this) {
        QueueKind.SERIES -> classes.any { it in SERIES_CLASSES } || e.statements("P2437").isNotEmpty() || e.statements("P1113").isNotEmpty()
        QueueKind.MOVIE -> classes.any { it != TELEVISION_FILM && it in FILM_CLASSES_FOR_QUEUE } ||
            e.items("P179").let { parts -> parts.isEmpty() || read(parts).values.none { p -> p.items("P31").any { it in SERIES_CLASSES } } }
    }
}

/** The items among [found] that [kind] accepts, in order, at most [limit]. */
internal fun accepted(wikidata: Wikidata, kind: QueueKind, found: List<String>, limit: Int = Int.MAX_VALUE): List<Pair<String, WdEntity>> {
    val out = mutableListOf<Pair<String, WdEntity>>()
    for (chunk in found.chunked(100)) {
        val entities = wikidata.entities(chunk)
        chunk.forEach { id -> entities[id]?.takeIf { kind.accepts(it, wikidata) }?.let { if (out.size < limit) out += id to it } }
        if (out.size >= limit) break
    }
    return out
}

/** An item to queue: its kind, Wikidata item, name and number of Wikipedia editions. */
internal data class QueueItem(val kind: QueueKind, val item: String, val name: String, val editions: Int, val note: String = "")

/** The Wikidata items on any import list in [imports] (queue.txt aside), from lines like `series Q123`. */
internal fun listedItems(imports: Path): Set<String> =
    if (!imports.exists()) emptySet() else imports.listDirectoryEntries("*.txt").filter { it.name != "queue.txt" }.flatMap { listItems(it.readText()) }.toSet()

internal fun listItems(text: String): List<String> =
    text.lines().mapNotNull { Regex("^\\s*(series|movie)\\s+(Q[0-9]+)").find(it.substringBefore('#'))?.groupValues?.get(2) }

/** How many entries a list has: the line number its next appended entry will have in the Import workflow's count. */
internal fun entryCount(text: String): Int = listItems(text).size

/** A genre word safe to put into a query: lower-case letters, spaces, hyphens and apostrophes. */
internal fun safeGenre(word: String): String? = word.trim().lowercase().takeIf { Regex("^[a-z][a-z '-]{1,40}$").matches(it) }?.replace("'", "\\'")

internal fun genreQuery(kind: QueueKind, genre: String, minWikipedias: Int, limit: Int) = """
    SELECT DISTINCT ?item ?links WHERE {
      VALUES ?class { ${kind.classes.joinToString(" ") { "wd:$it" }} }
      ?item wdt:P31 ?class ; wikibase:sitelinks ?links ; wdt:P136 ?g .
      FILTER(?links >= $minWikipedias)
      ?g rdfs:label ?gl . FILTER(LANG(?gl) = "en" && CONTAINS(LCASE(?gl), "$genre"))
      ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
    } ORDER BY DESC(?links) LIMIT $limit
""".trimIndent()

/** The best-known [kind]s from [country], a Wikidata item such as Q30 (country of origin, P495), with an English article. */
internal fun countryQuery(kind: QueueKind, country: String, minWikipedias: Int, limit: Int) = """
    SELECT DISTINCT ?item ?links WHERE {
      VALUES ?class { ${kind.classes.joinToString(" ") { "wd:$it" }} }
      ?item wdt:P31 ?class ; wdt:P495 wd:$country ; wikibase:sitelinks ?links .
      FILTER(?links >= $minWikipedias)
      ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
    } ORDER BY DESC(?links) LIMIT $limit
""".trimIndent()

/** A country as a Wikidata item safe to put into a query (Q30), or null. */
internal fun safeCountry(item: String): String? = item.trim().uppercase().takeIf { Regex("^Q[1-9][0-9]*$").matches(it) }

/** The best-known [kind]s from [country] (a Wikidata item), by Wikipedia editions, leaving out [known]. */
internal fun suggestByCountry(wikidata: Wikidata, kind: QueueKind, country: String, limit: Int, minWikipedias: Int, known: Set<String>): List<QueueItem> {
    val item = safeCountry(country) ?: error("a country is a Wikidata item, like Q30 for the United States")
    val found = wikidata.query(countryQuery(kind, item, minWikipedias, limit * 2 + known.size)).filter { it !in known }
    return accepted(wikidata, kind, found, limit).map { (id, e) -> QueueItem(kind, id, e.label() ?: id, editions(e), "from $item") }
        .sortedByDescending { it.editions }
}

internal fun editions(e: WdEntity) = e.sitelinks.keys.count { it.endsWith("wiki") && it != "commonswiki" && it != "specieswiki" }

/** Every anime series or film (by Wikidata class) with an English Wikipedia article, best known first. */
internal fun animeQuery(kind: QueueKind, minWikipedias: Int, limit: Int) = """
    SELECT DISTINCT ?item ?links WHERE {
      ?item wdt:P31 wd:${if (kind == QueueKind.SERIES) ANIME_SERIES else ANIME_FILM} ; wikibase:sitelinks ?links .
      FILTER(?links >= $minWikipedias)
      ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
    } ORDER BY DESC(?links) LIMIT $limit
""".trimIndent()

/** The best-known anime [kind]s not in [known], by Wikipedia editions. */
internal fun suggestAnime(wikidata: Wikidata, kind: QueueKind, limit: Int, minWikipedias: Int, known: Set<String>): List<QueueItem> {
    val found = wikidata.query(animeQuery(kind, minWikipedias, limit + known.size)).filter { it !in known }
    val entities = wikidata.entities(found)
    return found.mapNotNull { item -> entities[item]?.let { QueueItem(kind, item, it.label() ?: item, editions(it), "anime") } }
        .sortedByDescending { it.editions }.take(limit)
}

/** The best-known [kind]s of a genre (its English label contains [genre]), by Wikipedia editions, leaving out [known]. */
internal fun suggestByGenre(wikidata: Wikidata, kind: QueueKind, genre: String, limit: Int, minWikipedias: Int, known: Set<String>): List<QueueItem> {
    val word = safeGenre(genre) ?: error("a genre is a word or two, like fantasy or science fiction")
    val found = wikidata.query(genreQuery(kind, word, minWikipedias, limit * 2 + known.size)).filter { it !in known }
    return accepted(wikidata, kind, found).map { (item, e) -> QueueItem(kind, item, e.label() ?: item, editions(e), "$genre") }
        .sortedByDescending { it.editions }.take(limit)
}

/**
 * What a title names: a Wikidata item (`Q123` as given), or the best-known [kind] Wikidata's
 * search finds for it. Null when nothing of that kind matches.
 */
internal fun findByTitle(http: Http, wikidata: Wikidata, kind: QueueKind, title: String): QueueItem? {
    val ids = if (Regex("^Q[0-9]+$").matches(title.trim())) listOf(title.trim()) else {
        val url = "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&type=item&limit=15&search=" +
            URLEncoder.encode(title.trim(), Charsets.UTF_8)
        val body = http.get(url) ?: return null
        DataJson.parseToJsonElement(body).jsonObject["search"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
    }
    val entities = wikidata.entities(ids)
    return ids.mapNotNull { id -> entities[id]?.takeIf { e -> e.items("P31").any { it in kind.classes } }?.let { id to it } }
        .maxByOrNull { editions(it.second) }
        ?.let { (id, e) -> QueueItem(kind, id, e.label() ?: id, editions(e), "asked for as \"${title.trim()}\"") }
}

/**
 * Appends [items] to the import list [list] (made if missing) and queues the new entries: a line
 * `<list> <first new line>-` in [queue], ahead of any update lines, unless the queue already has a
 * line for that list working to its end.
 * Returns the items written.
 */
internal fun addToList(list: Path, queue: Path, items: List<QueueItem>, header: String): List<QueueItem> {
    if (items.isEmpty()) return items
    if (!list.exists()) list.writeText("# $header\n# Made by `nmdb queue`; the Import workflow works through it from imports/queue.txt.\n")
    val first = entryCount(list.readText()) + 1
    list.appendText(items.joinToString("") { "${it.kind.word} ${it.item.padEnd(11)} # ${it.name.replace('\n', ' ')} (${it.editions} Wikipedias${if (it.note.isEmpty()) "" else "; ${it.note}"})\n" })
    val relative = importsPath(list)
    // A line already working through to the list's end ("0", or an open range "12-") takes the new entries too.
    val queued = queue.exists() && queue.readText().lines().map { it.substringBefore('#').trim().split(Regex("\\s+")) }
        .any { it.firstOrNull() == relative && (it.getOrNull(1) ?: "0").let { n -> n == "0" || n.endsWith("-") } }
    if (!queued) {
        // New entries go ahead of updates (entries already here, imported again), so new shows come first.
        val lines = (if (queue.exists()) queue.readText() else "").lines().dropLastWhile { it.isEmpty() }.toMutableList()
        val firstUpdate = lines.indexOfFirst { l -> l.substringBefore('#').trim().split(Regex("\\s+")).getOrNull(2) == "update" }
        lines.add(if (firstUpdate >= 0) firstUpdate else lines.size, "$relative $first-")
        queue.writeText(lines.joinToString("\n") + "\n")
    }
    return items
}

/** A list's path as the queue names it: `imports/<name>.txt`, or `imports/full/<name>.txt` for full's lists. */
internal fun importsPath(list: Path): String =
    if (list.parent?.fileName?.toString() == Tier.FULL.word) "imports/${Tier.FULL.word}/${list.name}" else "imports/${list.name}"

/** Where an item already is: in data/ or full/, or on an import list (full's too), by Wikidata item. */
internal fun whereKnown(root: Path, db: Database = validate(root).database): Map<String, String> {
    val inData = (db.series.values.mapNotNull { it.externalIds[WIKIDATA] } + db.movies.values.mapNotNull { it.externalIds[WIKIDATA] }).associateWith { "already in the database" }
    val listed = listOf(root.resolve("imports"), root.resolve("imports").resolve(Tier.FULL.word)).filter { it.exists() }
        .flatMap { folder -> folder.listDirectoryEntries("*.txt").filter { it.name != "queue.txt" } }
        .flatMap { f -> listItems(f.readText()).map { it to "already on ${importsPath(f)}" } }.toMap()
    return listed + inData
}
