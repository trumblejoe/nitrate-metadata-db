package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Importing series, movies and people from Wikidata (CC0) and Wikipedia (CC BY-SA 4.0).
//
// Every value carries its provenance, and every entry its records in the sources, so the credit is
// always right and a source's data can be taken out again (remove-source). Importing again updates
// only values that came from the same source: what contributors added or corrected is never
// overwritten. Nothing is guessed: dates must be known to the day (or month or year, for people),
// and a season is numbered only when every episode in it has a known number.

/** Wikidata label codes we import, and the language tags they become. */
internal val LABEL_LANGUAGES = linkedMapOf(
    "en" to "en", "es" to "es", "fr" to "fr", "de" to "de", "it" to "it", "pt" to "pt", "pt-br" to "pt-BR",
    "nl" to "nl", "sv" to "sv", "da" to "da", "nb" to "nb", "fi" to "fi", "pl" to "pl", "cs" to "cs", "hu" to "hu",
    "el" to "el", "ru" to "ru", "uk" to "uk", "tr" to "tr", "ar" to "ar", "he" to "he", "hi" to "hi", "th" to "th",
    "vi" to "vi", "id" to "id", "ja" to "ja", "ko" to "ko", "zh" to "zh", "zh-hans" to "zh-Hans", "zh-hant" to "zh-Hant",
)

/** Wikipedia editions we take summaries from, and the language tag of their text. */
internal val WIKIPEDIA_EDITIONS = linkedMapOf(
    "en" to "en", "es" to "es", "fr" to "fr", "de" to "de", "it" to "it", "pt" to "pt", "nl" to "nl", "sv" to "sv",
    "da" to "da", "no" to "nb", "fi" to "fi", "pl" to "pl", "cs" to "cs", "hu" to "hu", "el" to "el", "ru" to "ru",
    "uk" to "uk", "tr" to "tr", "ar" to "ar", "he" to "he", "hi" to "hi", "th" to "th", "vi" to "vi", "id" to "id",
    "ja" to "ja", "ko" to "ko", "zh" to "zh",
)

internal const val WIKIDATA = "wikidata"
private const val MINUTE = "http://www.wikidata.org/entity/Q7727"
private const val MAX_CAST = 20
private const val MAX_CREW_PER_ROLE = 10
private const val MAX_GUESTS = 10

/** Words that, with a number, make a placeholder rather than a title ("Episode 3", "1. epizód", "第3話"). */
private val PLACEHOLDER_WORDS = setOf(
    "episode", "épisode", "episodio", "episódio", "episodi", "folge", "aflevering", "afsnit", "avsnitt", "jakso", "odcinek",
    "epizód", "epizoda", "rész", "bölüm", "серия", "эпизод", "епізод", "серія", "επεισόδιο", "פרק", "حلقة", "エピソード",
    "第話", "第集", "第话", "화", "회", "제화", "제회", "tập", "ตอนที่", "ep",
)

/** A language tag without its region: `en-US` → `en`, `pt-BR` → `pt`, `zh-Hant` stays. */
internal fun withoutRegion(tag: String): String =
    tag.split('-').filterIndexed { i, part -> i == 0 || !(part.length == 2 && part.all { it.isUpperCase() } || part.all { it.isDigit() }) }.joinToString("-")

/** Whether a label is a placeholder: a number and one of [PLACEHOLDER_WORDS], nothing else. */
internal fun isPlaceholderTitle(label: String): Boolean =
    label.any { it.isDigit() } && label.lowercase().replace(Regex("[0-9\\s.:#º°,()\\-]"), "") in PLACEHOLDER_WORDS
private val LANGUAGE_TAG = Regex("^[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?$")

/** Wikidata genre labels (in English) to our genres. */
/** Wikidata genres that are styles in data/tags.json rather than genres: the tag each becomes. */
/** Wikidata classes of films (television film, film): a special that is one is of kind film. */
private val FILM_CLASSES = setOf("Q506240", "Q11424")

/** Wikidata classes of specials that aren't episodes (television special). */
private val SPECIAL_CLASSES = setOf("Q1261214")

/** Installment titles that name nothing but their place ("Webisode 3", "Part 2"). */
private val GENERIC_PART = Regex("(?i)^(webisode|episode|part|chapter|minisode|installment|short)\\s*\\d+$")

internal val GENRE_TAGS = mapOf("film noir" to "film_noir", "neo-noir" to "film_noir", "silent film" to "silent_film")

private val GENRE_WORDS = listOf(
    "action" to "action", "adventure" to "adventure", "animated" to "animation", "animation" to "animation", "anime" to "anime",
    "biographical" to "biography", "biopic" to "biography", "children's" to "children", "children" to "children",
    "comedy" to "comedy", "sitcom" to "comedy", "crime" to "crime", "heist" to "crime", "gangster" to "crime",
    "police procedural" to "crime", "detective" to "crime", "documentary" to "documentary", "docuseries" to "documentary",
    "drama" to "drama", "family" to "family", "fantasy" to "fantasy", "cooking" to "food", "food" to "food",
    "game show" to "game_show", "quiz show" to "game_show", "historical" to "history", "history" to "history",
    "period drama" to "history", "horror" to "horror", "martial arts" to "martial_arts", "musical" to "musical",
    "music" to "music", "mystery" to "mystery", "news" to "news", "reality" to "reality", "romance" to "romance",
    "romantic" to "romance", "science fiction" to "science_fiction", "sci-fi" to "science_fiction", "cyberpunk" to "science_fiction",
    "space opera" to "science_fiction", "soap opera" to "soap", "sport" to "sport", "sports" to "sport", "talk show" to "talk_show",
    "thriller" to "thriller", "suspense" to "thriller", "travel" to "travel", "war" to "war", "western" to "western",
)

class ImportReport(val written: List<String>, val notes: List<String>)

/** Imports from Wikidata and Wikipedia into `data/` under [root]. */
class Importer(
    private val root: Path,
    http: Http = Http(),
    /** The Wikipedia editions to take summaries from; fewer editions make a large import much faster. */
    private val editions: Collection<String> = WIKIPEDIA_EDITIONS.keys,
    /** English episode lists from Wikimedia's download (`nmdb wikipedia-download`), if there is a finished one. */
    episodeLists: EpisodeListStore? = null,
    /** Work out what the sources say now without writing anything (nmdb compare); see [freshEntries]. */
    private val dryRun: Boolean = false,
    /**
     * Where new series and movies go: data/ (core) or full/ (Tiers.kt). Entries already here stay
     * where they are, and a person goes to data/ whenever a core entry credits them, else full/.
     */
    private val tier: Tier = Tier.CORE,
) {
    /** In a dry run: each entry as the sources give it now, by id, before merging with what's stored. */
    val freshEntries = linkedMapOf<String, JsonObject>()

    private val wikidata = Wikidata(http, LABEL_LANGUAGES.keys)
    private val wikipedia = Wikipedia(http, episodeLists)
    private val commons = Commons(http)
    private val tvMaze = TvMaze(http)
    private val byTvMaze = numberedByTvMazeItems(root)
    private val ends = seriesEnds(root)
    private val tvMazeIds = tvMazeIds(root)
    private val tvMazeSpecials = specialsFromTvMazeItems(root)
    private val today = LocalDate.now(ZoneOffset.UTC).toString()
    private val data = root.resolve("data")
    private val existing = validate(root).database
    private val genreIds = existing.genres.mapTo(hashSetOf()) { it.id }
    private val tagIds = existing.tags.mapTo(hashSetOf()) { it.id }

    /** People by Wikidata item: those already in data/, and those this run creates. */
    private val peopleByItem = existing.people.values.mapNotNull { p -> p.externalIds[WIKIDATA]?.let { it to p.id } }.toMap().toMutableMap()
    private val peopleToImport = linkedSetOf<String>()

    /** Which person each outside id (IMDb, TMDB) belongs to: those in data/, and those this run imports. */
    private val personIdOwners = existing.people.values.flatMap { p -> p.externalIds.filterKeys { it != WIKIDATA }.map { it.toPair() to p.id } }
        .toMap().toMutableMap()

    /**
     * Which series or movie each outside id (TheTVDB, TMDB, IMDb…) belongs to: those in data/, and
     * those this run imports. Wikidata often has a franchise's sequels or seasons as items of their
     * own that carry the franchise's ids: the entry that has an id first keeps it (see [unclaimed]).
     */
    private val titleIdOwners = mapOf(
        Kind.SERIES to existing.series.values.flatMap { s -> s.externalIds.filterKeys { it != WIKIDATA }.map { it.toPair() to s.id } }.toMap().toMutableMap(),
        Kind.MOVIE to existing.movies.values.flatMap { m -> m.externalIds.filterKeys { it != WIKIDATA }.map { it.toPair() to m.id } }.toMap().toMutableMap(),
    )

    /**
     * The outside ids among [ids] that another entry of [kind] already has, so [id] must go without
     * them (each is noted); the rest are recorded as [id]'s.
     */
    private fun claimed(kind: Kind, id: String, what: String, ids: Map<String, String>): Set<String> =
        claimIds(titleIdOwners.getValue(kind), id, ids).onEach { (source, owner) ->
            note("$what: its $source id ${ids[source]} already belongs to $owner; left out (a sequel or season Wikidata lists apart from its series?)")
        }.keys

    /** Which series each episode's outside id (IMDb…) belongs to: those in data/, and those this run imports. */
    private val episodeIdOwners = existing.series.values.flatMap { s -> s.episodes.flatMap { ep -> ep.externalIds.filterKeys { it != WIKIDATA }.map { it.toPair() to s.id } } }
        .toMap().toMutableMap()

    private val written = mutableListOf<String>()
    private val notes = mutableListOf<String>()

    /** The people the core entries this run wrote credit: their files belong in data/. */
    private val coreCredited = hashSetOf<String>()

    fun series(item: String) {
        val e = wikidata.entity(item) ?: return note("$item: not found on Wikidata")
        val old = existing.series.values.firstOrNull { it.externalIds[WIKIDATA] == item }
        if (!dryRun && old != null && old.id in existing.governance.lockedIds) return note("$item: ${old.id} is locked (governance/locks.json), left as it is")
        val p = Recorder(today).also { it.record(WIKIDATA, item) }
        val name = e.label() ?: item
        println("Series $item, $name")

        val episodeIds = wikidata.query("SELECT ?item WHERE { ?item wdt:P179 wd:$item; wdt:P31/wdt:P279* wd:Q1983062 }")
        val end = ends[item]
        fun day(ep: WdEntity?) = ep?.times("P577")?.mapNotNull { it.day() }?.minOrNull()
        val every = wikidata.entities(episodeIds)
        val everySeason = seasons(item, name, every.values)
        val wikidataSeasons = seasonsUntil(end, everySeason) { day(every[it]) }
        val later = (everySeason - wikidataSeasons.keys).values.flatten().toSet()
        val episodes = if (end == null) every else every.filter { (id, ep) -> id !in later && day(ep).let { it == null || it <= end } }
        prefetchReferences(listOf(e) + episodes.values, listOf("P136", "P449", "P272", "P495", "P364", "P161", "P57", "P58", "P170", "P86", "P162", "P4908"))
        prefetchSummaries(listOf(e) + episodes.values)

        // A series Wikidata says little about, linked to TVmaze by hand: what's missing comes from there.
        val linked = tvMazeIds[item]?.let { id -> tvMaze.show(id)?.let { id to it } }
        fun fromTvMaze(key: String) { p.from(TVMAZE, key); p.record(TVMAZE, linked!!.first) }

        val language = originalLanguage(e)?.also { p.wd("original_language") } ?: linked?.second?.language?.also { fromTvMaze("original_language") } ?: return note("$item ($name): no original language on Wikidata, skipped")
        val title = titles(e, language, p, "title") ?: return note("$item ($name): no title in its original language ($language), skipped")
        val overview = overviews(e, p)
        val list = if ("en" in editions) episodeList(e, name, item)?.until(end) else null
        val slots = reconcile(item, name, wikidataSeasons, episodes, list?.seasons.orEmpty()) { list?.usedForNumbering = true }
        val placedItems = slots.values.flatten().mapNotNull { it.item }.toSet()
        val unplaced = episodes.size - placedItems.size
        if (unplaced > 0) note("$item ($name): $unplaced of ${episodes.size} episodes on Wikidata couldn't be numbered and were left out")

        // Episodes an earlier import took from another series' list aren't this one's: their ids aren't used again.
        val before = old?.takeUnless { s -> s.sources.any { it.source == "wikipedia:en" && it.id in othersLists } }
        // Episode ids: kept for episodes already here, matched by Wikidata item, or for Wikipedia-only
        // episodes by their place in the aired order last time.
        val oldEpisodeByItem = before?.episodes.orEmpty().mapNotNull { ep -> ep.externalIds[WIKIDATA]?.let { it to ep.id } }.toMap()
        // One TVmaze gave (TvMazeSeasons.kt) is matched by its title or date only: the places around it
        // may have been filled since.
        val oldPlaces = before?.listedOrdering()?.seasons.orEmpty()
        val oldByPlace = oldPlaces.flatMap { s -> s.episodes.mapIndexed { i, id -> (s.number to i + 1) to id } }.toMap()
        val withoutItem = before?.episodes.orEmpty().filter { WIKIDATA !in it.externalIds }.map { it.id }.toSet()
        val seasonsWithTvMaze = before?.episodes.orEmpty().filter { it.isFromTvMazeOnly() }.map { it.id }.toSet().let { added -> oldPlaces.filter { s -> s.number >= 1 && s.episodes.any { it in added } }.map { it.number }.toSet() }
        val oldEpisodesById = before?.episodes.orEmpty().associateBy { it.id }
        fun oldLike(number: Int, place: Int, slot: Slot, taken: Set<String>): String? {
            val row = slot.row ?: return null
            val there = oldPlaces.firstOrNull { it.number == number }?.episodes.orEmpty().filter { it in withoutItem && it !in taken }.map(oldEpisodesById::getValue)
            return likeRow(row.title, row.aired, there, oldByPlace[number to place])
        }
        val freshEpisodes = mutableListOf<Episode>()
        val seasonIds = sortedMapOf<Int, List<String>>()
        slots.forEach { (number, row) ->
            val takenHere = hashSetOf<String>()
            val moved = movedRows(row.map { it.row?.title }, oldPlaces.firstOrNull { it.number == number }?.episodes.orEmpty().map(oldEpisodesById::getValue))
            seasonIds[number] = row.mapIndexed { i, slot ->
                val id = slot.item?.let { oldEpisodeByItem[it] }
                    ?: moved?.get(i)?.takeIf { slot.item == null && it in withoutItem }
                    ?: (if (number in seasonsWithTvMaze) oldLike(number, i + 1, slot, takenHere) else oldByPlace[number to i + 1]?.takeIf { slot.item == null && it in withoutItem })?.takeIf { it !in takenHere }
                    ?: newId(Kind.EPISODE)
                takenHere += id
                val fromWikidata = slot.item?.let { episode(episodes.getValue(it), id, language) }
                freshEpisodes += withWikipedia(fromWikidata ?: Episode(id), slot.row, list?.pageFor(number), language)
                id
            }
        }
        // Specials (season 0) from Wikipedia's list, in the order they aired, each placed among the
        // regular episodes by its air date. A webisode series whose own article lists its
        // installments gets each installment as a special too, its combined row naming them as its
        // parts. Specials are matched to Wikidata's episodes, films and specials of the series. Ids
        // are kept for specials already here: by Wikidata item, else by title, else by place.
        val specialPlacements = sortedMapOf<String, SpecialPlacement>()
        if (list != null && list.specials.isNotEmpty() && 0 !in seasonIds && seasonIds.isNotEmpty()) {
            val oldSpecials = before?.listedOrdering()?.seasons?.firstOrNull { it.number == 0 }?.episodes.orEmpty()
            val oldById = before?.episodes.orEmpty().associateBy { it.id }
            val oldByTitle = oldSpecials.mapNotNull { id -> oldById[id]?.title?.get("en")?.let { normalize(it) to id } }.toMap()
            val taken = seasonIds.values.flatten().toMutableSet()
            val placed = placedItems.toMutableSet()
            val specialItems = episodes + specialEntities(item)

            // Each special with its installments, if its article lists them.
            val groups = list.specials.map { (row, page) -> Triple(row, page, installments(row, item, name)) }
            groups.forEach { (_, _, parts) -> parts.firstOrNull()?.let { list.extraPages += it.second } }
            val singles = inAiredOrder(groups.flatMap { (row, page, parts) -> listOf(row to page) + parts }) { it.first.aired }
            // A combined special comes right after its last installment.
            val ordered = singles.filter { s -> groups.none { (row, _, parts) -> parts.isNotEmpty() && row == s.first } }.toMutableList()
            groups.filter { it.third.isNotEmpty() }.forEach { (row, page, parts) ->
                ordered.add(ordered.indexOf(parts.last()) + 1, row to page)
            }

            val idOf = hashMapOf<WpEpisode, String>()
            val specials = ordered.mapIndexed { place, (row, page) ->
                val epItem = matchSpecial(row, specialItems, placed)
                val id = (epItem?.let { oldEpisodeByItem[it] }
                    ?: row.title?.let { oldByTitle[normalize(it)] }
                    ?: oldSpecials.getOrNull(place)?.takeIf { it in withoutItem })
                    ?.takeIf { it !in taken } ?: newId(Kind.EPISODE)
                taken += id
                idOf[row] = id
                val entity = epItem?.let { specialItems.getValue(it) }
                val fromWikidata = entity?.let { episode(it, id, language) }
                val kind = if (entity != null && entity.items("P31").any { it in FILM_CLASSES }) SpecialKind.FILM else row.kind ?: SpecialKind.SPECIAL
                withWikipedia(fromWikidata ?: Episode(id), row, page, language).let { e ->
                    val source = if (entity != null && kind == SpecialKind.FILM) WIKIDATA else "wikipedia:en"
                    freshEpisodes += citing(e.copy(kind = kind, provenance = e.provenance + ("kind" to Provenance(source))), source, page)
                }
                id
            }
            groups.filter { it.third.isNotEmpty() }.forEach { (row, _, parts) ->
                val combined = idOf.getValue(row)
                val index = freshEpisodes.indexOfFirst { it.id == combined }
                val e = freshEpisodes[index]
                freshEpisodes[index] = citing(e.copy(parts = parts.map { idOf.getValue(it.first) }, provenance = e.provenance + ("parts" to Provenance("wikipedia:en"))), "wikipedia:en", parts.first().second)
            }
            freshEpisodes.replaceAll(withCuts(freshEpisodes, specials.toSet(), language))
            val airedOn = freshEpisodes.associate { it.id to it.aired }
            val regular = seasonIds.mapValues { (_, ids) -> ids.map { airedOn[it] } }
            specials.forEach { id -> placeSpecial(airedOn[id], regular)?.let { specialPlacements[id] = it } }
            seasonIds[0] = specials
            list.usedForNumbering = true
            list.usedSpecials = true
        }
        val orderings = if (seasonIds.isEmpty()) emptyMap() else {
            if (list != null && list.usedForNumbering) {
                list.pages.forEach { p.record("wikipedia:en", it) }
                p.wp("en", "orderings.aired")
            } else {
                p.wd("orderings.aired")
            }
            mapOf("aired" to Ordering(type = OrderingType.AIRED, seasons = seasonIds.map { (n, ids) -> Season(n, episodes = ids) }, specials = specialPlacements))
        }

        val firstAired = (e.times("P580") + e.times("P577")).mapNotNull { it.day() }.minOrNull()?.also { p.wd("first_aired") }
            ?: linked?.second?.premiered?.also { fromTvMaze("first_aired") }
        val lastAired = e.times("P582").mapNotNull { it.day() }.maxOrNull()?.also { p.wd("last_aired") }
        val status = when {
            lastAired != null -> SeriesStatus.ENDED
            firstAired != null && firstAired > today -> SeriesStatus.UPCOMING
            else -> null
        }?.also { p.wd("status") }

        val seriesId = old?.id ?: newId(Kind.SERIES)
        val fresh = Series(
            id = seriesId,
            title = title,
            originalLanguage = language,
            aliases = aliases(e, title).also { if (it.isNotEmpty()) p.wd("aliases") },
            overview = overview,
            premise = premises(e, p, series = true),
            type = seriesType(e.items("P31"), e.items("P136").mapNotNull { wikidata.entity(it)?.labels?.get("en")?.lowercase() })?.also { p.wd("type") },
            status = status,
            firstAired = firstAired,
            lastAired = lastAired?.takeIf { firstAired == null || it >= firstAired },
            countries = countries(e).also { if (it.isNotEmpty()) p.wd("countries") },
            networks = e.items("P449").mapNotNull { wikidata.entity(it)?.label() }.distinct().also { if (it.isNotEmpty()) p.wd("networks") },
            studios = e.items("P272").mapNotNull { wikidata.entity(it)?.label() }.distinct().also { if (it.isNotEmpty()) p.wd("studios") },
            homepage = homepage(e, p),
            trailers = trailers(e, p),
            contentRatings = ratingsOf(e).also { r -> r.keys.forEach { p.wd("content_ratings.$it") } },
            images = images(e, p, TITLE_IMAGES),
            genres = genres(e, item).also { if (it.isNotEmpty()) p.wd("genres") },
            tags = genreTags(e),
            runtimeMinutes = runtime(e)?.also { p.wd("runtime_minutes") },
            externalIds = externalIds(e, Kind.SERIES, mapOf("tvdb" to "P4835", "tmdb" to "P4983", "imdb" to "P345", "anidb" to "P5646", "tvmaze" to "P8600"), p)
                .let { ids -> if (TVMAZE in ids || linked == null) ids else ids + (TVMAZE to linked.first).also { fromTvMaze("external_ids.tvmaze") } },
            credits = credits(e, p, cast = true, guests = false, "P170" to Role.CREATOR, "P57" to Role.DIRECTOR, "P58" to Role.WRITER, "P86" to Role.COMPOSER, "P162" to Role.PRODUCER),
            episodes = uniqueEpisodeIds(freshEpisodes, old?.id ?: seriesId, item, name),
            orderings = orderings,
        ).let { it.copy(sources = p.records, provenance = p.provenance) }.let { s ->
            val taken = claimed(Kind.SERIES, s.id, "$item ($name)", s.externalIds)
            s.copy(externalIds = s.externalIds - taken, provenance = s.provenance - taken.map { "external_ids.$it" }.toSet())
        }.let { withTvMaze(it, before) }
        if (fresh.lastAired == null && lastAired != null) note("$item ($name): end date before start date on Wikidata, left out")

        if (dryRun) {
            freshEntries[fresh.id] = encode(Series.serializer(), fresh)
            return
        }
        imported(e, KnownTitle(fresh.id, TitleType.SERIES, fresh.externalIds, fresh.firstAired))
        val merged = merge(old?.let { encode(Series.serializer(), it) }, encode(Series.serializer(), fresh), isSeries = true, what = "$item ($name)")
        save(pathFor(fresh.id), Series.serializer(), merged)
    }

    fun movie(item: String) {
        val e = wikidata.entity(item) ?: return note("$item: not found on Wikidata")
        val old = existing.movies.values.firstOrNull { it.externalIds[WIKIDATA] == item }
        if (!dryRun && old != null && old.id in existing.governance.lockedIds) return note("$item: ${old.id} is locked (governance/locks.json), left as it is")
        val p = Recorder(today).also { it.record(WIKIDATA, item) }
        val name = e.label() ?: item
        println("Movie $item, $name")
        prefetchReferences(listOf(e), listOf("P136", "P272", "P495", "P364", "P161", "P57", "P58", "P86", "P162"))
        prefetchSummaries(listOf(e))
        val releaseCountries = e.statements("P577").mapNotNull { (it.qualifier("P291") as? WdValue.Item)?.id }
        wikidata.entities(releaseCountries)

        val language = originalLanguage(e) ?: return note("$item ($name): no original language on Wikidata, skipped")
        val title = titles(e, language, p, "title") ?: return note("$item ($name): no title in its original language ($language), skipped")
        val countries = countries(e)

        // The earliest release is the premiere; dates for a named country are its theatrical release.
        val dated = e.statements("P577").mapNotNull { st ->
            val day = (st.value as? WdValue.Time)?.day() ?: return@mapNotNull null
            val country = (st.qualifier("P291") as? WdValue.Item)?.let { wikidata.entity(it.id)?.strings("P297")?.firstOrNull() }
            day to country
        }.sortedBy { it.first }
        val releases = buildList {
            dated.firstOrNull()?.let { (day, country) -> (country ?: countries.firstOrNull())?.let { add(ReleaseDate(it, day, ReleaseType.PREMIERE)) } }
            dated.drop(1).forEach { (day, country) -> if (country != null) add(ReleaseDate(country, day, ReleaseType.THEATRICAL)) }
        }.distinct()

        val fresh = Movie(
            id = old?.id ?: newId(Kind.MOVIE),
            title = title,
            originalLanguage = language.also { p.wd("original_language") },
            aliases = aliases(e, title).also { if (it.isNotEmpty()) p.wd("aliases") },
            overview = overviews(e, p),
            premise = premises(e, p, series = false),
            releaseDates = releases.also { if (it.isNotEmpty()) p.wd("release_dates") },
            runtimeMinutes = runtime(e)?.also { p.wd("runtime_minutes") },
            countries = countries.also { if (it.isNotEmpty()) p.wd("countries") },
            studios = e.items("P272").mapNotNull { wikidata.entity(it)?.label() }.distinct().also { if (it.isNotEmpty()) p.wd("studios") },
            genres = genres(e, item).also { if (it.isNotEmpty()) p.wd("genres") },
            tags = genreTags(e),
            homepage = homepage(e, p),
            trailers = trailers(e, p),
            contentRatings = ratingsOf(e).also { r -> r.keys.forEach { p.wd("content_ratings.$it") } },
            images = images(e, p, TITLE_IMAGES),
            externalIds = externalIds(e, Kind.MOVIE, mapOf("tmdb" to "P4947", "imdb" to "P345"), p),
            credits = credits(e, p, cast = true, guests = false, "P57" to Role.DIRECTOR, "P58" to Role.WRITER, "P86" to Role.COMPOSER, "P162" to Role.PRODUCER),
        ).let { it.copy(sources = p.records, provenance = p.provenance) }.let { m ->
            val taken = claimed(Kind.MOVIE, m.id, "$item ($name)", m.externalIds)
            m.copy(externalIds = m.externalIds - taken, provenance = m.provenance - taken.map { "external_ids.$it" }.toSet())
        }

        if (dryRun) {
            freshEntries[fresh.id] = encode(Movie.serializer(), fresh)
            return
        }
        imported(e, KnownTitle(fresh.id, TitleType.MOVIE, fresh.externalIds, released(fresh)))
        val merged = merge(old?.let { encode(Movie.serializer(), it) }, encode(Movie.serializer(), fresh), isSeries = false, what = "$item ($name)")
        save(pathFor(fresh.id), Movie.serializer(), merged)
    }

    /** The titles this run imported, and the Wikidata items of the collections they're in, or were. */
    private val importedTitles = linkedMapOf<String, KnownTitle>()
    private val collectionsToUpdate = linkedSetOf<String>()

    private fun imported(e: WdEntity, title: KnownTitle) {
        importedTitles[title.id] = title
        collectionsToUpdate += e.items("P179") + e.items("P8345")
        existing.collections.values.filter { c -> c.contains.any { it.id == title.id } }.mapNotNullTo(collectionsToUpdate) { it.externalIds[WIKIDATA] }
    }

    /**
     * Makes or updates the collections the imported titles are in (Collections.kt), or [only] those of
     * the Wikidata items given, or [all] that anything here is in. Titles' own import never fails for
     * it: what couldn't be read is noted, and the next import tries again.
     */
    fun collections(all: Boolean = false, only: Collection<String> = emptyList()) {
        val known = existing.movies.values.map { KnownTitle(it.id, TitleType.MOVIE, it.externalIds, released(it)) } +
            existing.series.values.map { KnownTitle(it.id, TitleType.SERIES, it.externalIds, it.firstAired) }
        val collections = CollectionImporter(root, wikidata, wikipedia, editions, existing.collections, existing.governance.lockedIds, known.associateBy { it.id }.plus(importedTitles).values)
        try {
            val wanted = if (all) collections.collectionsOf() + existing.collections.values.mapNotNull { it.externalIds[WIKIDATA] } else collectionsToUpdate + only
            if (wanted.isEmpty()) return
            println("Collections: ${wanted.size}")
            val report = collections.update(wanted)
            written += report.written + report.deleted
            report.notes.forEach(::note)
        } catch (e: IllegalStateException) {
            if (all || only.isNotEmpty()) throw e
            note("collections not updated: ${e.message}")
        } catch (e: java.io.IOException) {
            if (all || only.isNotEmpty()) throw e
            note("collections not updated: ${e.message}")
        }
    }

    /** Imports (or updates) everyone the imported series and movies credit; call after them. */
    fun people() {
        val items = peopleToImport.toList()
        if (items.isEmpty()) return
        println("People: ${items.size}")
        val entities = wikidata.entities(items)
        wikidata.entities(entities.values.flatMap { it.items("P19") })
        prefetchSummaries(entities.values, listOf("en").filter { it in editions })
        val skipped = mutableSetOf<String>()
        val genders = mapOf("Q6581072" to Gender.FEMALE, "Q1052281" to Gender.FEMALE, "Q6581097" to Gender.MALE, "Q2449503" to Gender.MALE, "Q48270" to Gender.NON_BINARY)
        items.forEach { item ->
            val id = peopleByItem.getValue(item)
            val e = entities[item] ?: return@forEach note("person $item: not found on Wikidata").also { if (id !in existing.people) skipped += id }
            val old = existing.people[id]
            val p = Recorder(today).also { it.record(WIKIDATA, item) }
            val names = labels(e).ifEmpty { e.labels["mul"]?.let { mapOf("en" to it) }.orEmpty() }
            names.keys.forEach { p.wd("name.$it") }
            if (names.isEmpty()) return@forEach note("person $item: no name on Wikidata").also { if (id !in existing.people) skipped += id }
            // Other names: Wikidata's aliases in the languages we import, and birth names.
            val otherNames = (LABEL_LANGUAGES.flatMap { (code, tag) -> e.aliases[code].orEmpty().take(5).map { OtherName(tag, it.trim()) } } +
                e.values("P1477").filterIsInstance<WdValue.Text>().mapNotNull { t -> tag(t.language)?.let { lang -> plainText(t.text)?.let { OtherName(lang, it) } } })
                // Each spelling once (the same name is often an alias in many languages), and none that's already a name.
                .filter { it.name.isNotEmpty() && it.name !in names.values }.distinctBy { it.name }.take(10)
                .also { if (it.isNotEmpty()) p.wd("other_names") }
            val gender = e.items("P21").firstNotNullOfOrNull { genders[it] }?.also { p.wd("gender") }
            val birth = e.times("P569").firstNotNullOfOrNull { it.partial() }?.also { p.wd("birth_date") }
            val death = e.times("P570").firstNotNullOfOrNull { it.partial() }?.also { p.wd("death_date") }
            // Biographies only in English, to keep the number of requests down; other languages can follow.
            val biography = e.sitelinks["enwiki"]?.takeIf { "en" in editions }?.let { title -> wikipedia.summary("en", title)?.let { p.record("wikipedia:en", title); p.wp("en", "biography.en"); mapOf("en" to it) } }.orEmpty()
            val fresh = Person(
                id = id,
                name = names,
                otherNames = otherNames,
                gender = gender,
                birthDate = birth,
                deathDate = death?.takeIf { birth == null || it >= birth },
                birthPlace = e.items("P19").firstNotNullOfOrNull { wikidata.entity(it)?.label() }?.also { p.wd("birth_place") },
                biography = biography,
                images = images(e, p, PERSON_IMAGES),
                externalIds = externalIds(e, Kind.PERSON, mapOf("imdb" to "P345", "tmdb" to "P4985"), p),
            ).let { it.copy(sources = p.records, provenance = p.provenance) }.let { person ->
                // Wikidata sometimes has one person twice: the second keeps no outside ids, so the two can't be confused.
                val taken = person.externalIds.filter { (source, value) -> source != WIKIDATA && (personIdOwners[source to value] ?: id) != id }.keys
                taken.forEach { note("person $item: ${it} id ${person.externalIds[it]} already belongs to ${personIdOwners[it to person.externalIds.getValue(it)]}; left out (the same person twice on Wikidata?)") }
                person.copy(externalIds = person.externalIds - taken, provenance = person.provenance - taken.map { "external_ids.$it" }.toSet())
                    .also { kept -> kept.externalIds.filterKeys { it != WIKIDATA }.forEach { personIdOwners[it.toPair()] = id } }
            }
            val merged = merge(old?.let { encode(Person.serializer(), it) }, encode(Person.serializer(), fresh), isSeries = false, what = "person $item")
            save(pathFor(id), Person.serializer(), merged)
        }
        if (skipped.isNotEmpty()) dropCredits(skipped)
    }

    /** Takes credits to [people] (who couldn't be imported) out of the series and movies this run wrote. */
    private fun dropCredits(people: Set<String>) {
        fun strip(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { (key, value) ->
                if (key == "credits" && value is JsonArray) JsonArray(value.filterNot { (it as? JsonObject)?.get("person")?.jsonPrimitive?.content in people })
                else strip(value)
            })
            is JsonArray -> JsonArray(element.map(::strip))
            else -> element
        }
        written.filter { f -> ENTRY_FOLDERS.any { f.startsWith("$it/series/") || f.startsWith("$it/movies/") } }.forEach { file ->
            val path = root.resolve(file)
            if (!path.exists()) return@forEach // moved to the other folder since
            val relative = file.substringAfter('/')
            val json = strip(DataJson.parseToJsonElement(path.readText())).jsonObject
            if (relative.startsWith("series/")) save(relative, Series.serializer(), json) else save(relative, Movie.serializer(), json)
        }
        note("${people.size} credit(s) to people missing from Wikidata left out")
    }

    /**
     * Moves the people core entries credit into data/ when they're in full/ and this run didn't
     * write them (people a contributor credited): core is built from data/ alone. Call last.
     */
    fun placePeople() {
        if (dryRun) return
        coreCredited.forEach { id ->
            val inFull = root.resolve(Tier.FULL.folder).resolve(pathFor(id))
            if (!inFull.exists()) return@forEach
            val target = data.resolve(pathFor(id))
            target.parent.createDirectories()
            Files.move(inFull, target)
            written += "${Tier.FULL.folder}/${pathFor(id)}"
            written += "data/${pathFor(id)}"
        }
    }

    fun report() = ImportReport(written.distinct(), notes)

    private fun episode(e: WdEntity, id: String, language: String): Episode {
        val p = Recorder(today).also { it.record(WIKIDATA, e.id) }
        val title = buildMap {
            labels(e).filterValues { !isPlaceholderTitle(it) }.forEach { (lang, text) -> put(lang, text) }
            e.values("P1476").filterIsInstance<WdValue.Text>().firstOrNull { tag(it.language) == language }?.let { put(language, it.text) }
        }.let { titles ->
            // Labels in other languages that only repeat the original title add nothing: Jellyfin falls back to it.
            val original = titles[language]
            titles.filter { (lang, text) -> lang == language || original == null || text != original }
        }
        title.keys.forEach { p.wd("title.$it") }
        return Episode(
            id = id,
            title = title,
            overview = overviews(e, p),
            aired = e.times("P577").mapNotNull { it.day() }.minOrNull()?.also { p.wd("aired") },
            runtimeMinutes = runtime(e)?.also { p.wd("runtime_minutes") },
            externalIds = externalIds(e, Kind.EPISODE, mapOf("imdb" to "P345"), p),
            credits = credits(e, p, cast = false, guests = true, "P57" to Role.DIRECTOR, "P58" to Role.WRITER),
        ).let { it.copy(sources = p.records, provenance = p.provenance) }
    }

    /**
     * [episodes] without outside ids (IMDb…) that aren't unique: Wikidata sometimes gives both parts
     * of a two-part episode, or an episode and its crossover twin in another series, the same id.
     * Matching on such an id would pick the wrong episode, so it's left out with a note.
     */
    private fun uniqueEpisodeIds(episodes: List<Episode>, seriesId: String, item: String, name: String): List<Episode> {
        episodeIdOwners.entries.removeIf { it.value == seriesId }
        val counts = episodes.flatMap { ep -> ep.externalIds.filterKeys { it != WIKIDATA }.toList() }.groupingBy { it }.eachCount()
        val shared = counts.filter { (id, n) -> n > 1 || (episodeIdOwners[id] ?: seriesId) != seriesId }.keys
        shared.forEach { (source, value) ->
            val elsewhere = episodeIdOwners[source to value]?.let { " and in $it" } ?: ""
            note("$item ($name): $source id $value is on ${counts.getValue(source to value)} episode(s) here$elsewhere; left out")
        }
        return episodes.map { ep ->
            val drop = ep.externalIds.filter { it.toPair() in shared }.keys
            if (drop.isEmpty()) ep
            else ep.copy(externalIds = ep.externalIds - drop, provenance = ep.provenance - drop.map { "external_ids.$it" }.toSet())
        }.onEach { ep -> ep.externalIds.filterKeys { it != WIKIDATA }.forEach { episodeIdOwners[it.toPair()] = seriesId } }
    }

    /**
     * The episodes of each season, in order. Episodes name their season (or a part of one) with a
     * number in it; a season's own number is its ordinal in the series. Wikidata sometimes has
     * several groupings at once (Money Heist has parts and seasons), so each grouping is checked on
     * its own: only one whose episodes are numbered 1, 2, 3... with no gaps or repeats is used, the
     * largest first, and never two with the same number or sharing an episode.
     */
    private fun seasons(series: String, name: String, episodes: Collection<WdEntity>): Map<Int, List<String>> {
        val byContainer = hashMapOf<String, MutableList<Pair<Int, String>>>()
        episodes.forEach { ep ->
            ep.statements("P4908").forEach { st ->
                val container = (st.value as? WdValue.Item)?.id ?: return@forEach
                val number = (st.qualifier("P1545") as? WdValue.Str)?.value?.toIntOrNull() ?: return@forEach
                byContainer.getOrPut(container) { mutableListOf() } += number to ep.id
            }
        }
        val complete = byContainer.mapNotNull<String, MutableList<Pair<Int, String>>, Triple<Int, String, List<String>>> { (container, list) ->
            val c = wikidata.entity(container)
            val label = c?.label() ?: container
            val number = c?.statements("P179")?.firstOrNull { (it.value as? WdValue.Item)?.id == series }
                ?.qualifier("P1545")?.let { (it as? WdValue.Str)?.value?.toIntOrNull() }
            val numbers = list.map { it.first }.sorted()
            when {
                number == null -> { note("$series ($name): \"$label\" ($container) has no season number on Wikidata, its ${list.size} episode(s) left out"); null }
                numbers != (1..numbers.size).toList() -> { note("$series ($name): \"$label\" ($container) is incomplete or numbered twice on Wikidata (episodes ${numbers.joinToString()}), left out"); null }
                else -> Triple(number, container, list.sortedBy { it.first }.map { it.second })
            }
        }
        val seasons = sortedMapOf<Int, List<String>>()
        val used = hashSetOf<String>()
        complete.sortedByDescending { it.third.size }.forEach { (number, container, list) ->
            if (number in seasons || list.any { it in used }) {
                note("$series ($name): \"${wikidata.entity(container)?.label() ?: container}\" overlaps a larger grouping of the same episodes, not used")
            } else {
                seasons[number] = list
                used += list
            }
        }
        return seasons
    }

    /**
     * An episode list read from English Wikipedia: its article (or, for series with an article per
     * season, each season's article in [seasonPages]), and its checked seasons.
     */
    private class EpisodeList(
        val page: String,
        val seasons: Map<Int, List<WpEpisode>>,
        val seasonPages: Map<Int, String> = emptyMap(),
        /** Specials (season 0), each with the article it came from, in page order. */
        val specials: List<Pair<WpEpisode, String>> = emptyList(),
    ) {
        /** The list without what aired after [end] (see [seriesEnds]). */
        fun until(end: String?): EpisodeList? =
            if (end == null) this
            else EpisodeList(page, seasonsUntil(end, seasons) { it.aired }, seasonPages, specials.filter { (row, _) -> row.aired.let { it == null || it <= end } }).takeIf { it.seasons.isNotEmpty() }

        /** Set when a season's numbering, or the specials, came from the list rather than Wikidata. */
        var usedForNumbering = false

        /** Set when the specials were used. */
        var usedSpecials = false

        /** Other articles the specials came from (webisode series' own articles). */
        val extraPages = mutableSetOf<String>()

        fun pageFor(season: Int) = seasonPages[season] ?: page

        /** Every article the seasons (and the specials, when used) came from. */
        val pages get() = seasonPages.values.toSet().ifEmpty { setOf(page) } +
            (if (usedSpecials) specials.map { it.second }.toSet() + extraPages else emptySet())
    }

    /** Episode lists found to be another series' of the same name. */
    private val othersLists = hashSetOf<String>()

    /** One place in a season: the Wikidata episode there, Wikipedia's row for it, or both. */
    private class Slot(val item: String?, val row: WpEpisode?)

    /**
     * The series' episode list on English Wikipedia: the article Wikidata names as its list of
     * episodes, else "List of <title> episodes", else the series' own article; with the seasons
     * other articles hold pulled in.
     */
    private fun episodeList(e: WdEntity, name: String, item: String): EpisodeList? {
        val article = e.sitelinks["enwiki"]
        val guessed = article?.let { "List of ${it.replace(Regex(" \\((.* )?TV series\\)$"), "")} episodes" }
        val started = (e.times("P580") + e.times("P577")).mapNotNull { it.day() }.minOrNull()
        val ended = e.times("P582").mapNotNull { it.day() }.maxOrNull()
        val candidates = buildList {
            e.items("P1811").firstNotNullOfOrNull { wikidata.entity(it)?.sitelinks?.get("enwiki") }?.let { add(it) }
            guessed?.let { add(it) }
            article?.let { add(it) }
        }.distinct()
        for (page in candidates) {
            val text = wikipedia.wikitext("en", page) ?: continue
            val seasons = parseEpisodeList(text).toMutableList()
            transcludedPages(text).take(30).forEach { (heading, other) ->
                val sub = wikipedia.wikitext("en", other) ?: return@forEach
                parseEpisodeList(sub).forEach { season ->
                    val number = season.number ?: seasonNumber(heading) ?: seasonNumber(other)
                    seasons += season.copy(heading = if (season.number != null) season.heading else "$other ($heading)", number = number)
                }
            }
            if (seasons.none { it.episodes.isNotEmpty() }) continue
            val problems = mutableListOf<String>()
            val specials = mutableListOf<WpEpisode>()
            val checked = checkedSeasons(seasons, problems, specials)
            problems.forEach { note("$item ($name): Wikipedia's \"$page\": $it") }
            // "List of X episodes" may be about another series called X: the 1978 Hulk, not the 1996 one.
            if (article != null && page != article && page == guessed && isAnotherSeries(started, ended, checked.values.flatten().map { it.aired })) {
                note("$item ($name): Wikipedia's \"$page\" is about another series of the same name, not used")
                othersLists += page
                continue
            }
            if (checked.isNotEmpty()) return EpisodeList(page, checked, specials = specials.map { it to page })
        }
        return seasonArticles(name, item)
    }

    /**
     * For series whose episodes are in one article per season rather than a list (Survivor: "Survivor:
     * Borneo", "Survivor: The Australian Outback"…): the seasons Wikidata has for the series, numbered
     * as Wikidata numbers them, each read from its English Wikipedia article.
     */
    private fun seasonArticles(name: String, item: String): EpisodeList? {
        val seasonItems = wikidata.query("SELECT ?item WHERE { ?item wdt:P179 wd:$item; wdt:P31/wdt:P279* wd:Q3464665 }")
        if (seasonItems.isEmpty()) return null
        val found = mutableListOf<WpSeason>()
        val pages = sortedMapOf<Int, String>()
        val specials = mutableListOf<Pair<Int, Pair<WpEpisode, String>>>()
        wikidata.entities(seasonItems).values.forEach { season ->
            val number = season.statements("P179").firstOrNull { (it.value as? WdValue.Item)?.id == item }
                ?.qualifier("P1545")?.let { (it as? WdValue.Str)?.value?.toIntOrNull() } ?: return@forEach
            val page = season.sitelinks["enwiki"] ?: return@forEach
            val text = wikipedia.wikitext("en", page) ?: return@forEach
            // A season article's tables: its episodes, and sometimes specials or a reunion apart.
            val tables = parseEpisodeList(text)
            val rows = tables.filter { seasonNumber(it.heading) != 0 }.flatMap { it.episodes }
            if (rows.isEmpty() || number in pages) return@forEach
            tables.filter { seasonNumber(it.heading) == 0 }.flatMap { it.episodes }.forEach { specials += number to (it to page) }
            found += WpSeason(page, number, rows)
            pages[number] = page
        }
        if (found.isEmpty()) return null
        val problems = mutableListOf<String>()
        val checked = checkedSeasons(found.sortedBy { it.number }, problems)
        problems.forEach { note("$item ($name): Wikipedia's season articles: $it") }
        if (checked.isEmpty()) return null
        note("$item ($name): ${checked.size} season(s) read from their own Wikipedia articles")
        val seasonSpecials = specials.filter { it.first in checked }.sortedBy { it.first }.map { it.second }.distinctBy { (row, _) -> specialKey(row) }
        return EpisodeList(pages.getValue(checked.keys.first()), checked, pages.filterKeys { it in checked }, seasonSpecials)
    }

    /**
     * Puts Wikidata's seasons and Wikipedia's side by side. Where both have a season they must agree
     * on how many episodes it has; their air dates are compared, and differences noted. Where only
     * Wikipedia has a complete season, its numbering is used, matched to Wikidata's episodes by air
     * date or title where it can be.
     */
    private fun reconcile(item: String, name: String, wikidataSeasons: Map<Int, List<String>>, episodes: Map<String, WdEntity>, listSeasons: Map<Int, List<WpEpisode>>, numberedFromList: () -> Unit): Map<Int, List<Slot>> {
        val result = sortedMapOf<Int, List<Slot>>()
        val placed = wikidataSeasons.values.flatten().toMutableSet()
        (wikidataSeasons.keys + listSeasons.keys).sorted().forEach { number ->
            val wd = wikidataSeasons[number]
            val wp = listSeasons[number]
            result[number] = when {
                wd != null && wp != null && wd.size == wp.size -> {
                    val differ = wd.zip(wp).mapIndexedNotNull { i, (epItem, row) ->
                        val date = episodes[epItem]?.times("P577")?.mapNotNull { it.day() }?.minOrNull()
                        if (date != null && row.aired != null && date != row.aired) "E${i + 1} ($date / ${row.aired})" else null
                    }
                    if (differ.isNotEmpty()) note("$item ($name): season $number: Wikidata and Wikipedia give different air dates for ${differ.joinToString()}; Wikidata's kept, please check")
                    wd.zip(wp).map { (epItem, row) -> Slot(epItem, row) }
                }
                wd != null && wp != null -> {
                    // Wikidata's numbering is kept; Wikipedia's rows still fill in the episodes they
                    // clearly are (the same air date, or the same title).
                    val rows = wp.toMutableList()
                    val slots = wd.map { epItem ->
                        val ep = episodes[epItem]
                        val date = ep?.times("P577")?.mapNotNull { it.day() }?.minOrNull()
                        val titles = ep?.labels?.values.orEmpty().map { normalize(it) }.toSet()
                        fun named(row: WpEpisode) = listOfNotNull(row.title, row.altTitle, row.nativeTitle).any { normalize(it) in titles }
                        val row = rows.filter { date != null && it.aired == date }.let { same -> same.singleOrNull() ?: same.singleOrNull(::named) }
                            ?: rows.filter(::named).singleOrNull()
                        row?.let { rows.remove(it) }
                        Slot(epItem, row)
                    }
                    note("$item ($name): season $number has ${wd.size} episodes on Wikidata but ${wp.size} on Wikipedia; Wikidata's kept (${slots.count { it.row != null }} matched to Wikipedia's rows), please check")
                    slots
                }
                wd != null -> wd.map { Slot(it, null) }
                else -> {
                    numberedFromList()
                    wp!!.map { row -> Slot(matchRow(row, episodes, placed), row) }.also { note("$item ($name): season $number numbered from Wikipedia's episode list (incomplete on Wikidata)") }
                }
            }
        }
        return result
    }

    /**
     * The Wikidata episode a Wikipedia row is, among those not [placed] yet: the only one aired the
     * same day with the same title (or no title). Marks it placed.
     */
    private fun matchRow(row: WpEpisode, episodes: Map<String, WdEntity>, placed: MutableSet<String>): String? {
        val match = episodes.values.filter { it.id !in placed }.singleOrNull { c ->
            val date = c.times("P577").mapNotNull { it.day() }.minOrNull()
            val titles = c.labels.values.map { normalize(it) } + c.values("P1476").filterIsInstance<WdValue.Text>().map { normalize(it.text) }
            (row.aired != null && date == row.aired) &&
                (listOfNotNull(row.title, row.altTitle, row.nativeTitle).any { normalize(it) in titles } || titles.isEmpty())
        }
        match?.let { placed += it.id }
        return match?.id
    }

    /**
     * The installments a webisode series' own article lists, each titled so it stands alone ("The
     * Resistance: Webisode 3"), with that article; empty for any other special, or when the article
     * lists fewer than two.
     */
    private fun installments(row: WpEpisode, item: String, name: String): List<Pair<WpEpisode, String>> {
        if (row.kind != SpecialKind.WEBISODE || row.link == null) return emptyList()
        val text = wikipedia.wikitext("en", row.link) ?: return emptyList()
        val found = parseInstallments(text)
        if (found.size < 2) return emptyList()
        note("$item ($name): ${found.size} installments of \"${row.title}\" read from Wikipedia's \"${row.link}\"")
        return found.mapIndexed { i, part ->
            val title = part.title?.takeUnless { GENERIC_PART.matches(it) } ?: "${row.title}: ${part.title ?: "Part ${i + 1}"}"
            part.copy(title = title) to row.link
        }
    }

    /** [e], with a record of [source] ([page] for Wikipedia) in its sources if it has none. */
    private fun citing(e: Episode, source: String, page: String): Episode =
        if (e.sources.any { it.source == source }) e
        else e.copy(sources = (e.sources + EntrySource(source, if (source == WIKIDATA) e.externalIds[WIKIDATA] ?: page else page, today)).sortedWith(compareBy({ it.source }, { it.id })))

    /** Wikidata's films and specials that are part of the series (episodes are fetched apart). */
    private fun specialEntities(item: String): Map<String, WdEntity> {
        val ids = wikidata.query("SELECT DISTINCT ?item WHERE { ?item wdt:P179 wd:$item; wdt:P31 ?class . VALUES ?class { ${(FILM_CLASSES + SPECIAL_CLASSES).joinToString(" ") { "wd:$it" }} } }")
        return wikidata.entities(ids)
    }

    /**
     * The Wikidata item a special is, among those not [placed] yet: aired the same day, with the
     * same title or one ending in it ("Battlestar Galactica: Razor" for "Razor"). Marks it placed.
     */
    private fun matchSpecial(row: WpEpisode, items: Map<String, WdEntity>, placed: MutableSet<String>): String? {
        val wanted = listOfNotNull(row.title, row.altTitle, row.nativeTitle).map { normalize(it) }.filter { it.isNotEmpty() }
        val match = items.values.filter { it.id !in placed }.singleOrNull { c ->
            val date = c.times("P577").mapNotNull { it.day() }.minOrNull()
            val titles = c.labels.values.map { normalize(it) } + c.values("P1476").filterIsInstance<WdValue.Text>().map { normalize(it.text) }
            row.aired != null && date == row.aired && (titles.isEmpty() || wanted.any { w -> titles.any { it == w || it.endsWith(w) } })
        }
        match?.let { placed += it.id }
        return match?.id
    }

    private fun normalize(text: String) = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /**
     * Adds what Wikipedia's episode list has to an episode: its summary (preferred to an article's
     * lead, being about the plot), and titles and the air date where Wikidata has none.
     */
    private fun withWikipedia(episode: Episode, row: WpEpisode?, page: String?, language: String): Episode {
        if (row == null || page == null) return episode
        val source = "wikipedia:en"
        val provenance = episode.provenance.toMutableMap()
        val titles = episode.title.toMutableMap()
        val rowTitles = buildMap {
            when {
                row.nativeTitle != null -> {
                    row.title?.let { put("en", it) }
                    put(row.nativeLanguage?.let { tag(it) }?.let(::withoutRegion) ?: language, row.nativeTitle)
                }
                language != "en" && row.altTitle != null -> {
                    row.title?.let { put(language, it) }
                    put("en", row.altTitle)
                }
                else -> row.title?.let { put("en", it) }
            }
        }.filterValues { !isPlaceholderTitle(it) }
        rowTitles.forEach { (lang, text) ->
            if (lang !in titles) {
                titles[lang] = text
                provenance["title.$lang"] = Provenance(source)
            }
        }
        val overview = episode.overview.toMutableMap()
        row.summary?.let {
            overview["en"] = it
            provenance["overview.en"] = Provenance(source)
        }
        val aired = episode.aired ?: row.aired?.also { provenance["aired"] = Provenance(source) }
        // Records: the list's, if anything came from it. An episode article's record goes when the
        // list's summary replaces the one taken from that article.
        val usedList = provenance.any { (key, value) -> value.source == source && episode.provenance[key] != value } || row.summary != null
        val records = (episode.sources.filterNot { row.summary != null && it.source == source } +
            listOfNotNull(EntrySource(source, page, today).takeIf { usedList }))
            .distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id }))
        return episode.copy(title = titles, overview = overview, aired = aired, sources = records, provenance = provenance)
    }

    /** Fetches the Wikipedia summaries [entities] link to, in batches. */
    private fun prefetchSummaries(entities: Collection<WdEntity>, editions: Collection<String> = this.editions) {
        editions.forEach { edition -> wikipedia.prefetch(edition, entities.mapNotNull { it.sitelinks["${edition}wiki"] }) }
    }

    // --- Values ---

    private fun labels(e: WdEntity): Map<String, String> =
        LABEL_LANGUAGES.mapNotNull { (code, tag) -> e.labels[code]?.trim()?.takeIf { it.isNotEmpty() }?.let { tag to it } }.toMap()

    /** Titles per language, sure to include [language]: from labels, the "title" statement, or the multilingual label. */
    private fun titles(e: WdEntity, language: String, p: Recorder, field: String): Map<String, String>? {
        val titles = labels(e).toMutableMap()
        if (language !in titles) {
            e.values("P1476").filterIsInstance<WdValue.Text>().firstOrNull { tag(it.language) == language }?.let { titles[language] = it.text }
        }
        if (language !in titles) e.labels["mul"]?.let { titles[language] = it }
        if (language !in titles) return null
        titles.keys.forEach { p.wd("$field.$it") }
        return titles
    }

    /** The official website, the English one first where there are several. */
    private fun homepage(e: WdEntity, p: Recorder): String? =
        e.statements("P856").sortedBy { st -> if ((st.qualifier("P407") as? WdValue.Item)?.id == "Q1860") 0 else 1 }
            .mapNotNull { (it.value as? WdValue.Str)?.value?.trim() }
            .firstOrNull { it.length <= MAX_URL && HOMEPAGE.matches(it) && unsafeText(it, linksAllowed = true) == null }
            ?.also { p.wd("homepage") }

    /**
     * What TVmaze adds (TvMaze.kt): the episodes of a series that neither Wikipedia nor an earlier
     * import gave any, the seasons and episodes an incomplete list lacks, TVmaze's numbering for the
     * series listed for it, and summaries for episodes Wikipedia has none for.
     */
    private fun withTvMaze(fresh: Series, old: Series?): Series {
        val show = fresh.externalIds[TVMAZE] ?: return fresh
        val record = EntrySource(TVMAZE, show, today.toString())
        if (fresh.episodes.isEmpty()) {
            return if (old?.episodes.isNullOrEmpty()) tvMaze.episodes(show)?.let { episodesFromTvMaze(fresh, it, record) } ?: fresh else fresh
        }
        val listed = tvMaze.episodes(show)
        val item = fresh.externalIds[WIKIDATA]
        val whole = withTvMazeSeasons(fresh, old, listed, record, item in byTvMaze) { note("$item: $it") }
            .let { if (item in tvMazeSpecials) withTvMazeSpecials(it, old, listed, record) else it }
        return if (listed == null) whole else summariesFromTvMaze(whole, listed, record).first
    }

    /** Pictures Wikidata names, with their license and author from Commons. */
    private fun images(e: WdEntity, p: Recorder, kinds: Map<String, ImageKind>): List<Image> =
        imagesOf(e, commons, kinds).also { found ->
            found.forEach { p.record(COMMONS, "File:${it.file}") }
            if (found.isNotEmpty()) p.from(COMMONS, "images")
        }

    /** YouTube videos Wikidata marks as trailers (P3831 "object has role" = trailer), never other videos, which can be the whole film. */
    private fun trailers(e: WdEntity, p: Recorder): List<Trailer> =
        e.statements("P1651").filter { (it.qualifier("P3831") as? WdValue.Item)?.id == "Q622550" }
            .mapNotNull { (it.value as? WdValue.Str)?.value?.trim() }.filter { YOUTUBE_ID.matches(it) }.distinct().take(5)
            .map { Trailer(VideoSite.YOUTUBE, it) }.also { if (it.isNotEmpty()) p.wd("trailers") }

    private fun aliases(e: WdEntity, titles: Map<String, String>): List<Alias> =
        LABEL_LANGUAGES.flatMap { (code, tag) -> e.aliases[code].orEmpty().take(3).map { Alias(tag, it.trim()) } }
            .filter { it.title.isNotEmpty() && titles[it.lang] != it.title }.distinct()

    /** Wikipedia's article leads, as overviews. */
    private fun overviews(e: WdEntity, p: Recorder): Map<String, String> = buildMap {
        WIKIPEDIA_EDITIONS.filterKeys { it in editions }.forEach { (edition, tag) ->
            val title = e.sitelinks["${edition}wiki"] ?: return@forEach
            if (tag in this) return@forEach
            wikipedia.summary(edition, title)?.let {
                put(tag, it)
                p.record("wikipedia:$edition", title)
                p.wp(edition, "overview.$tag")
            }
        }
    }

    /** Wikipedia's premise sections (the story's setup, no cast or production), as premises. */
    private fun premises(e: WdEntity, p: Recorder, series: Boolean): Map<String, String> = buildMap {
        WIKIPEDIA_EDITIONS.filterKeys { it in editions && it in PREMISE_HEADINGS }.forEach { (edition, tag) ->
            val title = e.sitelinks["${edition}wiki"] ?: return@forEach
            if (tag in this) return@forEach
            wikipedia.premise(edition, title, series)?.let {
                put(tag, it)
                p.record("wikipedia:$edition", title)
                p.wp(edition, "premise.$tag")
            }
        }
    }

    /**
     * The original language, without a region: Wikidata may say American English (`en-US`), but
     * titles are labelled by language (`en`). A script is kept (`zh-Hant`).
     */
    private fun originalLanguage(e: WdEntity): String? =
        (e.items("P364").firstNotNullOfOrNull { languageTag(it) }
            ?: e.values("P1476").filterIsInstance<WdValue.Text>().firstNotNullOfOrNull { tag(it.language) })
            ?.let(::withoutRegion)

    private fun languageTag(item: String): String? {
        val language = wikidata.entity(item) ?: return null
        return (language.strings("P218") + language.strings("P305")).firstNotNullOfOrNull { tag(it) }
    }

    /** A Wikidata language code as our language tag, if it is one. */
    private fun tag(code: String): String? {
        LABEL_LANGUAGES[code]?.let { return it }
        val parts = code.split('-')
        val tag = buildList {
            add(parts[0].lowercase())
            parts.drop(1).forEach { add(if (it.length == 4) it.lowercase().replaceFirstChar(Char::uppercase) else it.uppercase()) }
        }.joinToString("-")
        return tag.takeIf { LANGUAGE_TAG.matches(it) }
    }

    private fun countries(e: WdEntity): List<String> =
        e.items("P495").mapNotNull { wikidata.entity(it)?.strings("P297")?.firstOrNull() }.filter { Regex("^[A-Z]{2}$").matches(it) }.distinct()

    private fun genres(e: WdEntity, what: String): List<String> {
        val found = linkedSetOf<String>()
        e.items("P136").forEach { g ->
            val label = wikidata.entity(g)?.labels?.get("en")?.lowercase() ?: return@forEach
            val matched = GENRE_WORDS.filter { (word, _) -> Regex("(^|[^a-z'])${Regex.escape(word)}($|[^a-z])").containsMatchIn(label) }.map { it.second }
            if (matched.isEmpty() && label !in GENRE_TAGS) note("$what: genre \"$label\" ($g) has no match in data/genres.json")
            matched.filter { it in genreIds }.forEach { found += it }
        }
        return found.toList()
    }

    /** Style tags from Wikidata's genres ("film noir", "silent film"), credited to Wikidata. */
    private fun genreTags(e: WdEntity): List<TagRef> =
        e.items("P136").mapNotNull { wikidata.entity(it)?.labels?.get("en")?.lowercase()?.let(GENRE_TAGS::get) }
            .filter { it in tagIds }.distinct().map { TagRef(it, source = WIKIDATA) }

    private fun runtime(e: WdEntity): Int? =
        e.values("P2047").filterIsInstance<WdValue.Quantity>().firstOrNull { it.unit == MINUTE }
            ?.amount?.toDoubleOrNull()?.toInt()?.takeIf { it in 1..1000 }

    /** [e]'s ids on other sites, keeping only values the validator accepts for a [kind] (Wikidata sometimes puts a title's IMDb id on a person). */
    private fun externalIds(e: WdEntity, kind: Kind, properties: Map<String, String>, p: Recorder): Map<String, String> {
        val formats = EXTERNAL_IDS.getValue(kind)
        return buildMap {
            put(WIKIDATA, e.id)
            properties.forEach { (source, property) ->
                e.strings(property).firstOrNull { formats[source]?.matches(it) == true }?.let { put(source, it) }
            }
        }.filter { (source, value) -> formats[source]?.matches(value) == true }.onEach { p.wd("external_ids.${it.key}") }
    }

    /** Credits: the cast (in billing order where Wikidata has it) and each crew role, as people to import. */
    private fun credits(e: WdEntity, p: Recorder, cast: Boolean, guests: Boolean, vararg crew: Pair<String, Role>): List<Credit> {
        val credits = mutableListOf<Credit>()
        if (cast || guests) {
            val role = if (guests) Role.GUEST_STAR else Role.ACTOR
            e.statements("P161").withIndex()
                .sortedBy { (i, st) -> (st.qualifier("P1545") as? WdValue.Str)?.value?.toIntOrNull() ?: (10_000 + i) }
                .take(if (guests) MAX_GUESTS else MAX_CAST)
                .forEach { (_, st) ->
                    val person = (st.value as? WdValue.Item)?.id ?: return@forEach
                    val character = (st.qualifier("P4633") as? WdValue.Str)?.value
                        ?: (st.qualifier("P453") as? WdValue.Item)?.let { wikidata.entity(it.id)?.label() }
                    credits += Credit(personId(person), role, character?.trim()?.takeIf { it.isNotEmpty() })
                }
        }
        crew.forEach { (property, role) ->
            e.items(property).take(MAX_CREW_PER_ROLE).forEach { credits += Credit(personId(it), role) }
        }
        return credits.distinctBy { it.person to it.role }.also { if (it.isNotEmpty()) p.wd("credits") }
    }

    private fun personId(item: String): String {
        peopleToImport += item
        return peopleByItem.getOrPut(item) { newId(Kind.PERSON) }
    }

    /** Fetches the items [entities] refer to through [properties], in batches, before they're needed one by one. */
    private fun prefetchReferences(entities: Collection<WdEntity>, properties: List<String>) {
        val refs = entities.flatMap { e -> properties.flatMap { e.items(it) } + e.statements("P161").mapNotNull { (it.qualifier("P453") as? WdValue.Item)?.id } }
        val fetched = wikidata.entities(refs)
        // Countries and languages of what was found (for codes), e.g. a network's country isn't needed, only these.
        wikidata.entities(fetched.values.flatMap { it.items("P297") })
    }

    // --- Merging and saving ---

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonObject = DataJson.encodeToJsonElement(serializer, value).jsonObject

    private val merger = ImportMerger(::note) { source ->
        source == WIKIDATA || source == COMMONS || (source.startsWith("wikipedia:") && source.substringAfter(':') in editions)
    }

    private fun merge(old: JsonObject?, fresh: JsonObject, isSeries: Boolean, what: String) = merger.merge(old, fresh, isSeries, what)

    /**
     * Writes an entry where it belongs: a person in data/ when a core entry credits them, else where
     * they are, else in full/; a series or movie where it is, else in [tier]'s folder.
     */
    private fun <T> save(relative: String, serializer: KSerializer<T>, json: JsonObject) {
        val isPerson = relative.startsWith("people/")
        val current = ENTRY_FOLDERS.firstOrNull { root.resolve(it).resolve(relative).exists() }
        val id = relative.substringAfterLast('/').removeSuffix(".json")
        val folder = when {
            isPerson && id in coreCredited -> Tier.CORE.folder
            current != null -> current
            isPerson -> Tier.FULL.folder
            else -> tier.folder
        }
        val path = root.resolve(folder).resolve(relative)
        val text = canonical(serializer, DataJson.decodeFromJsonElement(serializer, json))
        if (!isPerson && folder == Tier.CORE.folder) coreCredited += personIds(json)
        if (current == folder && path.readText() == text) return
        if (current != null && current != folder) {
            root.resolve(current).resolve(relative).deleteIfExists()
            written += "$current/$relative"
        }
        path.parent.createDirectories()
        path.writeText(text)
        written += "$folder/$relative"
    }

    /** Every person [json] names (credits, ordering makers), anywhere in it. */
    private fun personIds(json: JsonElement): Set<String> = when (json) {
        is JsonObject -> json.flatMap { (key, value) ->
            if (key == "person" && value is JsonPrimitive && value.isString) listOf(value.content) else personIds(value)
        }.toSet()
        is JsonArray -> json.flatMap(::personIds).toSet()
        else -> emptySet()
    }

    private fun note(message: String) {
        notes += message
        println("  note: $message")
    }
}

/** Collects an entry's provenance and its records in the sources. */
internal class Recorder(private val today: String) {
    val provenance = sortedMapOf<String, Provenance>()
    private val recorded = mutableListOf<EntrySource>()

    /** In a stable order (by source, then id), so files don't change when nothing else did. */
    val records: List<EntrySource> get() = recorded.sortedWith(compareBy({ it.source }, { it.id }))

    fun record(source: String, id: String) {
        if (recorded.none { it.source == source && it.id == id }) recorded += EntrySource(source, id, today)
    }

    fun wd(key: String) {
        provenance[key] = Provenance(WIKIDATA)
    }

    fun from(source: String, key: String) {
        provenance[key] = Provenance(source)
    }

    fun wp(edition: String, key: String) {
        provenance[key] = Provenance("wikipedia:$edition")
    }
}

/** Combines an entry in the repository with what an import just read; see [merge]. */
/**
 * Claims [id]'s outside ids (all but Wikidata's) in [owners], the entry each belongs to: those no other
 * entry has are recorded as [id]'s; returns the others, each with the entry that has it, for [id] to go
 * without. The first entry to have an id keeps it, so the database never has one id twice.
 */
internal fun claimIds(owners: MutableMap<Pair<String, String>, String>, id: String, ids: Map<String, String>): Map<String, String> {
    val taken = ids.filter { (source, value) -> source != WIKIDATA && (owners[source to value] ?: id) != id }
        .mapValues { (source, value) -> owners.getValue(source to value) }
    ids.filter { (source, _) -> source != WIKIDATA && source !in taken }.forEach { owners[it.toPair()] = id }
    return taken
}

internal class ImportMerger(
    private val note: (String) -> Unit,
    /** Whether this import read [source]: values from sources it didn't read (Wikipedia editions left out) are kept. */
    private val consulted: (source: String) -> Boolean = { true },
) {
    /**
     * Combines what's in the repository ([old]) with what was just read ([fresh]). A value is taken
     * from [fresh] where the entry has none, or where the one it has came from the same source; a
     * value a contributor added (no provenance) or another source gave is kept. Values the source no
     * longer has are removed if they came from it. A record's `retrieved` date moves only when a
     * value from it changed.
     */
    fun merge(old: JsonObject?, fresh: JsonObject, isSeries: Boolean, what: String): JsonObject {
        if (old == null) return fresh
        val result = mergeValues(old, fresh, what).toMutableMap()
        if (!isSeries) return JsonObject(result)

        val oldEpisodes = old["episodes"].orEmptyArray().map { it.jsonObject }
        val freshEpisodes = fresh["episodes"].orEmptyArray().map { it.jsonObject }
        val freshById = freshEpisodes.associateBy { it.id() }
        val oldIds = oldEpisodes.map { it.id() }.toSet()
        val episodes = oldEpisodes.map { e -> freshById[e.id()]?.let { mergeValues(e, it, "$what episode ${e.id()}") } ?: e } +
            freshEpisodes.filter { it.id() !in oldIds }
        result["episodes"] = kotlinx.serialization.json.JsonArray(episodes)

        // If the aired order was kept from a contributor, new episodes have no place in it: leave them out.
        val placedIds = result["orderings"].orEmptyObject().values.flatMap { o ->
            o.jsonObject["seasons"].orEmptyArray().flatMap { s -> s.jsonObject["episodes"].orEmptyArray().mapNotNull { it.string() } }
        }.toSet()
        val dropped = episodes.filter { it.id() !in oldIds && it.id() !in placedIds }
        if (dropped.isNotEmpty()) {
            note("$what: the aired order was edited by a contributor, so ${dropped.size} new episode(s) from Wikidata were left out")
        }
        // Episodes that only imports gave values to and that no ordering places any more (a special
        // Wikipedia no longer lists) go; anything a contributor added to stays.
        val gone = episodes.filter { e ->
            e.id() in oldIds && e.id() !in placedIds && e.id() !in freshById &&
                e["provenance"].orEmptyObject().let { p -> p.isNotEmpty() && p.values.all { v -> v.jsonObject["source"]?.string().let { isImportSource(it) || it == TVMAZE } } } &&
                provenanceKeys(e).all { it in e["provenance"].orEmptyObject() }
        }
        if (gone.isNotEmpty()) note("$what: ${gone.size} episode(s) no longer in the sources were removed")
        if (dropped.isNotEmpty() || gone.isNotEmpty()) {
            result["episodes"] = kotlinx.serialization.json.JsonArray(episodes.filter { it !in dropped && it !in gone })
        }
        return JsonObject(result)
    }

    private fun mergeValues(old: JsonObject, fresh: JsonObject, what: String): JsonObject {
        val result = old.toMutableMap()
        val oldProvenance = old["provenance"].orEmptyObject()
        val freshProvenance = fresh["provenance"].orEmptyObject()
        val provenance = oldProvenance.toMutableMap()
        val importedSources = fresh["sources"].orEmptyArray().mapNotNull { it.jsonObject["source"]?.string() }.toSet()
        // AI-written text cites the source it was condensed from, but no import wrote it: an import
        // never removes it, and replaces it only with that source's own text.
        fun aiWritten(key: String) = oldProvenance[key]?.jsonObject?.get("ai_generated")?.string() == "true"
        fun ours(key: String) = !aiWritten(key) && oldProvenance[key]?.jsonObject?.get("source")?.string()?.let { s ->
            sourceMatches(s, WIKIDATA) || sourceMatches(s, "wikipedia")
        } == true
        val changedSources = hashSetOf<String>()

        val oldKeys = provenanceKeys(old)
        val freshKeys = provenanceKeys(fresh)
        val oldSource = { key: String -> oldProvenance[key]?.jsonObject?.get("source")?.string() }
        oldKeys.filter { ours(it) && it !in freshKeys && oldSource(it)?.let(consulted) == true }.forEach { key ->
            oldProvenance[key]?.jsonObject?.get("source")?.string()?.let { changedSources += it }
            remove(result, key)
            provenance.remove(key)
        }
        freshKeys.forEach { key ->
            val source = freshProvenance[key]?.jsonObject?.get("source")?.string() ?: return@forEach
            when {
                key !in oldKeys || ours(key) || aiWritten(key) -> {
                    if (get(old, key) != get(fresh, key) || oldProvenance[key] != freshProvenance[key]) changedSources += source
                    set(result, key, get(fresh, key)!!)
                    provenance[key] = freshProvenance.getValue(key)
                }
                get(old, key) != get(fresh, key) -> note("$what: kept the existing $key (added by a contributor or another source); Wikidata/Wikipedia differ")
            }
        }
        // Tags carry their source: the ones imports make (see GENRE_TAGS) are replaced; all others stay.
        val imported = GENRE_TAGS.values.toSet()
        fun importMade(t: kotlinx.serialization.json.JsonElement) = t.jsonObject["tag"]?.string() in imported &&
            t.jsonObject["source"]?.string() == WIKIDATA && t.jsonObject["ai_generated"]?.string() != "true"
        val tags = old["tags"].orEmptyArray().filterNot(::importMade) + fresh["tags"].orEmptyArray().filter(::importMade)
        result.setOrRemove("tags", tags.takeIf { it.isNotEmpty() }?.let { kotlinx.serialization.json.JsonArray(it) })
        result.setOrRemove("provenance", provenance.takeIf { it.isNotEmpty() }?.let { JsonObject(it.toSortedMap()) })

        // Records: other sources' stay; this import's are replaced, keeping the old date if nothing from them changed.
        val oldRecords = old["sources"].orEmptyArray().map { it.jsonObject }
        val used = provenance.values.mapNotNull { it.jsonObject["source"]?.string() }.toSet() +
            result["tags"].orEmptyArray().mapNotNull { it.jsonObject["source"]?.string() }
        val records = oldRecords.filter { r -> r["source"]?.string() !in importedSources && (r["source"]?.string() in used || !isImportSource(r["source"]?.string())) } +
            fresh["sources"].orEmptyArray().map { it.jsonObject }.map { r ->
                val previous = oldRecords.firstOrNull { it["source"] == r["source"] && it["id"] == r["id"] }
                if (previous != null && r["source"]?.string() !in changedSources) previous else r
            }.filter { it["source"]?.string() in used || it["source"]?.string() == WIKIDATA }
        val sorted = records.sortedWith(compareBy({ it["source"]?.string() }, { it["id"]?.string() }))
        result.setOrRemove("sources", sorted.takeIf { it.isNotEmpty() }?.let { kotlinx.serialization.json.JsonArray(it) })
        return JsonObject(result)
    }

    private fun isImportSource(source: String?) = source != null && (sourceMatches(source, WIKIDATA) || sourceMatches(source, "wikipedia"))

    private fun JsonObject.id() = getValue("id").string()!!

    private fun get(entry: JsonObject, key: String): JsonElement? {
        val field = key.substringBefore('.')
        val sub = key.substringAfter('.', "")
        return if (sub.isEmpty()) entry[field] else entry[field].orEmptyObject()[sub]
    }

    private fun set(entry: MutableMap<String, JsonElement>, key: String, value: JsonElement) {
        val field = key.substringBefore('.')
        val sub = key.substringAfter('.', "")
        if (sub.isEmpty()) entry[field] = value else entry[field] = JsonObject((entry[field].orEmptyObject() + (sub to value)).toSortedMap())
    }

    private fun remove(entry: MutableMap<String, JsonElement>, key: String) {
        val field = key.substringBefore('.')
        val sub = key.substringAfter('.', "")
        if (sub.isEmpty()) entry.remove(field) else {
            val map = entry[field].orEmptyObject() - sub
            if (map.isEmpty()) entry.remove(field) else entry[field] = JsonObject(map)
        }
    }

    private fun MutableMap<String, JsonElement>.setOrRemove(key: String, value: JsonElement?) {
        if (value == null) remove(key) else this[key] = value
    }

}
