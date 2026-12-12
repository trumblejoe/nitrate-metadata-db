package dev.nitrate.metadata

import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

// Keeping the database growing without anyone asking (the Discover workflow, `nmdb discover`):
// - new: series that started, and films released, in the last few weeks;
// - backfill: the best-known series and films of any year not here yet, a few each run, so older
//   titles arrive steadily, best known first, until every one with an English article is here;
// - airing: series here that are still running, imported again so their new episodes arrive.
// New and backfill entries go on imports/discovered-<kind>.txt (new ones first) with an open-ended
// queue line; airing rewrites imports/airing.txt and queues it with `update`, after everything new.

/** The Wikidata property for when a [kind] came out: start time for series (or publication date), publication date for films. */
private fun datePath(kind: QueueKind) = if (kind == QueueKind.SERIES) "wdt:P580|wdt:P577" else "wdt:P577"

/** [kind]s that came out between [from] and [to] (inclusive), on at least [minWikipedias] Wikipedias, English among them. */
internal fun recentQuery(kind: QueueKind, from: LocalDate, to: LocalDate, minWikipedias: Int, limit: Int) = """
    SELECT DISTINCT ?item ?links WHERE {
      VALUES ?class { ${kind.classes.joinToString(" ") { "wd:$it" }} }
      ?item wdt:P31 ?class ; ${datePath(kind)} ?date ; wikibase:sitelinks ?links .
      FILTER(?date >= "${from}T00:00:00Z"^^xsd:dateTime && ?date <= "${to}T23:59:59Z"^^xsd:dateTime)
      FILTER(?links >= $minWikipedias)
      ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
    } ORDER BY DESC(?links) LIMIT $limit
""".trimIndent()

/** The best-known [kind]s of any year on at least [minWikipedias] Wikipedias, English among them. */
internal fun bestKnownQuery(kind: QueueKind, minWikipedias: Int, limit: Int) = """
    SELECT DISTINCT ?item ?links WHERE {
      VALUES ?class { ${kind.classes.joinToString(" ") { "wd:$it" }} }
      ?item wdt:P31 ?class ; wikibase:sitelinks ?links .
      FILTER(?links >= $minWikipedias)
      ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
    } ORDER BY DESC(?links) LIMIT $limit
""".trimIndent()

/**
 * How well known a title must be for backfill, tried in turn: the best known first, and the bar
 * lowered only once everything above it is here (each step keeps the query small enough for
 * Wikidata's time limit).
 */
internal val BACKFILL_STEPS = listOf(60, 40, 25, 15, 10, 6, 4, 3)

private fun toItems(wikidata: Wikidata, kind: QueueKind, found: List<String>, note: String): List<QueueItem> {
    val entities = wikidata.entities(found)
    return found.mapNotNull { item -> entities[item]?.let { QueueItem(kind, item, it.label() ?: item, it.sitelinks.keys.count { k -> k.endsWith("wiki") && k != "commonswiki" && k != "specieswiki" }, note) } }
}

/** [kind]s out in the [days] up to [today], not in [known], best known first, at most [limit]. */
internal fun discoverRecent(wikidata: Wikidata, kind: QueueKind, today: LocalDate, days: Int, minWikipedias: Int, limit: Int, known: Set<String>): List<QueueItem> {
    val found = wikidata.query(recentQuery(kind, today.minusDays(days.toLong()), today, minWikipedias, limit * 2 + 50)).filter { it !in known }.take(limit)
    return toItems(wikidata, kind, found, "new").sortedByDescending { it.editions }
}

/** The best-known [kind]s of any year not in [known], at most [limit], lowering the bar ([BACKFILL_STEPS]) only as needed. */
internal fun discoverBackfill(wikidata: Wikidata, kind: QueueKind, limit: Int, known: Set<String>): List<QueueItem> {
    val taken = linkedSetOf<String>()
    for (step in BACKFILL_STEPS) {
        if (taken.size >= limit) break
        wikidata.query(bestKnownQuery(kind, step, known.size + limit * 2 + 100)).filter { it !in known && it !in taken }.take(limit - taken.size).forEach { taken += it }
    }
    return toItems(wikidata, kind, taken.toList(), "backfill").sortedByDescending { it.editions }
}

/**
 * Series here still running, by Wikidata item: continuing, upcoming or with no status, or ended
 * within the last [endedWithinDays] (late finales and specials). Sorted, so the list is stable.
 */
internal fun airingSeries(db: Database, today: LocalDate, endedWithinDays: Int = 60): List<Pair<String, String>> {
    val cutoff = today.minusDays(endedWithinDays.toLong()).toString()
    return db.series.values.filter { s ->
        s.status != SeriesStatus.ENDED || (s.lastAired != null && s.lastAired >= cutoff)
    }.mapNotNull { s -> s.externalIds[WIKIDATA]?.let { it to (s.title["en"] ?: s.title.values.firstOrNull() ?: s.id) } }
        .distinctBy { it.first }.sortedBy { it.first }
}

/**
 * Writes [airing] to [list] and queues it with `update` at the end of [queue], unless the queue
 * still has a line for that list (the last refresh isn't done; rewriting the list under it would
 * move its lines). Returns whether it was queued.
 */
internal fun queueAiring(list: Path, queue: Path, airing: List<Pair<String, String>>): Boolean {
    if (airing.isEmpty()) return false
    val relative = "imports/${list.fileName}"
    val lines = (if (queue.exists()) queue.readText() else "").lines().dropLastWhile { it.isEmpty() }
    if (lines.any { it.substringBefore('#').trim().split(Regex("\\s+")).firstOrNull() == relative }) return false
    list.writeText(
        "# Series here that are still running, imported again so new episodes and seasons arrive.\n" +
            "# Rewritten by `nmdb discover airing` (the Discover workflow) whenever the last refresh is done.\n" +
            airing.joinToString("") { (item, name) -> "series ${item.padEnd(11)} # ${name.replace('\n', ' ')}\n" },
    )
    queue.writeText((lines + "$relative 0 update").joinToString("\n") + "\n")
    return true
}
