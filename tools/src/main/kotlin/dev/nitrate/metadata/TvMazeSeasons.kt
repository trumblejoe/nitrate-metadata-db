package dev.nitrate.metadata

import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.math.abs

// Seasons from TVmaze for series whose list from Wikidata and Wikipedia is there but incomplete
// ([completedFromTvMaze]), and TVmaze's numbering for the few series whose Wikipedia list counts
// episodes differently from the way they're released ([numberedByTvMaze]).

/** The ordering that keeps Wikipedia's or Wikidata's own count for a series numbered by TVmaze. */
internal const val LISTED_ORDERING = "as-listed"

/** The series (Wikidata items) whose aired order takes TVmaze's numbering: imports/numbering/tvmaze.txt. */
internal fun numberedByTvMazeItems(root: Path): Set<String> =
    root.resolve("imports/numbering/tvmaze.txt").let { if (it.exists()) listItems(it.readText()).toSet() else emptySet() }

/**
 * The day a series ends here though Wikidata and Wikipedia carry on, by Wikidata item:
 * imports/numbering/ends.txt ("series Q34316 1996-12-31"). What aired later is another entry's (a
 * revival with a listing of its own).
 */
internal fun seriesEnds(text: String): Map<String, String> =
    text.lines().mapNotNull { Regex("^\\s*series\\s+(Q[0-9]+)\\s+(\\d{4}-\\d{2}-\\d{2})\\s*$").find(it.substringBefore('#'))?.destructured?.let { (item, day) -> item to day } }.toMap()

internal fun seriesEnds(root: Path): Map<String, String> =
    root.resolve("imports/numbering/ends.txt").let { if (it.exists()) seriesEnds(it.readText()) else emptyMap() }

/** [seasons] up to the first that began after [end]: a later one without dates goes too. */
internal fun <T> seasonsUntil(end: String?, seasons: Map<Int, List<T>>, aired: (T) -> String?): Map<Int, List<T>> {
    if (end == null) return seasons
    val next = seasons.filterValues { season -> season.mapNotNull(aired).minOrNull()?.let { it > end } == true }.keys.minOrNull() ?: return seasons
    return seasons.filterKeys { it < next }
}

/** The series (Wikidata items) that take their specials from TVmaze when Wikipedia's list gives none: imports/numbering/tvmaze-specials.txt. */
internal fun specialsFromTvMazeItems(root: Path): Set<String> =
    root.resolve("imports/numbering/tvmaze-specials.txt").let { if (it.exists()) listItems(it.readText()).toSet() else emptySet() }

/** A special shorter than this many minutes is a short made for the web or between seasons. */
private const val SHORT_SPECIAL = 15

/**
 * [fresh] with TVmaze's significant specials as season 0, in the order they aired, when it has none
 * of its own. One with an episode's title is taken to be that episode. Those added earlier ([old])
 * keep their ids, and stay when TVmaze can't be read ([listed] null).
 */
internal fun withTvMazeSpecials(fresh: Series, old: Series?, listed: List<TvMazeEpisode>?, record: EntrySource, ids: () -> String = { newId(Kind.EPISODE) }): Series {
    val aired = fresh.orderings["aired"] ?: return fresh
    if (aired.seasons.any { it.number == 0 && it.episodes.isNotEmpty() }) return fresh
    val known = fresh.episodes.mapTo(hashSetOf()) { it.id }
    val earlier = old?.orderings?.get("aired")?.seasons?.firstOrNull { it.number == 0 }?.episodes.orEmpty()
        .mapNotNull { id -> old!!.episodes.firstOrNull { it.id == id } }.filter { it.isFromTvMazeOnly() && it.id !in known }
    val specials = if (listed == null) earlier else {
        val idOf = earlier.associate { it.externalIds[TVMAZE] to it.id }
        listed.filter { t -> t.type == "significant_special" && t.airdate != null && fresh.episodes.none { sameTitle(it, t) } }.sortedBy { it.airdate }.map { t ->
            val kind = if ((t.runtime ?: SHORT_SPECIAL) < SHORT_SPECIAL) SpecialKind.WEBISODE else SpecialKind.SPECIAL
            fromTvMaze(t, idOf[t.id.toString()] ?: ids(), fresh.originalLanguage == "en", record.retrieved, kind).let { it.copy(provenance = (it.provenance + ("kind" to Provenance(TVMAZE))).toSortedMap()) }
        }
    }
    if (specials.isEmpty()) return fresh
    val episodes = (fresh.episodes + specials).associateBy { it.id }
    val seasons = (aired.seasons.associate { it.number to it.episodes } + (0 to specials.map { it.id })).toSortedMap()
    return fresh.copy(episodes = episodes.values.toList(), orderings = fresh.orderings + ("aired" to aired.withSeasons(seasons, episodes)), sources = withRecord(fresh, record))
}

/** The ordering holding the places Wikidata and Wikipedia gave a series' episodes. */
internal fun Series.listedOrdering(): Ordering? = orderings[LISTED_ORDERING] ?: orderings["aired"]

private fun plain(text: String?): String? = text?.lowercase()?.filter(Char::isLetterOrDigit)?.ifEmpty { null }

private val PART = Regex("(?i)[\\s,:–—-]*(?:\\(\\s*(?:part|pt\\.?)?\\s*(\\w+)\\s*\\)|\\b(?:part|pt\\.?)\\s+(\\w+))\\s*$")
private val PART_NUMBERS = listOf(listOf("1", "one", "i"), listOf("2", "two", "ii"), listOf("3", "three", "iii"), listOf("4", "four", "iv"), listOf("5", "five", "v"))

/** A title without its part, and which part it is: "The Trap (2)", "The Trap, Part Two" and "The Trap: Part II" are all part 2 of "thetrap". */
internal fun titleAndPart(title: String?): Pair<String, Int?>? {
    val match = title?.let { PART.find(it) }
    val part = match?.let { m -> (m.groupValues[1] + m.groupValues[2]).lowercase().let { word -> PART_NUMBERS.indexOfFirst { word in it } } }?.takeIf { it >= 0 }?.plus(1)
    return plain(if (part == null) title else title!!.removeRange(match!!.range))?.let { it to part }
}

/** The same title in English, however a part's number is written, and not counting placeholders such as "Episode 3". */
private fun sameTitle(e: Episode, t: TvMazeEpisode): Boolean =
    tvMazeTitle(t.name)?.let(::titleAndPart)?.let { it == titleAndPart(e.title["en"]) } == true

/** Whether one is a story and the other a part of it ("The Trap", "The Trap (2)"). */
private fun partOf(e: Episode, t: TvMazeEpisode): Boolean {
    val (a, partA) = titleAndPart(e.title["en"]) ?: return false
    val (b, partB) = titleAndPart(t.name) ?: return false
    return a == b && partA != partB && (partA == null || partB == null)
}

/**
 * Pairs by title, as places in [season] to places in [listed]: titles that are the same apart from
 * any part number, when both sides have equally many of them (one list may leave the numbers off, or
 * number only the second part). Unequal, one side counts a story and the other its parts.
 */
private fun pairedByTitle(season: List<Episode>, listed: List<TvMazeEpisode>): Map<Int, Int> {
    val theirs = listed.indices.groupBy { i -> tvMazeTitle(listed[i].name)?.let(::titleAndPart)?.first }
    return season.indices.groupBy { titleAndPart(season[it].title["en"])?.first }.flatMap { (title, here) ->
        theirs[title]?.takeIf { title != null && it.size == here.size }?.let { here.zip(it) }.orEmpty()
    }.toMap()
}

private fun daysApart(a: String?, b: String?): Long? =
    if (a == null || b == null) null else runCatching { abs(LocalDate.parse(a).toEpochDay() - LocalDate.parse(b).toEpochDay()) }.getOrNull()

/** TVmaze's regular seasons that are numbered 1, 2, 3… without gaps, up to the last episode with a date. */
private fun tvMazeSeasons(listed: List<TvMazeEpisode>): Map<Int, List<TvMazeEpisode>> =
    listed.filter { it.number != null && it.season >= 1 && it.type == "regular" }
        .groupBy { it.season }.toSortedMap()
        .mapValues { (_, list) -> list.sortedBy { it.number }.dropLastWhile { it.airdate == null } }
        .filterValues { list -> list.isNotEmpty() && list.map { it.number } == (1..list.size).toList() }

/**
 * Which of [listed] each of [season]'s episodes is, in order, or null unless every one is found:
 * by title ([pairedByTitle]), or by an air date only one unmatched episode on each side has, or by its place when the
 * dates are within two days. They must come in the same order on both sides.
 */
internal fun placesOnTvMaze(season: List<Episode>, listed: List<TvMazeEpisode>): List<Int>? {
    val used = hashSetOf<Int>()
    val found = arrayOfNulls<Int>(season.size)
    fun take(i: Int, at: Int?) { if (at != null && used.add(at)) found[i] = at }
    pairedByTitle(season, listed).forEach { (i, at) -> take(i, at) }
    season.forEachIndexed { i, e ->
        if (found[i] != null || e.aired == null) return@forEachIndexed
        val same = listed.indices.filter { it !in used && listed[it].airdate == e.aired }
        if (same.size == 1 && season.indices.count { found[it] == null && season[it].aired == e.aired } == 1 && !partOf(e, listed[same[0]])) take(i, same[0])
    }
    season.forEachIndexed { i, e ->
        if (found[i] == null && i < listed.size && i !in used && !partOf(e, listed[i]) && (daysApart(e.aired, listed[i].airdate) ?: 99) <= 2) take(i, i)
    }
    val places = found.toList().filterNotNull()
    return places.takeIf { it.size == season.size && it.zipWithNext().all { (a, b) -> a < b } }
}

private fun inOrder(dates: List<String?>) = dates.filterNotNull().zipWithNext().all { (a, b) -> a <= b }

/**
 * [fresh] with its aired order in the order episodes first aired. Wikidata and Wikipedia number some
 * seasons as they were planned or made, not as shown (an episode swapped with the next at the last
 * minute). Dates alone aren't trusted, since many that look out of order are typing mistakes or
 * another country's: a season is put in order only when TVmaze has the same episodes, by title, in
 * date order, and agrees on the date of each one that moves. Any other is noted and left as it is.
 * When TVmaze can't be read, the order an earlier import settled ([old]) stays.
 */
internal fun inAiredOrder(fresh: Series, old: Series?, listed: List<TvMazeEpisode>?, record: EntrySource, note: (String) -> Unit = {}): Series {
    val aired = fresh.orderings["aired"] ?: return fresh
    val episodes = fresh.episodes.associateBy { it.id }
    val theirs = tvMazeSeasons(listed.orEmpty())
    val settled = old?.orderings?.get("aired")?.seasons.orEmpty().associate { it.number to it.episodes }
    val seasons = aired.seasons.associate { s ->
        val here = s.episodes.map(episodes::getValue)
        if (s.number < 1 || inOrder(here.map { it.aired })) return@associate s.number to s.episodes
        if (listed == null) {
            val kept = settled[s.number]?.takeIf { it.toSet() == s.episodes.toSet() && inOrder(it.map { id -> episodes.getValue(id).aired }) }
            return@associate s.number to (kept ?: s.episodes)
        }
        val list = theirs[s.number]?.takeIf { it.size == here.size && inOrder(it.map { t -> t.airdate }) }
        val places = list?.let { t ->
            val titled = pairedByTitle(here, t)
            val rest = here.indices.filter { it !in titled && it !in titled.values && (daysApart(here[it].aired, t[it].airdate) ?: 99) <= 2 }
            (titled + rest.associateWith { it }).takeIf { it.size == here.size && it.all { (i, at) -> i == at || (daysApart(here[i].aired, t[at].airdate) ?: 99) <= 2 } }
        }
        val order = places?.entries?.sortedBy { it.value }?.map { here[it.key] }?.takeIf { sorted -> inOrder(sorted.map { it.aired }) }
        if (order == null) note("season ${s.number}'s air dates are out of order, and TVmaze doesn't settle it; please check")
        else if (order != here) note("season ${s.number} put in the order it aired (${order.indices.count { order[it] != here[it] }} episodes moved)")
        s.number to (order?.map { it.id } ?: s.episodes)
    }
    if (aired.seasons.all { seasons[it.number] == it.episodes }) return fresh
    return fresh.copy(orderings = fresh.orderings + ("aired" to aired.withSeasons(seasons, episodes)), sources = withRecord(fresh, record))
}

/**
 * Where each row of a source's season was last time, by id, when the season holds the same titles in
 * another order (so [inAiredOrder] moved them); null when it doesn't, and places can be trusted.
 */
internal fun movedRows(titles: List<String?>, season: List<Episode>): List<String>? {
    val rows = titles.map { plain(it) ?: return null }
    val stored = season.associate { (plain(it.title["en"]) ?: return null) to it.id }
    if (stored.size != season.size || rows.size != season.size || rows.toSet() != stored.keys) return null
    return rows.map(stored::getValue).takeIf { it != season.map { e -> e.id } }
}

/**
 * Whether an episode list is an older or newer series' of the same name: it starts well before this
 * one did, or after this one ended. (One starting late in this one's run may only lack its beginning.)
 */
internal fun isAnotherSeries(started: String?, ended: String?, episodes: List<String?>): Boolean {
    val first = episodes.filterNotNull().minOrNull() ?: return false
    return (started != null && first < started && (daysApart(started, first) ?: 0) > 550) || (ended != null && first > ended)
}

/**
 * [fresh], as Wikidata and Wikipedia have it, with the seasons and episodes they lack from TVmaze's
 * list ([listed]; null when it couldn't be read, or wasn't needed). An unfinished season is completed only when every
 * episode it has is found in TVmaze's, in the same order; a missing one is added only when its dates
 * fall between its neighbours' and the two lists number some other season alike. Nothing is added
 * when an episode to add is already here in another place (the lists split the seasons differently).
 * Episodes added earlier ([old]) keep their ids, and stay when TVmaze can't be read.
 */
internal fun completedFromTvMaze(
    fresh: Series,
    old: Series?,
    listed: List<TvMazeEpisode>?,
    record: EntrySource,
    note: (String) -> Unit = {},
    ids: () -> String = { newId(Kind.EPISODE) },
): Series {
    val aired = fresh.orderings["aired"] ?: return fresh
    val episodes = fresh.episodes.associateByTo(linkedMapOf()) { it.id }
    val seasons = aired.seasons.associateTo(sortedMapOf()) { it.number to it.episodes }
    val before = seasons.toMap()

    // What an earlier import added.
    val oldEpisodes = old?.episodes.orEmpty().associateBy { it.id }
    old?.orderings?.get("aired")?.seasons.orEmpty().filter { it.number >= 1 }.forEach { s ->
        val here = seasons[s.number].orEmpty()
        val added = s.episodes - here.toSet()
        if (added.isNotEmpty() && s.episodes.containsAll(here) && added.all { id -> id !in episodes && oldEpisodes[id]?.isFromTvMazeOnly() == true }) {
            added.forEach { episodes[it] = oldEpisodes.getValue(it) }
            seasons[s.number] = s.episodes
        }
    }

    val theirs = tvMazeSeasons(listed.orEmpty())
    val places = seasons.filterKeys { it >= 1 }.mapNotNull { (n, list) ->
        theirs[n]?.let { t -> placesOnTvMaze(list.map(episodes::getValue), t) }?.let { n to it }
    }.toMap()
    val oldByTvMaze = oldEpisodes.values.mapNotNull { e -> e.externalIds[TVMAZE]?.let { it to e.id } }.toMap()

    theirs.forEach { (number, list) ->
        val here = seasons[number].orEmpty()
        if (here.size >= list.size) return@forEach
        val found = when {
            here.isNotEmpty() -> places[number] ?: return@forEach note("season $number has ${here.size} episodes here but ${list.size} on TVmaze, which numbers them differently; left as it is")
            // A season we have none of: only where the two number another season alike.
            places.none { (_, at) -> at == at.indices.toList() } -> return@forEach
            else -> emptyList()
        }
        val toAdd = list.filterIndexed { i, _ -> i !in found }
        val elsewhere = seasons.filterKeys { it != number }.values.flatten().map(episodes::getValue)
        val first = list.mapNotNull { it.airdate }.min()
        val last = list.mapNotNull { it.airdate }.max()
        fun dates(range: Iterable<Int>) = range.flatMap { seasons[it].orEmpty() }.mapNotNull { episodes.getValue(it).aired }
        val fits = here.isNotEmpty() ||
            (dates(seasons.keys.filter { it in 1 until number }).maxOrNull().let { it == null || it < first } &&
                dates(seasons.keys.filter { it > number }).minOrNull().let { it == null || it > last })
        val twice = elsewhere.any { e -> toAdd.any { t -> sameTitle(e, t) || (e.aired != null && e.aired == t.airdate) } }
        if (!fits || twice) return@forEach note("season $number is incomplete here, but TVmaze splits the seasons differently; left as it is")
        val at = found.withIndex().associate { (i, place) -> place to here[i] }
        seasons[number] = list.mapIndexed { i, t ->
            at[i] ?: fromTvMaze(t, oldByTvMaze[t.id.toString()]?.takeIf { it !in episodes } ?: ids(), fresh.originalLanguage == "en", record.retrieved).also { episodes[it.id] = it }.id
        }
        note("season $number: ${toAdd.size} of ${list.size} episodes from TVmaze")
    }
    if (seasons == before) return fresh
    return fresh.copy(
        episodes = episodes.values.toList(),
        orderings = fresh.orderings + ("aired" to aired.withSeasons(seasons, episodes)),
        sources = withRecord(fresh, record),
    )
}

/**
 * [fresh] with TVmaze's seasons as its aired order, and the order it had kept as [LISTED_ORDERING].
 * An episode both have the same way is one episode in both orders; one they count differently (a
 * long episode Wikipedia counts as two, a story TVmaze lists as its broadcast parts) is an episode
 * of each. Regular episodes TVmaze has as a special (a film-length pilot) become TVmaze's special,
 * at the end of season 0. Unchanged ([old]'s orders kept) when TVmaze can't be read.
 */
internal fun numberedByTvMaze(
    fresh: Series,
    old: Series?,
    listed: List<TvMazeEpisode>?,
    record: EntrySource,
    ids: () -> String = { newId(Kind.EPISODE) },
): Series {
    val own = fresh.orderings["aired"] ?: return fresh
    val theirs = tvMazeSeasons(listed.orEmpty())
    if (theirs.isEmpty()) {
        val kept = old?.takeIf { LISTED_ORDERING in it.orderings } ?: return fresh
        val here = fresh.episodes.map { it.id }.toSet()
        return fresh.copy(episodes = fresh.episodes + kept.episodes.filter { it.id !in here }, orderings = kept.orderings, provenance = fresh.provenance + kept.provenance.filterKeys { it.startsWith("orderings.") })
    }
    val episodes = fresh.episodes.associateByTo(linkedMapOf()) { it.id }
    val english = fresh.originalLanguage == "en"
    val oldByTvMaze = old?.episodes.orEmpty().mapNotNull { e -> e.externalIds[TVMAZE]?.let { it to e.id } }.toMap()
    fun add(t: TvMazeEpisode, kind: SpecialKind? = null): String =
        fromTvMaze(t, oldByTvMaze[t.id.toString()]?.takeIf { it !in episodes } ?: ids(), english, record.retrieved, kind).also { episodes[it.id] = it }.id

    val mine = own.seasons.filter { it.number >= 1 }.associate { it.number to it.episodes }
    val used = hashSetOf<String>()
    val seasons = sortedMapOf<Int, List<String>>()
    own.seasons.firstOrNull { it.number == 0 }?.let { seasons[0] = it.episodes }
    theirs.forEach { (number, list) ->
        val here = mine[number].orEmpty().map(episodes::getValue)
        // By title, else the only one with the air date on both sides.
        fun match(left: List<Episode>, right: List<TvMazeEpisode>, same: (Episode, TvMazeEpisode) -> Boolean) = right.mapNotNull { t ->
            left.filter { same(it, t) }.singleOrNull()?.takeIf { e -> right.count { same(e, it) } == 1 }?.let { t to it }
        }.toMap()
        val byTitle = pairedByTitle(here, list).entries.associate { (i, at) -> list[at] to here[i] }
        val byDate = match(here - byTitle.values.toSet(), list - byTitle.keys) { e, t -> e.aired != null && e.aired == t.airdate }.filter { (t, e) -> !partOf(e, t) }
        seasons[number] = list.map { t -> (byTitle[t] ?: byDate[t])?.id?.also { used += it } ?: add(t) }
    }
    mine.filterKeys { it !in seasons }.forEach { (n, list) -> seasons[n] = list; used += list }
    // Regular episodes from just before a season TVmaze starts later: its special of about that date.
    val unplaced = mine.values.flatten().filter { it !in used }.map(episodes::getValue)
    val regularDates = theirs.values.flatten().mapNotNull { it.airdate }.toSet()
    listed.orEmpty().filter { t ->
        t.type == "significant_special" && t.airdate !in regularDates &&
            unplaced.any { e -> e.aired !in regularDates && (sameTitle(e, t) || partOf(e, t) || (daysApart(e.aired, t.airdate) ?: 99) <= 7) }
    }.forEach { seasons[0] = seasons[0].orEmpty() + add(it, SpecialKind.SPECIAL) }

    if (seasons.filterKeys { it >= 1 } == mine) return fresh
    return fresh.copy(
        episodes = episodes.values.toList(),
        orderings = mapOf(
            "aired" to own.withSeasons(seasons, episodes),
            LISTED_ORDERING to own.copy(
                type = OrderingType.ALTERNATE,
                name = mapOf("en" to "As listed on Wikipedia"),
                description = mapOf("en" to "Counts long episodes, or stories told in parts, as Wikipedia's episode list does."),
            ),
        ) + (fresh.orderings - "aired"),
        sources = withRecord(fresh, record),
        provenance = fresh.provenance + mapOf("orderings.aired" to Provenance(TVMAZE), "orderings.$LISTED_ORDERING" to (fresh.provenance["orderings.aired"] ?: Provenance(WIKIDATA))),
    )
}

/**
 * TVmaze's part in a series' aired order: its numbering if the series is listed for it
 * ([byTvMaze]), else what an incomplete list lacks. An order a contributor made is left alone.
 */
internal fun withTvMazeSeasons(fresh: Series, old: Series?, listed: List<TvMazeEpisode>?, record: EntrySource, byTvMaze: Boolean, note: (String) -> Unit): Series {
    fun imported(s: Series) = s.provenance["orderings.aired"]?.source.let { it == TVMAZE || (it != null && (sourceMatches(it, WIKIDATA) || sourceMatches(it, "wikipedia"))) }
    if (!imported(fresh) || (old != null && "aired" in old.orderings && !imported(old))) return fresh
    return when {
        // Already done (when filling in place, [fresh] is what's stored).
        LISTED_ORDERING in fresh.orderings -> fresh
        byTvMaze -> numberedByTvMaze(fresh, old, listed, record)
        else -> completedFromTvMaze(inAiredOrder(fresh, old, listed, record, note), old, listed, record, note)
    }
}

/**
 * Which of a season's stored episodes ([there]) a source's row is, by id: the only one with its
 * title or, where several share it or none has it, the one at its old place ([atPlace]) if the title
 * or date is the same, else the only one with its date.
 */
internal fun likeRow(title: String?, aired: String?, there: List<Episode>, atPlace: String?): String? {
    fun titled(e: Episode) = plain(title) != null && plain(e.title["en"]) == plain(title)
    fun dated(e: Episode) = aired != null && e.aired == aired
    return (there.filter(::titled).singleOrNull()
        ?: there.firstOrNull { it.id == atPlace && (titled(it) || dated(it)) }
        ?: there.filter(::dated).singleOrNull())?.id
}

/** Whether only TVmaze gave the episode anything, so it's one an import added from there. */
internal fun Episode.isFromTvMazeOnly(): Boolean = TVMAZE in externalIds && provenance.isNotEmpty() && provenance.values.all { it.source == TVMAZE }

/** This ordering with [seasons], keeping the names seasons have, and its specials placed among the episodes anew. */
private fun Ordering.withSeasons(seasons: Map<Int, List<String>>, episodes: Map<String, Episode>): Ordering {
    val named = this.seasons.associateBy { it.number }
    val dates = seasons.filterKeys { it >= 1 }.mapValues { (_, list) -> list.map { episodes.getValue(it).aired } }
    return copy(
        seasons = seasons.map { (n, list) -> named[n]?.copy(episodes = list) ?: Season(n, episodes = list) },
        specials = seasons[0].orEmpty().mapNotNull { id -> placeSpecial(episodes.getValue(id).aired, dates)?.let { id to it } }.toMap().toSortedMap(),
    )
}

private fun withRecord(s: Series, record: EntrySource) =
    (s.sources + record).distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id }))
