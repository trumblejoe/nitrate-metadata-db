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
// That is core (Tiers.kt): new titles, and the backfill down to [CORE_MIN_WIKIPEDIAS]. With --full,
// the backfill goes on below that bar onto imports/full/discovered-<kind>.txt, imported into full/;
// only by hand for now, since only core is published.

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

/**
 * How well known an older title must be for core: on at least this many Wikipedias. Titles new in the
 * last weeks go to core on fewer (they haven't been written about everywhere yet); everything below
 * this bar is full's.
 */
internal const val CORE_MIN_WIKIPEDIAS = 15

/** The backfill steps for [tier]: core's down to [CORE_MIN_WIKIPEDIAS], full's below it. */
internal fun backfillSteps(tier: Tier) = BACKFILL_STEPS.filter { if (tier == Tier.CORE) it >= CORE_MIN_WIKIPEDIAS else it < CORE_MIN_WIKIPEDIAS }

private fun toItems(found: List<Pair<String, WdEntity>>, kind: QueueKind, note: String): List<QueueItem> =
    found.map { (item, e) -> QueueItem(kind, item, e.label() ?: item, e.sitelinks.keys.count { k -> k.endsWith("wiki") && k != "commonswiki" && k != "specieswiki" }, note) }

/** [kind]s out in the [days] up to [today], not in [known], best known first, at most [limit]. */
internal fun discoverRecent(wikidata: Wikidata, kind: QueueKind, today: LocalDate, days: Int, minWikipedias: Int, limit: Int, known: Set<String>): List<QueueItem> {
    val found = wikidata.query(recentQuery(kind, today.minusDays(days.toLong()), today, minWikipedias, limit * 2 + 50)).filter { it !in known }
    return toItems(accepted(wikidata, kind, found, limit), kind, "new").sortedByDescending { it.editions }
}

/** The best-known [kind]s of any year not in [known], at most [limit], lowering the bar ([steps]) only as needed. */
internal fun discoverBackfill(wikidata: Wikidata, kind: QueueKind, limit: Int, known: Set<String>, steps: List<Int> = backfillSteps(Tier.CORE)): List<QueueItem> {
    val taken = linkedMapOf<String, WdEntity>()
    for (step in steps) {
        if (taken.size >= limit) break
        val fresh = wikidata.query(bestKnownQuery(kind, step, known.size + limit * 2 + 100)).filter { it !in known && it !in taken }
        accepted(wikidata, kind, fresh, limit - taken.size).forEach { (id, e) -> taken[id] = e }
    }
    return toItems(taken.toList(), kind, "backfill").sortedByDescending { it.editions }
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

/**
 * Today's slice of the entries here to import again, so every entry in turn catches up with the
 * sources and the importer: [series] series and [movies] movies a day, taken in id order and rotated by
 * date, so the whole database goes round every few weeks without keeping any state. (An entry's
 * `retrieved` date can't say when it was last checked: it moves only when a value changed.) Series
 * still running are left to the airing refresh, and locked entries out.
 */
internal fun refreshSlice(db: Database, today: LocalDate, series: Int, movies: Int): List<Triple<QueueKind, String, String>> {
    val airing = airingSeries(db, today).map { it.first }.toSet()
    fun <T> slice(entries: Collection<T>, kind: QueueKind, size: Int, id: (T) -> String, ids: (T) -> Map<String, String>, title: (T) -> Map<String, String>): List<Triple<QueueKind, String, String>> {
        val all = entries.filter { id(it) !in db.governance.lockedIds }.sortedBy(id)
            .mapNotNull { e -> ids(e)[WIKIDATA]?.takeIf { it !in airing }?.let { Triple(kind, it, title(e)["en"] ?: title(e).values.firstOrNull() ?: id(e)) } }
        if (size <= 0 || all.isEmpty()) return emptyList()
        val slices = (all.size + size - 1) / size
        val k = Math.floorMod(today.toEpochDay(), slices.toLong()).toInt()
        return all.drop(k * size).take(size)
    }
    return slice(db.series.values, QueueKind.SERIES, series, { it.id }, { it.externalIds }, { it.title }) +
        slice(db.movies.values, QueueKind.MOVIE, movies, { it.id }, { it.externalIds }, { it.title })
}

/**
 * Writes [entries] to [list] and queues it with `update` at the end of [queue], unless the queue still
 * has a line for that list (the last slice isn't done). Returns whether it was queued.
 */
internal fun queueRefresh(list: Path, queue: Path, entries: List<Triple<QueueKind, String, String>>): Boolean {
    if (entries.isEmpty()) return false
    val relative = "imports/${list.fileName}"
    val lines = (if (queue.exists()) queue.readText() else "").lines().dropLastWhile { it.isEmpty() }
    if (lines.any { it.substringBefore('#').trim().split(Regex("\\s+")).firstOrNull() == relative }) return false
    list.writeText(
        "# Today's slice of the entries here, imported again so they catch up with the sources and the importer.\n" +
            "# Rewritten by `nmdb discover refresh` (the Discover workflow) whenever the last slice is done.\n" +
            entries.joinToString("") { (kind, item, name) -> "${kind.word} ${item.padEnd(11)} # ${name.replace('\n', ' ')}\n" },
    )
    queue.writeText((lines + "$relative 0 update").joinToString("\n") + "\n")
    return true
}
