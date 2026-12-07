package dev.nitrate.metadata

// Where specials (season 0) fall among the regular episodes, from air dates: what Jellyfin's
// AirsBeforeSeasonNumber, AirsBeforeEpisodeNumber and AirsAfterSeasonNumber say.

/**
 * Where a special that first aired on [aired] falls, given each regular season's episodes' air
 * dates in order ([seasons], season 0 left out): before the first episode that aired after it
 * (`airs_before_season`, `airs_before_episode`); after a season, when it came between that season's
 * finale and the next season's premiere or after the last season (`airs_after_season`). Null when
 * the special has no air date, or the seasons none to compare with.
 */
internal fun placeSpecial(aired: String?, seasons: Map<Int, List<String?>>): SpecialPlacement? {
    if (aired == null) return null
    val regular = seasons.filterKeys { it > 0 }.toSortedMap()
    if (regular.values.all { dates -> dates.all { it == null } }) return null
    for ((number, dates) in regular) {
        val index = dates.indexOfFirst { it != null && it > aired }
        if (index < 0) continue
        val earlierSeason = regular.headMap(number).keys.lastOrNull()
        return when {
            // Before a season's first dated episode, with an earlier season: after that season.
            dates.take(index).all { it == null } && earlierSeason != null -> SpecialPlacement(airsAfterSeason = earlierSeason)
            else -> SpecialPlacement(airsBeforeSeason = number, airsBeforeEpisode = index + 1)
        }
    }
    return SpecialPlacement(airsAfterSeason = regular.lastKey())
}

/** Specials in the order they aired; those without a date keep their place at the end. */
internal fun <T> inAiredOrder(specials: List<T>, aired: (T) -> String?): List<T> =
    specials.sortedWith(compareBy(nullsLast()) { aired(it) })
