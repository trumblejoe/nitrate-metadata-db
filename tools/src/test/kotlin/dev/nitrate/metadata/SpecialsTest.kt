package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Specials: webisode installments, kinds, links, and the rules for kinds and parts. */
class SpecialsTest {
    @Test
    fun `reads a webisode series' installments, numbered or titled, with their descriptions`() {
        // Laid out as Battlestar Galactica: The Resistance and Razor Flashbacks are.
        val resistance = """
            == Plot ==
            Text.
            == Webisodes ==
            {| class="wikitable"
            ! Title !! Release date
            |-
            ! scope="row" | Webisode 1
            | September 5, 2006
            |-
            | colspan="2" | Tigh rallies the resistance.
            |-
            ! scope="row" | Webisode 2
            | {{Start date|2006|9|7}}
            |}
            == Cast ==
            {| class="wikitable"
            ! Actor !! Role
            |-
            | Someone || Tigh
            |}
        """.trimIndent()
        val parts = parseInstallments(resistance)
        assertEquals(listOf("Webisode 1", "Webisode 2"), parts.map { it.title })
        assertEquals(listOf("2006-09-05", "2006-09-07"), parts.map { it.aired })
        assertEquals("Tigh rallies the resistance.", parts.first().summary)
        assertNull(parts.last().summary)
        assertTrue(parts.all { it.kind == SpecialKind.WEBISODE })

        val flashbacks = """
            == Webisodes ==
            {| class="wikitable"
            |-
            ! Title !! Directed by !! Written by !! Release date
            |-
            | "Day 4,571" || Wayne Rose || Michael Taylor || October 5, 2007
            |-
            | "The Hangar" || Wayne Rose || Michael Taylor || 12 October 2007
            |}
        """.trimIndent()
        assertEquals(listOf("Day 4,571" to "2007-10-05", "The Hangar" to "2007-10-12"), parseInstallments(flashbacks).map { it.title to it.aired })
    }

    @Test
    fun `a table not about installments, or without a title and a date, isn't read`() {
        assertEquals(emptyList(), parseInstallments("== Reception ==\n{| class=\"wikitable\"\n! Title !! Release date\n|-\n| A || May 1, 2001\n|}"))
        assertEquals(emptyList(), parseInstallments("== Episodes ==\n{| class=\"wikitable\"\n! Title !! Viewers\n|-\n| A || 1.2\n|}"))
    }

    @Test
    fun `kinds come from headings and titles`() {
        assertEquals(SpecialKind.WEBISODE, specialKind("Webisodes (2006–09)"))
        assertEquals(SpecialKind.WEBISODE, specialKind("Minisodes"))
        assertEquals(SpecialKind.FILM, specialKind("Television films"))
        assertEquals(SpecialKind.RECAP, specialKind("The Story So Far"))
        assertEquals(SpecialKind.BEHIND_THE_SCENES, specialKind("Behind the scenes"))
        assertEquals(SpecialKind.DELETED_SCENES, specialKind("Deleted scenes"))
        assertEquals(SpecialKind.EXTENDED, specialKind("Pegasus (extended version)"))
        assertEquals(SpecialKind.SPECIAL, specialKind("Specials (2008–2010)"))
        assertEquals(SpecialKind.SPECIAL, specialKind("Miniseries (2003)"))
        assertNull(specialKind("Razor", fallback = null))
        assertEquals("Battlestar Galactica: Razor", firstLink("''[[Battlestar Galactica: Razor|Razor]]''"))
        assertNull(firstLink("Plain title"))
    }

    @Test
    fun `specials' kinds come along from the list`() {
        val text = "== Season 1 ==\n{{Episode list |EpisodeNumber=1 |EpisodeNumber2=1 |Title=A}}\n== Webisodes ==\n{{Episode list |RTitle=''[[Example: The Resistance|The Resistance]]'' |OriginalAirDate={{Start date|2006|9|5}}}}"
        val specials = mutableListOf<WpEpisode>()
        checkedSeasons(parseEpisodeList(text), mutableListOf(), specials)
        assertEquals(SpecialKind.WEBISODE, specials.single().kind)
        assertEquals("Example: The Resistance", specials.single().link)
    }

    @Test
    fun `an extended version names the episode it's a cut of, by title`() {
        fun ep(id: String, title: String, kind: SpecialKind? = null) = Episode(id, title = mapOf("en" to title), kind = kind)
        val episodes = listOf(
            ep("ep-1", "Pegasus"),
            ep("ep-2", "Pegasus (Extended Version)", SpecialKind.EXTENDED),
            ep("ep-3", "Razor"),
            ep("ep-4", "Razor – Unrated Director's Cut", SpecialKind.EXTENDED),
            ep("ep-5", "Lost Planet (Extended)", SpecialKind.EXTENDED),
            ep("ep-6", "Pegasus (Uncut)", SpecialKind.SPECIAL),
        )
        val cuts = episodes.map(withCuts(episodes, setOf("ep-2", "ep-3", "ep-4", "ep-5", "ep-6"), "en"))
        assertEquals(listOf(null, "ep-1", null, "ep-3", null, null), cuts.map { it.cutOf })
        assertEquals("wikipedia:en", cuts[1].provenance["cut_of"]?.source)
        val twoPegasus = episodes + ep("ep-7", "Pegasus")
        assertNull(twoPegasus.map(withCuts(twoPegasus, setOf("ep-2"), "en"))[1].cutOf, "no guess when two episodes share the title")
    }
}
