package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EpisodeListsTest {
    private fun row(overall: Int, inSeason: Int?, title: String, extra: String = "") = """
        {{Episode list/sublist|List of Example episodes
         |EpisodeNumber=$overall
         ${inSeason?.let { "|EpisodeNumber2=$it" } ?: ""}
         |Title=$title
         |OriginalAirDate={{Start date|2017|5|${overall}|df=y}}
         $extra
        }}
    """.trimIndent().prependIndent("            ")

    @Test
    fun `reads parts, titles, dates and summaries`() {
        val text = """
            == Series overview ==
            Some text.
            == Episodes ==
            === Part 1 (2017) ===
            {{Episode table |background=#000 |overall=5 |season=5 |title=30 |episodes=
            ${row(1, 1, "\"[[Heist|Efectuar]] lo acordado\"<ref>{{cite web|url=x}}</ref>", "|AltTitle=Do as Planned\n|ShortSummary=The '''Professor''' recruits a team.<!-- note -->")}
            ${row(2, 2, "Imprudencias letales")}
            }}
            === Part 2 ===
            {{Episode table |episodes=
            ${row(3, 1, "Third")}
            }}
        """.trimIndent()
        val seasons = parseEpisodeList(text)
        assertEquals(listOf(1, 2), seasons.map { it.number })
        val first = seasons[0].episodes[0]
        assertEquals("Efectuar lo acordado", first.title)
        assertEquals("Do as Planned", first.altTitle)
        assertEquals("2017-05-01", first.aired)
        assertEquals("The Professor recruits a team.", first.summary)
        assertEquals(1, first.overall)
        assertEquals(1, first.inSeason)
        val checked = checkedSeasons(seasons, mutableListOf())
        assertEquals(2, checked.getValue(1).size)
        assertEquals(1, checked.getValue(2).size)
    }

    @Test
    fun `a double episode's row becomes two episodes`() {
        val text = "== Season 3 ==\n{{Episode list/sublist|X\n |EpisodeNumber_1 = 36\n |EpisodeNumber2_1 = 1\n |EpisodeNumber_2 = 37\n |EpisodeNumber2_2 = 2\n |Title = Career Day\n |OriginalAirDate = {{Start date|2024|2|7}}\n}}\n" + row(38, 3, "Next")
        val checked = checkedSeasons(parseEpisodeList(text), mutableListOf())
        assertEquals(listOf(1, 2, 3), checked.getValue(3).map { it.inSeason })
        assertEquals(listOf("Career Day", "Career Day", "Next"), checked.getValue(3).map { it.title })
    }

    @Test
    fun `native titles keep their language`() {
        val text = "== Season 1 ==\n" + row(1, 1, "The Beginning", "|NativeTitle={{lang|ko|시작}}\n|NativeTitleLangCode=ko")
        val episode = parseEpisodeList(text).single().episodes.single()
        assertEquals("시작", episode.nativeTitle)
        assertEquals("ko", episode.nativeLanguage)
    }

    @Test
    fun `a single season without a number is season 1`() {
        val text = "== Episodes ==\n" + row(1, null, "One") + "\n" + row(2, null, "Two")
        val checked = checkedSeasons(parseEpisodeList(text), mutableListOf())
        assertEquals(listOf("One", "Two"), checked.getValue(1).map { it.title })
    }

    @Test
    fun `volumes restarting their numbers are fine when series-wide numbers run on`() {
        val text = "== Part 5 ==\n" + listOf(row(32, 1, "A"), row(33, 2, "B"), row(34, 1, "C"), row(35, 2, "D")).joinToString("\n")
        val problems = mutableListOf<String>()
        assertEquals(4, checkedSeasons(parseEpisodeList(text), problems).getValue(5).size)
        assertTrue(problems.isEmpty(), "$problems")
    }

    @Test
    fun `seasons with gaps, repeats or no number are left out with a reason`() {
        val text = """
            == Season 1 ==
            ${row(1, 1, "A")}
            ${row(3, 3, "C")}
            == Season 2 ==
            ${row(4, 1, "D")}
            == Season 2 ==
            ${row(5, 1, "E")}
            == Specials ==
            ${row(6, null, "S")}
            == Bonus ==
            ${row(7, null, "X")}
        """.trimIndent()
        val problems = mutableListOf<String>()
        val specials = mutableListOf<WpEpisode>()
        val checked = checkedSeasons(parseEpisodeList(text), problems, specials)
        assertEquals(setOf(2), checked.keys)
        assertEquals(2, problems.size, "$problems")
        assertEquals(listOf("S", "X"), specials.map { it.title }, "the specials table, and a small table under a heading naming no season")
    }

    @Test
    fun `specials come from their own headings, films and miniseries, and loose rows`() {
        // Laid out as Battlestar Galactica's list is: a pilot miniseries and films under headings of
        // their own, webisodes in their own section, titles given as RTitle.
        val text = """
            == Episodes ==
            === Miniseries (2003) ===
            {{Episode list |Title=Part 1 |OriginalAirDate={{Start date|2003|12|08}}}}
            {{Episode list |Title=Part 2 |OriginalAirDate={{Start date|2003|12|09}}}}
            === Season 1 (2004–05) ===
            ${row(1, 1, "A")}
            ${row(2, 2, "B")}
            {{Episode list |Title=Recap |OriginalAirDate={{Start date|2017|5|3}}}}
            === ''Razor'' (2007) ===
            {{Episode list |NumParts=2 |EpisodeNumber_1=3 |EpisodeNumber_2=4 |RTitle=''[[Razor (film)|Razor]]'' |OriginalAirDate={{Start date|2007|11|24}}}}
            == Webisodes (2006–09) ==
            {{Episode list |RTitle=''The Resistance'' |OriginalAirDate={{Start date|2006|09|05}} – {{End date|2006|10|05}}}}
        """.trimIndent()
        val problems = mutableListOf<String>()
        val specials = mutableListOf<WpEpisode>()
        val checked = checkedSeasons(parseEpisodeList(text), problems, specials)
        assertEquals(listOf("A", "B"), checked.getValue(1).map { it.title })
        assertEquals(listOf("Part 1", "Part 2", "Recap", "Razor", "The Resistance"), specials.map { it.title }, "Razor's two parts are one special")
        assertEquals("2006-09-05", specials.last().aired)
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `a season's table holding a film numbered 0 and a three-part finale, as Battlestar Galactica's season 4 does`() {
        val text = """
            == Specials ==
            {{Episode list |RTitle=''Razor'' |OriginalAirDate={{Start date|2007|11|24}} |ShortSummary=The list's own words.}}
            == Season 4 ==
            {{Episode list |NumParts=2 |EpisodeNumber_1=54 |EpisodeNumber_2=55 |EpisodeNumber2_1=0 |EpisodeNumber2_2=0 |RTitle=''Razor'' |OriginalAirDate={{Start date|2007|11|24}} |ShortSummary=The season's words.}}
            {{Episode list |EpisodeNumber=56 |EpisodeNumber2=1 |Title=Opening |OriginalAirDate={{Start date|2008|4|4}}}}
            {{Episode list |EpisodeNumber=57 |EpisodeNumber2=2 |Title=Daybreak (Part 1) |OriginalAirDate={{Start date|2009|3|13}} |ShortSummary=Flashbacks.}}
            {{Episode list |NumParts=2 |EpisodeNumber_1=58 |EpisodeNumber_2=59 |EpisodeNumber2_1=3 |EpisodeNumber2_2=4 |Title_1=Daybreak (Part 2) |Title_2=Daybreak (Part 3) |OriginalAirDate={{Start date|2009|3|20}} |OriginalAirDate_2={{Start date|2009|3|21}} |ShortSummary=The final battle.}}
        """.trimIndent()
        val problems = mutableListOf<String>()
        val specials = mutableListOf<WpEpisode>()
        val season = checkedSeasons(parseEpisodeList(text), problems, specials).getValue(4)
        assertEquals(listOf("Opening", "Daybreak (Part 1)", "Daybreak (Part 2)", "Daybreak (Part 3)"), season.map { it.title })
        assertEquals(listOf("2008-04-04", "2009-03-13", "2009-03-20", "2009-03-21"), season.map { it.aired }, "a part's own date, else the row's")
        assertEquals("The final battle.", season.last().summary)
        assertEquals(listOf("Razor"), specials.map { it.title }, "the film once, though listed twice and in two parts")
        assertEquals("The list's own words.", specials.single().summary)
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `a whole season under a heading without a number isn't taken for specials`() {
        val text = "== Season 1 ==\n" + row(1, 1, "A") + "\n== The Return ==\n" + (2..7).joinToString("\n") { row(it, null, "R$it") }
        val problems = mutableListOf<String>()
        val specials = mutableListOf<WpEpisode>()
        checkedSeasons(parseEpisodeList(text), problems, specials)
        assertEquals(emptyList(), specials)
        assertEquals(1, problems.size)
    }

    @Test
    fun `specials are placed among the regular episodes by air date`() {
        val seasons = mapOf(
            1 to listOf("2004-10-18", "2004-10-25", "2004-11-01"),
            2 to listOf("2005-07-15", null, "2005-07-29"),
        )
        assertEquals(SpecialPlacement(airsBeforeSeason = 1, airsBeforeEpisode = 1), placeSpecial("2003-12-08", seasons), "a pilot before the first season")
        assertEquals(SpecialPlacement(airsBeforeSeason = 1, airsBeforeEpisode = 3), placeSpecial("2004-10-28", seasons), "mid-season")
        assertEquals(SpecialPlacement(airsAfterSeason = 1), placeSpecial("2005-01-01", seasons), "between seasons")
        assertEquals(SpecialPlacement(airsBeforeSeason = 2, airsBeforeEpisode = 3), placeSpecial("2005-07-20", seasons), "an undated episode keeps its place")
        assertEquals(SpecialPlacement(airsAfterSeason = 2), placeSpecial("2009-10-27", seasons), "after the last season")
        assertNull(placeSpecial(null, seasons))
        assertEquals(listOf("b", "a", "c"), inAiredOrder(listOf("a" to "2005", "c" to null, "b" to "2004")) { it.second }.map { it.first })
    }

    @Test
    fun `finds transcluded season pages`() {
        val text = "=== Season 1 ===\n{{:Example (season 1)}}\n=== Season 2 ===\n{{#section-h:Example_(season 2)|Episodes}}"
        assertEquals(listOf("Season 1" to "Example (season 1)", "Season 2" to "Example (season 2)"), transcludedPages(text))
    }

    @Test
    fun `dates and season numbers`() {
        assertEquals("2019-03-02", startDate("{{Start date|2019|3|2}}"))
        assertNull(startDate("{{Start date|2019|3}}"))
        assertNull(startDate("March 2019"))
        assertEquals(3, seasonNumber("Series 3 (2021–22)"))
        assertEquals(0, seasonNumber("Specials"))
        assertEquals(0, seasonNumber("Webisodes (2006–09)"))
        assertEquals(0, seasonNumber("Television films"))
        assertNull(seasonNumber("Razor (2007)"))
        assertNull(seasonNumber("Episodes"))
    }
}

class SuggestTest {
    @Test
    fun `series are sorted by their genres`() {
        assertEquals(SeriesGroup.FOCUS, seriesGroup(listOf("science fiction television series", "drama television series")))
        assertEquals(SeriesGroup.FOCUS, seriesGroup(listOf("comedy drama")))
        assertEquals(SeriesGroup.SCRIPTED, seriesGroup(listOf("sitcom")))
        assertEquals(SeriesGroup.SCRIPTED, seriesGroup(listOf("animated sitcom", "satire")))
        assertEquals(SeriesGroup.REALITY, seriesGroup(listOf("reality television", "game show")))
        assertEquals(SeriesGroup.REALITY, seriesGroup(listOf("reality competition", "drama")))
        assertEquals(SeriesGroup.OTHER, seriesGroup(listOf("talk show")))
        assertEquals(SeriesGroup.OTHER, seriesGroup(listOf("documentary television series")))
        assertEquals(SeriesGroup.FOCUS, seriesGroup(listOf("documentary", "historical drama")))
        assertEquals(SeriesGroup.SCRIPTED, seriesGroup(listOf("children's television series", "adventure television series")))
        assertEquals(SeriesGroup.SCRIPTED, seriesGroup(listOf("sitcom", "science fiction television series")))
        assertEquals(SeriesGroup.UNKNOWN, seriesGroup(emptyList()))
    }
}
