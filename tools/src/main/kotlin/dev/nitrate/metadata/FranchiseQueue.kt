package dev.nitrate.metadata

import java.net.URLEncoder
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Queueing titles by the collections they belong to: everything in a franchise somebody names
// (`nmdb queue franchise`), and, a few a day, the titles the collections here say are missing
// (`nmdb discover franchises`). Films and series share a list: each line says which it is.

/** Everything in the franchise or series [item] (itself too, when it's a title), however deep, that has a TMDB id and is out. */
internal fun franchiseQuery(item: String) = """
    SELECT DISTINCT ?item ?movie ?show ?links WHERE {
      ?item (wdt:P179|wdt:P8345|wdt:P361)* wd:$item ; wikibase:sitelinks ?links ; wdt:P577|wdt:P580 ?date .
      OPTIONAL { ?item wdt:P4947 ?movie } OPTIONAL { ?item wdt:P4983 ?show }
      FILTER(BOUND(?movie) || BOUND(?show))
      FILTER(?date <= NOW())
    }
""".trimIndent()

/** A franchise or series to queue: its Wikidata item and name. */
internal data class Franchise(val item: String, val name: String)

/**
 * What [name] means: a Wikidata item as given, a collection here of that name (a franchise before a
 * film series, then the one holding the most), or the best-known franchise or series Wikidata's
 * search finds. Null when there's none; lists (a studio's films) only when asked for by item.
 */
internal fun findFranchise(http: Http, wikidata: Wikidata, collections: Collection<TitleCollection>, name: String): Franchise? {
    val wanted = name.trim()
    if (Regex("^Q[1-9][0-9]*$").matches(wanted)) return Franchise(wanted, collections.firstOrNull { it.externalIds[WIKIDATA] == wanted }?.displayName() ?: wanted)
    collections.filter { c -> c.kind != CollectionKind.LIST && WIKIDATA in c.externalIds && c.name.values.any { it.equals(wanted, ignoreCase = true) } }
        .minWithOrNull(compareBy({ it.kind }, { -it.contains.size }, { it.id }))
        ?.let { return Franchise(it.externalIds.getValue(WIKIDATA), it.displayName()) }
    val url = "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&type=item&limit=15&search=" + URLEncoder.encode(wanted, Charsets.UTF_8)
    val body = http.get(url) ?: return null
    val ids = DataJson.parseToJsonElement(body).jsonObject["search"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
    if (ids.isEmpty()) return null
    return wikidata.summaries(ids, items = listOf("P31"), strings = emptyList()).values
        .mapNotNull { e -> collectionKind(e.items("P31"), isTitle = false)?.takeIf { it != CollectionKind.LIST }?.let { it to e } }
        .minWithOrNull(compareBy({ it.first }, { -it.second.sitelinks.size }, { it.second.id }))
        ?.let { (_, e) -> Franchise(e.id, e.label() ?: e.id) }
}

private fun TitleCollection.displayName() = name["en"] ?: name.values.first()

/** The titles of [franchise] not in [known], best known first, at most [limit]. */
internal fun suggestByFranchise(wikidata: Wikidata, franchise: Franchise, collections: Map<String, TitleCollection>, limit: Int, minWikipedias: Int, known: Set<String>): List<QueueItem> {
    // What people took out of it isn't wanted here either.
    val here = collections.values.firstOrNull { it.externalIds[WIKIDATA] == franchise.item }
    val excluded = here?.let { c -> (collectionsInside(c, collections) + c.id).flatMap { collections.getValue(it).excluded } }.orEmpty().toSet()
    val found = wikidata.rows(franchiseQuery(franchise.item))
        .groupBy { it.getValue("item").substringAfterLast('/') }.filterKeys { it !in known && it !in excluded }
        .map { (item, rows) -> FoundTitle(item, if (rows.any { "movie" in it }) QueueKind.MOVIE else QueueKind.SERIES, rows.first()["links"]?.toIntOrNull() ?: 0) }
    return best(wikidata, found, limit, minWikipedias, franchise.name)
}

/** The titles the collections name but the database doesn't have, not in [known]: the kind of each, by Wikidata item. */
internal fun missingFromCollections(collections: Collection<TitleCollection>, known: Set<String>): Map<String, QueueKind> =
    collections.flatMap { it.contains }.filter { it.id == null }.mapNotNull { i ->
        i.externalIds[WIKIDATA]?.takeIf { it !in known }?.let { it to if (i.type == TitleType.SERIES) QueueKind.SERIES else QueueKind.MOVIE }
    }.toMap().toSortedMap()

/** The best known of the titles [missing] from collections, on at least [minWikipedias] Wikipedias, at most [limit]. */
internal fun discoverMissing(wikidata: Wikidata, missing: Map<String, QueueKind>, limit: Int, minWikipedias: Int): List<QueueItem> {
    if (limit <= 0 || missing.isEmpty()) return emptyList()
    val found = missing.keys.chunked(200).flatMap { batch ->
        wikidata.rows("SELECT ?item ?links WHERE { VALUES ?item { ${batch.joinToString(" ") { "wd:$it" }} } ?item wikibase:sitelinks ?links }")
    }.mapNotNull { r ->
        val item = r.getValue("item").substringAfterLast('/')
        missing[item]?.let { FoundTitle(item, it, r["links"]?.toIntOrNull() ?: 0) }
    }
    return best(wikidata, found, limit, minWikipedias, "missing from a collection")
}

/** [links] counts every Wikimedia site with an article, so it's never less than the number of Wikipedias. */
private data class FoundTitle(val item: String, val kind: QueueKind, val links: Int)

/** The best-known [limit] of [found] that are on [minWikipedias] Wikipedias and that their kind accepts ([accepts]). */
private fun best(wikidata: Wikidata, found: List<FoundTitle>, limit: Int, minWikipedias: Int, note: String): List<QueueItem> {
    val out = mutableListOf<QueueItem>()
    for (batch in found.filter { it.links >= minWikipedias }.sortedWith(compareBy({ -it.links }, { it.item })).chunked(50)) {
        if (out.size >= limit) break
        // What [accepts] reads: class, series, and numbers of seasons and episodes.
        val entities = wikidata.summaries(batch.map { it.item }, items = listOf("P31", "P179"), strings = listOf("P2437", "P1113"))
        val parts = entities.values.filter { TELEVISION_FILM in it.items("P31") }.flatMap { it.items("P179") }
        val partOf = wikidata.summaries(parts, items = listOf("P31"), strings = emptyList())
        batch.forEach { c ->
            val e = entities[c.item] ?: return@forEach
            if (editions(e) >= minWikipedias && c.kind.accepts(e) { ids -> partOf.filterKeys { it in ids } }) out += QueueItem(c.kind, c.item, e.label() ?: c.item, editions(e), note)
        }
    }
    return out.sortedWith(compareBy({ -it.editions }, { it.item })).take(limit)
}
