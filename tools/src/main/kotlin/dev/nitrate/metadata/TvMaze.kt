package dev.nitrate.metadata

import kotlin.io.path.exists
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Episodes from TVmaze (tvmaze.com), whose public API is licensed CC BY-SA 4.0 with a link back as
// credit (each entry records its TVmaze show, from which the plugin and the release name it). Series
// are matched by the TVmaze id Wikidata gives (P8600), never by searching. Used for what Wikipedia
// lacks: the episodes of series that have none (soaps, reality shows, dramas without an English
// episode list), the seasons and episodes an incomplete list lacks (TvMazeSeasons.kt), and summaries
// for episodes that have none. Only TVmaze's own fields are taken: never
// the ids it holds for other databases, nor its pictures.

internal const val TVMAZE = "tvmaze"

/** One episode as TVmaze lists it. [number] is null for specials. */
internal data class TvMazeEpisode(
    val id: Long,
    val name: String?,
    val season: Int,
    val number: Int?,
    val type: String,
    val airdate: String?,
    val runtime: Int?,
    val summary: String?,
)

/** A show's original language (as a tag) and the day it began. */
internal data class TvMazeShow(val language: String?, val premiered: String?)

internal fun tvMazeShow(body: String): TvMazeShow {
    val o = DataJson.parseToJsonElement(body).jsonObject
    fun str(key: String) = o[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
    // TVmaze names languages in English ("Japanese").
    val language = str("language")?.let { name -> java.util.Locale.getISOLanguages().firstOrNull { java.util.Locale.of(it).getDisplayLanguage(java.util.Locale.ENGLISH) == name } }
    return TvMazeShow(language, str("premiered")?.takeIf { Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$").matches(it) })
}

/** TVmaze's shows for series Wikidata gives no TVmaze id, by Wikidata item: imports/numbering/tvmaze-ids.txt ("series Q126960117 72724"). */
internal fun tvMazeIds(text: String): Map<String, String> =
    text.lines().mapNotNull { Regex("^\\s*series\\s+(Q[0-9]+)\\s+([1-9][0-9]{0,8})\\s*$").find(it.substringBefore('#'))?.destructured?.let { (item, show) -> item to show } }.toMap()

internal fun tvMazeIds(root: Path): Map<String, String> =
    root.resolve("imports/numbering/tvmaze-ids.txt").let { if (it.exists()) tvMazeIds(it.readText()) else emptyMap() }

class TvMaze(private val http: Http) {
    /** A show's episodes, specials included, or null if TVmaze has no such show. */
    internal fun episodes(showId: String): List<TvMazeEpisode>? {
        if (!Regex("^[1-9][0-9]{0,8}$").matches(showId)) return null
        val body = http.get("https://api.tvmaze.com/shows/$showId/episodes?specials=1") ?: return null
        return DataJson.parseToJsonElement(body).jsonArray.mapNotNull { parse(it.jsonObject) }
    }

    /** What TVmaze says of a show itself, or null if it has no such show. */
    internal fun show(showId: String): TvMazeShow? {
        if (!Regex("^[1-9][0-9]{0,8}$").matches(showId)) return null
        return http.get("https://api.tvmaze.com/shows/$showId")?.let(::tvMazeShow)
    }

    private fun parse(o: JsonObject): TvMazeEpisode? {
        fun str(key: String) = o[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        fun int(key: String) = o[key]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }
        return TvMazeEpisode(
            id = str("id")?.toLongOrNull() ?: return null,
            name = str("name"),
            season = int("season") ?: return null,
            number = int("number"),
            type = str("type") ?: "regular",
            airdate = str("airdate")?.takeIf { Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$").matches(it) },
            runtime = int("runtime")?.takeIf { it in 1..600 },
            summary = str("summary"),
        )
    }
}

/** TVmaze's summary (simple HTML paragraphs) as plain text, or null if there's none or it isn't plain prose. */
internal fun tvMazeText(html: String?): String? {
    if (html.isNullOrBlank()) return null
    val text = html.replace(Regex("</p>\\s*<p>"), " ").replace(Regex("<br\\s*/?>"), " ").replace(Regex("</?(p|b|i|em|strong)>"), "")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ").trim()
    return plainText(text)?.trim()?.takeIf { it.length >= 20 }
}

/** An episode name worth keeping: not a placeholder such as "Episode 12". */
internal fun tvMazeTitle(name: String?): String? {
    val n = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (Regex("^(episode|episodio|capítulo|capitulo|épisode|folge|aflevering|afsnit|odcinek|bölüm)\\s*#?\\s*[0-9.]+$", RegexOption.IGNORE_CASE).matches(n)) return null
    if (Regex("^#?[0-9.]+$").matches(n)) return null
    return plainText(n)?.trim()
}

data class TvMazeReport(val seriesBuilt: Int, val episodesAdded: Int, val seriesSummarised: Int, val summariesAdded: Int)

/**
 * Fills series in data/ from TVmaze, without importing them again: the episodes of series that have
 * none, the seasons and episodes an incomplete list lacks (TvMazeSeasons.kt), and summaries for
 * episodes that have none. Locked series are left alone. [only]: just these series (their ids).
 */
fun fillTvMaze(root: Path, http: Http = Http(), only: Set<String> = emptySet()): TvMazeReport {
    val db = validate(root).database
    val tvMaze = TvMaze(http)

    val today = LocalDate.now().toString()
    val byTvMaze = numberedByTvMazeItems(root)
    val withSpecials = specialsFromTvMazeItems(root)
    var built = 0
    var added = 0
    var summarised = 0
    var summaries = 0
    db.series.values.sortedBy { it.id }.forEach { s ->
        if (only.isNotEmpty() && s.id !in only) return@forEach
        val show = s.externalIds[TVMAZE] ?: return@forEach
        if (s.id in db.governance.lockedIds) return@forEach
        val listed = tvMaze.episodes(show) ?: return@forEach
        val path = entryFile(root, s.id)
        val current = DataJson.decodeFromString(Series.serializer(), path.readText())
        val record = EntrySource(TVMAZE, show, today)
        val updated = if (current.episodes.isEmpty()) {
            episodesFromTvMaze(current, listed, record).also { if (it != null) { built++; added += it.episodes.size } }
        } else {
            val whole = withTvMazeSeasons(current, current, listed, record, s.externalIds[WIKIDATA] in byTvMaze) { println("${s.id}: $it") }
                .let { if (s.externalIds[WIKIDATA] in withSpecials) withTvMazeSpecials(it, current, listed, record) else it }
            if (whole !== current) added += whole.episodes.size - current.episodes.size
            summariesFromTvMaze(whole, listed, record).also { (_, n) -> if (n > 0) { summarised++; summaries += n } }.first.takeIf { it !== current }
        } ?: return@forEach
        path.writeText(canonical(Series.serializer(), updated))
        println("${s.id}: ${if (current.episodes.isEmpty()) "${updated.episodes.size} episodes" else "additions"} from TVmaze show $show")
    }
    return TvMazeReport(built, added, summarised, summaries)
}

/** A series' episodes and aired order from TVmaze's list, for a series that has none; null if the list has no numbered episodes. */
internal fun episodesFromTvMaze(s: Series, listed: List<TvMazeEpisode>, record: EntrySource, ids: () -> String = { newId(Kind.EPISODE) }): Series? {
    val regular = listed.filter { it.number != null && it.season >= 1 && it.type == "regular" }
        .distinctBy { it.season to it.number }.sortedWith(compareBy({ it.season }, { it.number }))
    if (regular.isEmpty()) return null
    // Specials TVmaze counts as part of the story (a holiday special, a reunion); the minor ones it lists
    // (featurettes, recaps) are left out.
    val specials = listed.filter { it.type == "significant_special" && it.airdate != null }.sortedBy { it.airdate }
    val titled = s.originalLanguage == "en" // TVmaze's names for other shows mix languages: kept only for English ones.
    val episodes = mutableListOf<Episode>()
    val seasons = sortedMapOf<Int, MutableList<String>>()
    fun episode(e: TvMazeEpisode, kind: SpecialKind? = null) = fromTvMaze(e, ids(), titled, record.retrieved, kind)
    regular.forEach { e -> episode(e).also { episodes += it; seasons.getOrPut(e.season) { mutableListOf() } += it.id } }
    specials.forEach { e -> episode(e, SpecialKind.SPECIAL).also { episodes += it; seasons.getOrPut(0) { mutableListOf() } += it.id } }
    val ordering = Ordering(OrderingType.AIRED, seasons = seasons.map { (n, list) -> Season(n, if (n == 0) mapOf("en" to "Specials") else emptyMap(), episodes = list) })
    return s.copy(
        episodes = episodes,
        orderings = s.orderings + ("aired" to ordering),
        sources = (s.sources + record).distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id })),
        provenance = s.provenance + ("orderings.aired" to Provenance(TVMAZE)),
    )
}

/** An episode as TVmaze has it, with the id [id]; its name only when [titled] (see [episodesFromTvMaze]). */
internal fun fromTvMaze(e: TvMazeEpisode, id: String, titled: Boolean, retrieved: String, kind: SpecialKind? = null): Episode {
    val title = tvMazeTitle(e.name)?.takeIf { titled }
    val overview = tvMazeText(e.summary)
    val provenance = buildMap {
        if (title != null) put("title.en", Provenance(TVMAZE))
        if (overview != null) put("overview.en", Provenance(TVMAZE))
        if (e.airdate != null) put("aired", Provenance(TVMAZE))
        if (e.runtime != null) put("runtime_minutes", Provenance(TVMAZE))
        put("external_ids.tvmaze", Provenance(TVMAZE))
    }
    return Episode(
        id = id,
        title = title?.let { mapOf("en" to it) }.orEmpty(),
        overview = overview?.let { mapOf("en" to it) }.orEmpty(),
        aired = e.airdate,
        runtimeMinutes = e.runtime,
        kind = kind,
        externalIds = mapOf(TVMAZE to e.id.toString()),
        sources = listOf(EntrySource(TVMAZE, e.id.toString(), retrieved)),
        provenance = provenance.toSortedMap(),
    )
}

/**
 * Summaries from TVmaze for episodes that have none, matched by season and number in the aired order
 * and only when the air date (within two days) or the title agrees too, so a list numbered
 * differently never puts a summary on the wrong episode. Returns the series and how many it got.
 */
internal fun summariesFromTvMaze(s: Series, listed: List<TvMazeEpisode>, record: EntrySource): Pair<Series, Int> {
    val aired = s.orderings.values.firstOrNull { it.type == OrderingType.AIRED } ?: return s to 0
    val byNumber = listed.filter { it.number != null }.groupBy { it.season to it.number!! }.filterValues { it.size == 1 }.mapValues { it.value.single() }
    val place = aired.seasons.filter { it.number >= 1 }.flatMap { season -> season.episodes.mapIndexed { i, id -> id to (season.number to i + 1) } }.toMap()
    fun same(a: String?, b: String?) = a != null && b != null && a.lowercase().filter(Char::isLetterOrDigit) == b.lowercase().filter(Char::isLetterOrDigit)
    fun near(a: String?, b: String?) = a != null && b != null && runCatching {
        kotlin.math.abs(LocalDate.parse(a).toEpochDay() - LocalDate.parse(b).toEpochDay()) <= 2
    }.getOrDefault(false)
    var count = 0
    val episodes = s.episodes.map { e ->
        if ("en" in e.overview) return@map e
        val match = place[e.id]?.let(byNumber::get) ?: return@map e
        if (!near(e.aired, match.airdate) && !same(e.title["en"], match.name)) return@map e
        val text = tvMazeText(match.summary) ?: return@map e
        count++
        e.copy(
            overview = e.overview + ("en" to text),
            sources = (e.sources + EntrySource(TVMAZE, match.id.toString(), record.retrieved)).distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id })),
            provenance = e.provenance + ("overview.en" to Provenance(TVMAZE)),
        )
    }
    if (count == 0) return s to 0
    return s.copy(
        episodes = episodes,
        sources = (s.sources + record).distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id })),
    ) to count
}
