package dev.nitrate.metadata

import java.time.LocalDate
import java.time.temporal.ChronoUnit

// Episode types (premieres and finales), worked out from a series' aired order and its episodes'
// air dates, most of which come from Wikipedia's episode lists. The lists don't label finales, but
// where an episode falls says it: first and last of a season, first and last of an ended series,
// and the last before a long break in the middle of a season.

enum class EpisodeType(val wire: String) {
    SERIES_PREMIERE("series_premiere"),
    SEASON_PREMIERE("season_premiere"),
    MID_SEASON_FINALE("mid_season_finale"),
    SEASON_FINALE("season_finale"),
    SERIES_FINALE("series_finale"),
}

/** A break between two episodes of this many days or more, in a season otherwise weekly or so, makes the one before it a mid-season finale. */
internal const val MID_SEASON_BREAK_DAYS = 28

/**
 * The type of each episode of [seasons] (numbered seasons in aired order; specials, season 0, left
 * out) that has one. The last season's last episode is a finale only once the series has [ended]:
 * before that its season may still be airing.
 */
internal fun episodeTypes(seasons: List<Season>, aired: Map<String, String?>, ended: Boolean): Map<String, EpisodeType> {
    val numbered = seasons.filter { it.number > 0 && it.episodes.isNotEmpty() }.sortedBy { it.number }
    val types = linkedMapOf<String, EpisodeType>()
    numbered.forEachIndexed { i, season ->
        val last = i == numbered.lastIndex
        when {
            last && ended -> types[season.episodes.last()] = EpisodeType.SERIES_FINALE
            !last -> types[season.episodes.last()] = EpisodeType.SEASON_FINALE
        }
        midSeasonFinales(season.episodes, aired).forEach { types.putIfAbsent(it, EpisodeType.MID_SEASON_FINALE) }
        // Premieres last, so a season of one episode is its premiere.
        types[season.episodes.first()] = if (i == 0) EpisodeType.SERIES_PREMIERE else EpisodeType.SEASON_PREMIERE
    }
    return types
}

/** The episodes before a long break in the middle of a season that otherwise airs about weekly, with at least two episodes either side. */
private fun midSeasonFinales(episodes: List<String>, aired: Map<String, String?>): List<String> {
    if (episodes.size < 6) return emptyList()
    val dates = episodes.map { id -> aired[id]?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return emptyList() }
    val gaps = dates.zipWithNext { a, b -> ChronoUnit.DAYS.between(a, b) }
    if (gaps.any { it < 0 }) return emptyList()
    val usual = gaps.sorted()[gaps.size / 2]
    if (usual > 10) return emptyList()
    return gaps.indices.filter { i -> gaps[i] >= MID_SEASON_BREAK_DAYS && i >= 1 && i <= gaps.size - 3 }.map { episodes[it] }
}
