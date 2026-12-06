package dev.nitrate.metadata

// Reading episodes from Wikipedia's episode lists ("List of … episodes" articles, CC BY-SA 4.0).
//
// Those articles build their tables from templates: each season is an {{Episode table}} under a
// heading ("Season 1 (2019)", "Part 5"), and each episode an {{Episode list}} with named
// parameters (EpisodeNumber, EpisodeNumber2, Title, AltTitle, NativeTitle, OriginalAirDate,
// ShortSummary). Reading the templates, rather than the rendered tables, is far more dependable.
// A season is used only if its episodes are complete and in order; anything else is reported.

/** One episode row of an episode list. */
data class WpEpisode(
    /** EpisodeNumber: the number in the whole series. */
    val overall: Int?,
    /** EpisodeNumber2: the number in the season. */
    val inSeason: Int?,
    val title: String?,
    /** AltTitle: on lists of non-English shows, usually the English title. */
    val altTitle: String?,
    val nativeTitle: String?,
    /** NativeTitleLangCode, e.g. `ja`. */
    val nativeLanguage: String?,
    /** OriginalAirDate, only when it gives the day: `2017-05-02`. */
    val aired: String?,
    val summary: String?,
)

/** A season's table: the heading it's under, the season number read from it, and its episodes in order. */
data class WpSeason(val heading: String, val number: Int?, val episodes: List<WpEpisode>)

/** The seasons in an episode list's wikitext, in page order. */
fun parseEpisodeList(wikitext: String): List<WpSeason> {
    val text = stripComments(wikitext)
    val headings = HEADING.findAll(text).map { it.range.first to cleanText(it.groupValues[2]) }.toList()
    val rows = templatesNamed(text, setOf("episode list", "episode list/sublist"))
    // Keyed by the heading's position, so two headings with the same text stay apart.
    val bySeason = linkedMapOf<Pair<Int, String>, MutableList<WpEpisode>>()
    rows.forEach { (start, params) ->
        val heading = headings.lastOrNull { it.first < start } ?: (-1 to "")
        val episode = WpEpisode(
            overall = params["EpisodeNumber"]?.let(::cleanText)?.let(::leadingInt),
            inSeason = params["EpisodeNumber2"]?.let(::cleanText)?.let(::leadingInt),
            title = params["Title"]?.let(::cleanText)?.ifBlank { null },
            altTitle = params["AltTitle"]?.let(::cleanText)?.ifBlank { null },
            nativeTitle = params["NativeTitle"]?.let(::cleanText)?.ifBlank { null },
            nativeLanguage = params["NativeTitleLangCode"]?.let(::cleanText)?.ifBlank { null },
            aired = params["OriginalAirDate"]?.let(::startDate),
            summary = params["ShortSummary"]?.let(::cleanText)?.ifBlank { null },
        )
        // A row for a double episode numbers each part: EpisodeNumber_1, EpisodeNumber2_1, EpisodeNumber_2…
        val parts = generateSequence(1) { it + 1 }.takeWhile { "EpisodeNumber_$it" in params || "EpisodeNumber2_$it" in params }.toList()
        bySeason.getOrPut(heading) { mutableListOf() } += if (parts.isEmpty()) listOf(episode) else parts.map { n ->
            episode.copy(
                overall = params["EpisodeNumber_$n"]?.let(::cleanText)?.let(::leadingInt),
                inSeason = params["EpisodeNumber2_$n"]?.let(::cleanText)?.let(::leadingInt),
            )
        }
    }
    return bySeason.map { (heading, episodes) -> WpSeason(heading.second, seasonNumber(heading.second), episodes) }
}

/** Pages an episode list pulls seasons in from ({{:Page}}, {{#section-h:Page}}, {{#lst:Page|…}}), each with the heading it's under. */
fun transcludedPages(wikitext: String): List<Pair<String, String>> {
    val text = stripComments(wikitext)
    val headings = HEADING.findAll(text).map { it.range.first to cleanText(it.groupValues[2]) }.toList()
    return TRANSCLUSION.findAll(text).map { m ->
        val heading = headings.lastOrNull { it.first < m.range.first }?.second ?: ""
        heading to m.groupValues[2].trim().replace('_', ' ')
    }.distinctBy { it.second }.toList()
}

/**
 * The episodes of each numbered season, checked: a season's rows must be numbered 1, 2, 3… within
 * it (EpisodeNumber2, or their order where a table restarts its numbering per volume), and the
 * series-wide numbers must run on without gaps. Seasons that fail are left out, with the reason.
 */
fun checkedSeasons(seasons: List<WpSeason>, problems: MutableList<String>): Map<Int, List<WpEpisode>> {
    val result = sortedMapOf<Int, List<WpEpisode>>()
    val numbered = seasons.filter { it.episodes.isNotEmpty() }
    // A list of one season, under a heading without a number ("Episodes"), is season 1.
    val single = numbered.size == 1 && numbered[0].number == null
    numbered.forEach { season ->
        val number = season.number ?: if (single) 1 else null
        when {
            number == null -> problems += "\"${season.heading}\": no season number in the heading, ${season.episodes.size} episode(s) not used"
            number == 0 -> problems += "\"${season.heading}\": specials aren't imported from episode lists yet"
            number in result -> problems += "\"${season.heading}\": season $number appears twice, not used"
            else -> {
                val inSeason = season.episodes.map { it.inSeason }
                val overall = season.episodes.map { it.overall }
                val positions = (1..season.episodes.size).toList()
                val ordered = inSeason == positions || (inSeason.all { it == null } && season.episodes.size >= 1)
                val runsOn = overall.all { it != null } && overall.zipWithNext().all { (a, b) -> b == a!! + 1 }
                when {
                    // EpisodeNumber2 restarting per volume, with series-wide numbers running on, is fine.
                    !ordered && !runsOn -> problems += "\"${season.heading}\": episodes numbered ${inSeason.joinToString { it?.toString() ?: "?" }}, not 1 to ${positions.size}; not used"
                    overall.any { it != null } && !runsOn -> problems += "\"${season.heading}\": series-wide numbers ${overall.joinToString { it?.toString() ?: "?" }} have gaps; not used"
                    else -> result[number] = season.episodes
                }
            }
        }
    }
    return result
}

private val HEADING = Regex("(?m)^(={2,4})\\s*(.+?)\\s*\\1\\s*$")
private val TRANSCLUSION = Regex("\\{\\{\\s*(:|#section-h:|#section:|#lst:|#lsth:)\\s*([^|}]+)")
private val SEASON_WORD = Regex("(?i)\\b(season|series|part|book|chapter|volume|temporada|staffel|saison|cour)\\s+(\\d+)\\b")

/** The season number a heading names ("Season 2 (2019)", "Part 5", "Series 3"); 0 for "Specials". */
internal fun seasonNumber(heading: String): Int? {
    SEASON_WORD.find(heading)?.let { return it.groupValues[2].toInt() }
    if (Regex("(?i)^specials?\\b").containsMatchIn(heading.trim())) return 0
    return null
}

private fun leadingInt(text: String): Int? = Regex("^\\d+").find(text.trim())?.value?.toIntOrNull()

/** `{{Start date|2017|5|2|df=y}}` → `2017-05-02`; null unless it names the day. */
internal fun startDate(value: String): String? {
    val m = Regex("(?i)\\{\\{\\s*(start date|film date|dts)\\s*\\|\\s*(\\d{4})\\s*\\|\\s*(\\d{1,2})\\s*\\|\\s*(\\d{1,2})").find(value) ?: return null
    val (year, month, day) = Triple(m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt())
    return runCatching { java.time.LocalDate.of(year, month, day).toString() }.getOrNull()
}

private fun stripComments(text: String) = text.replace(Regex("(?s)<!--.*?-->"), "")

/** Every template whose name is in [names] (lower case), with its named parameters, by position in [text]. */
internal fun templatesNamed(text: String, names: Set<String>): List<Pair<Int, Map<String, String>>> {
    val found = mutableListOf<Pair<Int, Map<String, String>>>()
    var i = 0
    while (true) {
        i = text.indexOf("{{", i)
        if (i < 0) break
        val end = matchingEnd(text, i) ?: break
        val inner = text.substring(i + 2, end - 2)
        val parts = splitTopLevel(inner)
        val name = parts.first().trim().lowercase().replace('_', ' ')
        if (name in names) {
            found += i to parts.drop(1).mapNotNull { p ->
                val eq = p.indexOf('=')
                if (eq < 0) null else p.substring(0, eq).trim() to p.substring(eq + 1).trim()
            }.toMap()
            i = end
        } else {
            i += 2 // Look inside: episode rows sit within {{Episode table}}.
        }
    }
    return found
}

/** The index just past the `}}` closing the template that opens at [start], or null. */
private fun matchingEnd(text: String, start: Int): Int? {
    var depth = 0
    var i = start
    while (i < text.length - 1) {
        when {
            text.startsWith("{{", i) -> { depth++; i += 2 }
            text.startsWith("}}", i) -> { depth--; i += 2; if (depth == 0) return i }
            else -> i++
        }
    }
    return null
}

/** Splits a template's inside at `|` not inside nested templates or links. */
private fun splitTopLevel(inner: String): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var from = 0
    var i = 0
    while (i < inner.length) {
        when {
            inner.startsWith("{{", i) || inner.startsWith("[[", i) -> { depth++; i += 2 }
            inner.startsWith("}}", i) || inner.startsWith("]]", i) -> { depth--; i += 2 }
            inner[i] == '|' && depth == 0 -> { parts += inner.substring(from, i); from = i + 1; i++ }
            else -> i++
        }
    }
    parts += inner.substring(from)
    return parts
}

/** Wikitext as plain text: no references, notes, templates, markup or HTML; links become their text. */
internal fun cleanText(value: String): String {
    var t = value
    t = t.replace(Regex("(?is)<ref[^>/]*/>"), "").replace(Regex("(?is)<ref[^>]*>.*?</ref>"), "")
    t = stripComments(t)
    // Templates that wrap readable text keep it; all others go.
    repeat(5) {
        t = t.replace(Regex("(?i)\\{\\{\\s*(lang|nowrap|nihongo foot|transl|abbr)\\s*\\|(?:[^|{}]*\\|)?([^|{}]*)(\\|[^{}]*)?\\}\\}")) { it.groupValues[2] }
        t = t.replace(Regex("\\{\\{[^{}]*\\}\\}"), "")
    }
    t = t.replace(Regex("\\[\\[(?:[^|\\]]*\\|)?([^\\]]*)\\]\\]"), "$1")
    t = t.replace(Regex("\\[https?://\\S+\\s+([^\\]]*)\\]"), "$1").replace(Regex("\\[https?://\\S+\\]"), "")
    t = t.replace(Regex("'{2,}"), "").replace(Regex("(?s)<[^>]+>"), "")
    t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&ndash;", "–").replace("&mdash;", "—")
    return plainText(t.replace(Regex("\\s+"), " ").trim().removeSurrounding("\"").trim()) ?: ""
}
