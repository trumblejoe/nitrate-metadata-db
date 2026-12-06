package dev.nitrate.metadata

import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// How complete an entry is (nmdb coverage), and how it compares with what our sources say now
// (nmdb compare). Only our own openly licensed sources are compared: never TheTVDB, TMDB or IMDb
// (CLAUDE.md).

@Serializable
data class Gap(val field: String, val message: String)

/** How complete one series or movie is: a score from 0 to 100, its counts, and what's missing. */
@Serializable
data class EntryCoverage(
    val id: String,
    val kind: String,
    val title: String,
    val score: Int,
    val locked: Boolean,
    val titleLanguages: Int,
    val overviewLanguages: Int,
    val episodes: Int = 0,
    val episodesNumbered: Int = 0,
    val episodesWithTitle: Int = 0,
    val episodesWithOverview: Int = 0,
    val episodesWithDate: Int = 0,
    val credits: Int,
    val gaps: List<Gap>,
)

private fun displayTitle(title: Map<String, String>, original: String) = title["en"] ?: title[original] ?: title.values.firstOrNull() ?: "?"

/** Points per part of an entry; the score is the share of points it has. */
private class Score {
    private var have = 0.0
    private var possible = 0.0
    fun add(weight: Int, fraction: Double) {
        have += weight * fraction.coerceIn(0.0, 1.0)
        possible += weight
    }
    fun add(weight: Int, present: Boolean) = add(weight, if (present) 1.0 else 0.0)
    val value get() = if (possible == 0.0) 0 else (100 * have / possible).toInt()
}

fun coverage(s: Series, locked: Boolean): EntryCoverage {
    val gaps = mutableListOf<Gap>()
    val score = Score()
    fun need(present: Boolean, weight: Int, field: String, message: String) {
        score.add(weight, present)
        if (!present) gaps += Gap(field, message)
    }
    need("en" in s.title, 10, "title.en", "no English title")
    need("en" in s.overview, 15, "overview.en", "no English overview")
    need(s.originalLanguage == "en" || s.originalLanguage in s.overview, 5, "overview.${s.originalLanguage}", "no overview in the original language (${s.originalLanguage})")
    need(s.genres.isNotEmpty(), 5, "genres", "no genres")
    need(s.credits.isNotEmpty(), 10, "credits", "no cast or crew")
    need(s.firstAired != null, 5, "first_aired", "no first air date")
    need(s.networks.isNotEmpty(), 3, "networks", "no network")
    need(s.externalIds.isNotEmpty(), 2, "external_ids", "no ids in other databases")
    val numbered = s.orderings["aired"]?.seasons?.flatMap { it.episodes }?.toSet().orEmpty()
    val episodes = s.episodes
    val withTitle = episodes.count { "en" in it.title || it.title.isNotEmpty() }
    val withOverview = episodes.count { it.overview.isNotEmpty() }
    val withDate = episodes.count { it.aired != null }
    val placed = episodes.count { it.id in numbered }
    need(episodes.isNotEmpty(), 10, "episodes", "no episodes")
    if (episodes.isNotEmpty()) {
        fun part(count: Int, weight: Int, field: String, what: String) {
            score.add(weight, count.toDouble() / episodes.size)
            if (count < episodes.size) gaps += Gap(field, "${episodes.size - count} of ${episodes.size} episodes $what")
        }
        part(placed, 15, "orderings.aired", "not numbered in the aired order")
        part(withTitle, 8, "episodes.title", "without a title")
        part(withOverview, 8, "episodes.overview", "without an overview")
        part(withDate, 4, "episodes.aired", "without an air date")
    }
    return EntryCoverage(
        s.id, "series", displayTitle(s.title, s.originalLanguage), score.value, locked, s.title.size, s.overview.size,
        episodes.size, placed, withTitle, withOverview, withDate, s.credits.size, gaps,
    )
}

fun coverage(m: Movie, locked: Boolean): EntryCoverage {
    val gaps = mutableListOf<Gap>()
    val score = Score()
    fun need(present: Boolean, weight: Int, field: String, message: String) {
        score.add(weight, present)
        if (!present) gaps += Gap(field, message)
    }
    need("en" in m.title, 10, "title.en", "no English title")
    need("en" in m.overview, 20, "overview.en", "no English overview")
    need(m.originalLanguage == "en" || m.originalLanguage in m.overview, 5, "overview.${m.originalLanguage}", "no overview in the original language (${m.originalLanguage})")
    need(m.genres.isNotEmpty(), 10, "genres", "no genres")
    need(m.credits.isNotEmpty(), 20, "credits", "no cast or crew")
    need(m.releaseDates.isNotEmpty(), 15, "release_dates", "no release date")
    need(m.runtimeMinutes != null, 10, "runtime_minutes", "no runtime")
    need(m.studios.isNotEmpty(), 5, "studios", "no studio")
    need(m.externalIds.isNotEmpty(), 5, "external_ids", "no ids in other databases")
    return EntryCoverage(m.id, "movie", displayTitle(m.title, m.originalLanguage), score.value, locked, m.title.size, m.overview.size, credits = m.credits.size, gaps = gaps)
}

/** Every series and movie, least complete first. */
fun coverageReport(db: Database): List<EntryCoverage> {
    val locked = db.governance.lockedIds
    return (db.series.values.map { coverage(it, it.id in locked) } + db.movies.values.map { coverage(it, it.id in locked) })
        .sortedWith(compareBy({ it.score }, { it.title }))
}

fun coverageMarkdown(report: List<EntryCoverage>, limit: Int): String = buildString {
    val series = report.filter { it.kind == "series" }
    val episodes = series.sumOf { it.episodes }
    fun pct(a: Int, b: Int) = if (b == 0) "–" else "${100 * a / b}%"
    append("# Coverage\n\n")
    append("${series.size} series, ${report.size - series.size} movies; average score ${if (report.isEmpty()) 0 else report.sumOf { it.score } / report.size}.\n\n")
    append("| | Share |\n| --- | --- |\n")
    append("| With an English overview | ${pct(report.count { e -> e.gaps.none { it.field == "overview.en" } }, report.size)} |\n")
    append("| With cast or crew | ${pct(report.count { e -> e.gaps.none { it.field == "credits" } }, report.size)} |\n")
    append("| Episodes numbered | ${pct(series.sumOf { it.episodesNumbered }, episodes)} |\n")
    append("| Episodes with an overview | ${pct(series.sumOf { it.episodesWithOverview }, episodes)} |\n")
    append("| Episodes with an air date | ${pct(series.sumOf { it.episodesWithDate }, episodes)} |\n\n")
    append("## Least complete\n\n| Score | Entry | Title | Missing |\n| --- | --- | --- | --- |\n")
    report.take(limit).forEach { e ->
        append("| ${e.score} | `${e.id}` | ${e.title.replace("|", "\\|")}${if (e.locked) " 🔒" else ""} | ${e.gaps.take(4).joinToString("; ") { it.message }}${if (e.gaps.size > 4) "; …" else ""} |\n")
    }
}

fun coverageCsv(report: List<EntryCoverage>): String = buildString {
    append("id,kind,title,score,locked,title_languages,overview_languages,episodes,episodes_numbered,episodes_with_title,episodes_with_overview,episodes_with_date,credits,missing\n")
    fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
    report.forEach { e ->
        append(listOf(e.id, e.kind, q(e.title), e.score, e.locked, e.titleLanguages, e.overviewLanguages, e.episodes, e.episodesNumbered, e.episodesWithTitle, e.episodesWithOverview, e.episodesWithDate, e.credits, q(e.gaps.joinToString("; ") { it.message })).joinToString(","))
        append('\n')
    }
}

/** One field of an entry, compared with what the sources give now. */
@Serializable
data class FieldComparison(
    val field: String,
    val ours: String?,
    /** The source our value is credited to, or `contributor`. */
    val ourSource: String?,
    /** What Wikidata and Wikipedia give now, or null if they have nothing. */
    val sourcesNow: String?,
    val sourceNow: String?,
    /** same, would_update, contributor_differs, would_add, only_ours, gone_from_source */
    val status: String,
)

@Serializable
data class Comparison(val id: String, val title: String, val locked: Boolean, val fields: List<FieldComparison>, val gaps: List<Gap>, val records: List<EntrySource>)

private fun short(value: JsonElement): String {
    val text = when (value) {
        is JsonPrimitive -> value.content
        else -> value.toString()
    }
    return if (text.length > 120) text.take(117) + "…" else text
}

/**
 * Compares [stored] (an entry's JSON) with [fresh] (the same entry as the sources give it now; null
 * when they weren't asked), field by field.
 */
fun compareFields(stored: JsonObject, fresh: JsonObject?): List<FieldComparison> {
    val ours = values(stored)
    val now = values(fresh)
    return (ours.keys + now.keys).distinct().sorted().map { key ->
        val o = ours[key]
        val n = now[key]
        val ourSource = o?.let { it.second ?: "contributor" }
        val status = when {
            fresh == null -> if (o?.second == null) "contributor" else "imported"
            o != null && n != null && o.first == n.first -> "same"
            o != null && n != null -> if (o.second == null) "contributor_differs" else "would_update"
            o == null -> "would_add"
            o.second == null -> "only_ours"
            else -> "gone_from_source"
        }
        FieldComparison(key, o?.first?.let(::short), ourSource, n?.first?.let(::short), n?.second, status)
    }
}

/** nmdb compare: an entry against what the sources say now ([fetch]), with its gaps. */
fun compareEntry(root: Path, idOrItem: String, fetch: Boolean): Comparison {
    val db = validate(root).database
    val series = db.series.values.firstOrNull { it.id == idOrItem || it.externalIds[WIKIDATA] == idOrItem }
    val movie = db.movies.values.firstOrNull { it.id == idOrItem || it.externalIds[WIKIDATA] == idOrItem }
    val person = db.people.values.firstOrNull { it.id == idOrItem || it.externalIds[WIKIDATA] == idOrItem }
    val locked = db.governance.lockedIds
    val (stored: JsonObject, item: String?, gaps: List<Gap>, title: String) = when {
        series != null -> Quad(DataJson.encodeToJsonElement(Series.serializer(), series) as JsonObject, series.externalIds[WIKIDATA], coverage(series, false).gaps, displayTitle(series.title, series.originalLanguage))
        movie != null -> Quad(DataJson.encodeToJsonElement(Movie.serializer(), movie) as JsonObject, movie.externalIds[WIKIDATA], coverage(movie, false).gaps, displayTitle(movie.title, movie.originalLanguage))
        person != null -> Quad(DataJson.encodeToJsonElement(Person.serializer(), person) as JsonObject, null, emptyList(), person.name["en"] ?: person.name.values.firstOrNull() ?: person.id)
        else -> throw IllegalArgumentException("no series, movie or person $idOrItem in data/")
    }
    val id = stored["id"]!!.string()!!
    val fresh = if (fetch && item != null) {
        // Ask every Wikipedia edition the entry has values from, so none look gone.
        val records = (series?.sources ?: movie?.sources).orEmpty()
        val editions = (records.mapNotNull { r -> r.source.takeIf { it.startsWith("wikipedia:") }?.substringAfter(':') } + "en").filter { it in WIKIPEDIA_EDITIONS }.toSet()
        val importer = Importer(root, editions = editions, dryRun = true)
        if (series != null) importer.series(item) else importer.movie(item)
        importer.freshEntries[id]
    } else {
        null
    }
    val records = (series?.sources ?: movie?.sources ?: person?.sources).orEmpty()
    return Comparison(id, title, id in locked, compareFields(stored, fresh), gaps, records)
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

fun comparisonText(c: Comparison, all: Boolean): String = buildString {
    append("${c.title} (${c.id})${if (c.locked) ", locked" else ""}\n")
    c.records.forEach { append("  record: ${it.source} ${it.id} (retrieved ${it.retrieved})\n") }
    append('\n')
    val labels = mapOf(
        "same" to "same", "would_update" to "SOURCE CHANGED", "contributor_differs" to "CONTRIBUTOR DIFFERS",
        "would_add" to "SOURCE HAS MORE", "only_ours" to "ours only", "gone_from_source" to "GONE FROM SOURCE",
        "contributor" to "contributor", "imported" to "imported",
    )
    val shown = if (all) c.fields else c.fields.filter { it.status != "same" }
    val counts = c.fields.groupingBy { it.status }.eachCount()
    append(counts.entries.joinToString(", ") { "${it.value} ${labels[it.key]}" })
    append("\n\n")
    shown.forEach { f ->
        append("${labels[f.status]!!.padEnd(20)} ${f.field}\n")
        if (f.ours != null) append("    ours (${f.ourSource}): ${f.ours}\n")
        if (f.sourcesNow != null && f.status != "same") append("    now (${f.sourceNow ?: "?"}): ${f.sourcesNow}\n")
    }
    if (c.gaps.isNotEmpty()) {
        append("\nMissing:\n")
        c.gaps.forEach { append("  - ${it.message}\n") }
    }
}
