package dev.nitrate.metadata

// Reading episodes from Wikipedia's episode lists ("List of … episodes" articles, CC BY-SA 4.0).
//
// Those articles build their tables from templates: each season is an {{Episode table}} under a
// heading ("Season 1 (2019)", "Part 5"), and each episode an {{Episode list}} with named
// parameters (EpisodeNumber, EpisodeNumber2, Title, AltTitle, NativeTitle, OriginalAirDate,
// ShortSummary). Reading the templates, rather than the rendered tables, is far more dependable.
// A season is used only if its episodes are complete and in order; anything else is reported.
// Specials (season 0) are the tables under a "Specials", "Webisodes" or "Television films" heading,
// tables under a heading without a season number in a list that has numbered seasons (a pilot
// miniseries, a film: "Razor (2007)"), and unnumbered rows inside a numbered season.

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
    /** The article the title links to, if any (a film's or a webisode series' own article). */
    val link: String? = null,
    /** For specials: what kind, from the heading or table it was under. */
    val kind: SpecialKind? = null,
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
            // RTitle: a title shown as written, without quotation marks (films, webisode series).
            title = (params["Title"] ?: params["RTitle"])?.let(::cleanText)?.ifBlank { null },
            altTitle = params["AltTitle"]?.let(::cleanText)?.ifBlank { null },
            nativeTitle = params["NativeTitle"]?.let(::cleanText)?.ifBlank { null },
            nativeLanguage = params["NativeTitleLangCode"]?.let(::cleanText)?.ifBlank { null },
            aired = params["OriginalAirDate"]?.let(::startDate),
            summary = params["ShortSummary"]?.let(::cleanText)?.ifBlank { null },
            link = (params["Title"] ?: params["RTitle"])?.let(::firstLink),
        )
        // A row for a multi-part episode numbers each part (EpisodeNumber_1, EpisodeNumber2_1,
        // EpisodeNumber_2…), and may title and date each one (Title_1, OriginalAirDate_2); what a part
        // doesn't give, it shares with the row.
        val parts = generateSequence(1) { it + 1 }.takeWhile { "EpisodeNumber_$it" in params || "EpisodeNumber2_$it" in params }.toList()
        bySeason.getOrPut(heading) { mutableListOf() } += if (parts.isEmpty()) listOf(episode) else parts.map { n ->
            episode.copy(
                overall = params["EpisodeNumber_$n"]?.let(::cleanText)?.let(::leadingInt),
                inSeason = params["EpisodeNumber2_$n"]?.let(::cleanText)?.let(::leadingInt),
                title = (params["Title_$n"] ?: params["RTitle_$n"])?.let(::cleanText)?.ifBlank { null } ?: episode.title,
                altTitle = params["AltTitle_$n"]?.let(::cleanText)?.ifBlank { null } ?: episode.altTitle,
                aired = params["OriginalAirDate_$n"]?.let(::startDate) ?: episode.aired,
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
 * Specials go into [specials], in page order, when it is given.
 */
fun checkedSeasons(seasons: List<WpSeason>, problems: MutableList<String>, specials: MutableList<WpEpisode>? = null): Map<Int, List<WpEpisode>> {
    val result = sortedMapOf<Int, List<WpEpisode>>()
    val numbered = seasons.filter { it.episodes.isNotEmpty() }
    // A list of one season, under a heading without a number ("Episodes"), is season 1.
    val single = numbered.size == 1 && numbered[0].number == null
    val hasSeasons = numbered.any { (it.number ?: 0) > 0 }
    val found = mutableListOf<WpEpisode>()
    numbered.forEach { whole ->
        val number = whole.number ?: if (single) 1 else null
        // A special's kind: from its title where that says ("… recap"), else from its heading.
        val kind = specialKind(whole.heading)
        fun asSpecials(rows: List<WpEpisode>) = rows.map { it.copy(kind = it.kind ?: specialKind(it.title.orEmpty(), fallback = null) ?: kind) }
        // Rows numbered 0 in the season, or not numbered at all, inside a numbered season are specials
        // shown among its episodes (a film listed with the season it led into: Razor in season 4).
        val loose = whole.episodes.filter { it.inSeason == 0 || (it.inSeason == null && it.overall == null) }
        val season = if (number != null && number > 0 && loose.isNotEmpty() && loose.size < whole.episodes.size && whole.episodes.any { (it.inSeason ?: 0) > 0 }) {
            found += asSpecials(loose)
            whole.copy(episodes = whole.episodes - loose.toSet())
        } else {
            whole
        }
        when {
            number == 0 -> found += asSpecials(season.episodes)
            // A table under a heading that names no season, in a list that has seasons, and whose
            // rows aren't numbered within a season: a pilot miniseries, a film, a special.
            // A whole season under a heading without a number (only series-wide numbers, many rows) isn't.
            number == null && hasSeasons && season.episodes.all { it.inSeason == null } &&
                (season.episodes.size <= 4 || season.episodes.all { it.overall == null }) -> found += asSpecials(season.episodes)
            number == null -> problems += "\"${season.heading}\": no season number in the heading, ${season.episodes.size} episode(s) not used"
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
    // A film in two parts is one special (its row numbers each part); a special listed twice (in the
    // list and in a season's table), once: the first, from the list's own specials.
    specials?.addAll(found.distinctBy { specialKey(it) })
    return result
}

private val HEADING = Regex("(?m)^(={2,4})\\s*(.+?)\\s*\\1\\s*$")
private val TRANSCLUSION = Regex("\\{\\{\\s*(:|#section-h:|#section:|#lst:|#lsth:)\\s*([^|}]+)")
private val SEASON_WORD = Regex("(?i)\\b(season|series|part|book|chapter|volume|temporada|staffel|saison|cour)\\s+(\\d+)\\b")

/** What makes two rows the same special: the title (letters and digits only) and the air date. */
internal fun specialKey(row: WpEpisode): Pair<String, String?> =
    (row.title ?: row.summary ?: "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "") to row.aired

/** The season number a heading names ("Season 2 (2019)", "Part 5", "Series 3"); 0 for specials, webisodes and films. */
internal fun seasonNumber(heading: String): Int? {
    SEASON_WORD.find(heading)?.let { return it.groupValues[2].toInt() }
    if (SPECIALS_HEADING.containsMatchIn(heading.trim())) return 0
    return null
}

private val SPECIALS_HEADING = Regex(
    "(?i)^(specials?|special episodes|holiday specials?|christmas specials?|webisodes?|web series|web episodes|minisodes?|mini-?episodes|shorts|" +
        "(television|tv|made-for-tv) (films?|movies?|specials?)|films?|movies?|feature films?)\\b",
)

/**
 * What kind of special a heading (or a title) says it is: webisodes, films, recaps, behind the
 * scenes, deleted scenes, extended versions; else [fallback].
 */
internal fun specialKind(text: String, fallback: SpecialKind? = SpecialKind.SPECIAL): SpecialKind? {
    val t = text.lowercase()
    return when {
        Regex("webisod|web series|web episod|minisod|mini-?episod|\\bshorts?\\b|online series").containsMatchIn(t) -> SpecialKind.WEBISODE
        Regex("deleted scenes").containsMatchIn(t) -> SpecialKind.DELETED_SCENES
        Regex("behind the scenes|making of|\\bdocumentar|featurette").containsMatchIn(t) -> SpecialKind.BEHIND_THE_SCENES
        Regex("\\brecap|clip show|the story so far").containsMatchIn(t) -> SpecialKind.RECAP
        Regex("\\bextended\\b|\\buncut\\b|director's cut").containsMatchIn(t) -> SpecialKind.EXTENDED
        Regex("^(television |tv |made-for-tv |feature )?(films?|movies?)\\b|\\b(television|tv) (film|movie)").containsMatchIn(t) -> SpecialKind.FILM
        else -> fallback
    }
}

/** The target of the first wiki link in raw wikitext (`[[Battlestar Galactica: Razor|Razor]]`), or null. */
internal fun firstLink(raw: String): String? =
    Regex("\\[\\[([^|\\]#]+)").find(raw)?.groupValues?.get(1)?.trim()?.replace('_', ' ')?.ifBlank { null }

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

/**
 * The installments of a webisode series, from its own article's table of them (a plain wikitable
 * with a title and a release date column, sometimes a description row under each): Battlestar
 * Galactica: The Resistance, Razor Flashbacks. Only tables under a heading about webisodes,
 * episodes, installments or shorts are read; a table without both columns is skipped.
 */
fun parseInstallments(wikitext: String): List<WpEpisode> {
    val text = stripComments(wikitext)
    val headings = HEADING.findAll(text).map { it.range.first to cleanText(it.groupValues[2]) }.toList()
    val found = mutableListOf<WpEpisode>()
    var from = 0
    while (true) {
        val start = text.indexOf("{|", from)
        if (start < 0) break
        val end = text.indexOf("\n|}", start).takeIf { it >= 0 } ?: break
        from = end + 3
        val heading = headings.lastOrNull { it.first < start }?.second.orEmpty()
        if (!Regex("(?i)webisod|episodes|installments|shorts|minisod|chapters").containsMatchIn(heading)) continue
        val rows = text.substring(start, end).split(Regex("\n\\|-[^\n]*")).map(::tableCells).filter { it.isNotEmpty() }
        val header = rows.firstOrNull { row -> row.any { it.header } } ?: continue
        fun column(pattern: String) = header.indexOfFirst { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(it.text) }.takeIf { it >= 0 }
        val title = column("title") ?: continue
        val date = column("date|release|aired|air ") ?: continue
        val number = column("^(no\\.?|#|episode)$")
        rows.dropWhile { it !== header }.drop(1).forEach { row ->
            when {
                row.size == 1 && found.isNotEmpty() && found.last().summary == null ->
                    found[found.lastIndex] = found.last().copy(summary = cleanText(row[0].text).ifBlank { null })
                row.size > maxOf(title, date) -> found += WpEpisode(
                    overall = null,
                    inSeason = number?.let { row[it].text }?.let(::cleanText)?.let(::leadingInt),
                    title = cleanText(row[title].text).ifBlank { null },
                    altTitle = null, nativeTitle = null, nativeLanguage = null,
                    aired = installmentDate(row[date].text),
                    summary = null,
                    kind = SpecialKind.WEBISODE,
                )
            }
        }
    }
    return found
}

private class Cell(val text: String, val header: Boolean)

/** The cells of one table row: `| a || b`, `! a !! b`, or a cell per line, attributes (`scope="row" |`) dropped. */
private fun tableCells(row: String): List<Cell> = row.lines().flatMap { line ->
    when {
        line.startsWith("!") -> line.substring(1).split("!!").map { Cell(withoutAttributes(it), header = true) }
        line.startsWith("|") && !line.startsWith("|}") && !line.startsWith("|+") -> line.substring(1).split("||").map { Cell(withoutAttributes(it), header = false) }
        else -> emptyList()
    }
}

private fun withoutAttributes(cell: String): String {
    val parts = splitTopLevel(cell)
    return if (parts.size > 1 && Regex("^\\s*[a-z-]+\\s*=").containsMatchIn(parts[0])) parts.drop(1).joinToString("|").trim() else cell.trim()
}

/** A release date as written in an installment table: `{{Start date|2006|9|5}}`, `September 5, 2006` or `5 September 2006`. */
internal fun installmentDate(value: String): String? {
    startDate(value)?.let { return it }
    val text = cleanText(value)
    for (pattern in listOf("MMMM d, yyyy", "d MMMM yyyy", "MMM d, yyyy")) {
        val m = Regex("[A-Za-z]+ \\d{1,2}, \\d{4}|\\d{1,2} [A-Za-z]+ \\d{4}").find(text) ?: return null
        runCatching { return java.time.LocalDate.parse(m.value, java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.ENGLISH)).toString() }
    }
    return null
}
