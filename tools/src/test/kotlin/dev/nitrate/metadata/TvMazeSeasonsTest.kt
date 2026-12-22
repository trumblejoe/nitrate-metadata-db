package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Missing seasons and episodes from TVmaze, and series that take TVmaze's numbering. All made up. */
class TvMazeSeasonsTest {
    private val record = EntrySource(TVMAZE, "4321", "2026-12-12")
    private val wp = Provenance("wikipedia:en")
    private var n = 0
    private val ids = { "ep-tvmaz%03d".format(n++) }

    private fun tm(id: Long, season: Int, number: Int?, name: String, airdate: String?, type: String = "regular") =
        TvMazeEpisode(id, name, season, number, type, airdate, 45, null)

    private fun ep(id: String, title: String?, aired: String?) = Episode(
        id = id, title = title?.let { mapOf("en" to it) }.orEmpty(), aired = aired, sources = listOf(EntrySource("wikipedia:en", "List", "2026-12-01")),
        provenance = buildMap { if (title != null) put("title.en", wp); if (aired != null) put("aired", wp) },
    )

    private fun series(vararg seasons: Pair<Int, List<Episode>>) = EXAMPLE_SERIES.copy(
        editions = emptyMap(),
        episodes = seasons.flatMap { it.second },
        orderings = mapOf("aired" to Ordering(OrderingType.AIRED, seasons = seasons.map { (s, list) -> Season(s, episodes = list.map { it.id }) })),
        sources = (EXAMPLE_SERIES.sources + EntrySource("wikipedia:en", "List", "2026-12-01")).distinctBy { it.source to it.id },
        provenance = EXAMPLE_SERIES.provenance.filterKeys { !it.startsWith("orderings.") } + ("orderings.aired" to wp),
    )

    private fun Series.season(number: Int, key: String = "aired") = orderings.getValue(key).seasons.first { it.number == number }.episodes
    private fun Series.assertValid() = assertEquals(emptyList(), validate(repo(series = listOf(this))).problems.map { it.message })

    private val one = listOf(ep("ep-aaaaaaa1", "Harbour", "2019-01-01"), ep("ep-aaaaaaa2", "Lantern", "2019-01-08"))
    private val oneListed = listOf(tm(1, 1, 1, "Harbour", "2019-01-01"), tm(2, 1, 2, "Lantern", "2019-01-08"))

    @Test
    fun `a missing season and a season's missing end come from TVmaze`() {
        val s = series(1 to one, 3 to listOf(ep("ep-ccccccc1", "Tide", "2021-01-01")))
        val listed = oneListed + tm(3, 2, 1, "Fog", "2020-01-01") + tm(4, 2, 2, "Bell", "2020-01-08") + tm(5, 3, 1, "Tide", "2021-01-01") + tm(6, 3, 2, "Keel", "2021-01-08") + tm(7, 3, 3, "Undated", null)
        val done = completedFromTvMaze(s, null, listed, record, ids = ids)
        assertEquals(listOf(1, 2, 3), done.orderings.getValue("aired").seasons.map { it.number })
        assertEquals(one.map { it.id }, done.season(1))
        assertEquals(2, done.season(2).size)
        assertEquals("ep-ccccccc1", done.season(3).first())
        assertEquals(2, done.season(3).size) // the undated one waits
        done.assertValid()
        // Done again, or when TVmaze can't be read, it's the same, with the same ids.
        assertEquals(done, completedFromTvMaze(s, done, listed, record, ids = ids))
        assertEquals(done.season(2) + done.season(3), completedFromTvMaze(s, done, null, record, ids = ids).let { it.season(2) + it.season(3) })
        assertSame(done, completedFromTvMaze(done, done, listed, record, ids = ids))
    }

    @Test
    fun `episodes kept without the ones between them move to their own numbers`() {
        val s = series(1 to listOf(one[1]))
        val done = completedFromTvMaze(s, null, oneListed, record, ids = ids)
        assertEquals("ep-aaaaaaa2", done.season(1)[1])
        done.assertValid()
    }

    @Test
    fun `nothing is added where the lists split the seasons differently`() {
        // TVmaze has our season 2 as the end of season 1, and a season 3 whose dates come before ours.
        val s = series(1 to one, 2 to listOf(ep("ep-bbbbbbb1", "Fog", "2020-01-01")))
        assertSame(s, completedFromTvMaze(s, null, oneListed + tm(3, 1, 3, "Fog", "2020-01-01"), record, ids = ids))
        assertSame(s, completedFromTvMaze(s, null, oneListed + tm(3, 3, 1, "Early", "2018-01-01"), record, ids = ids))
        // An episode of ours TVmaze doesn't have (one it counts as two).
        val split = series(1 to one + ep("ep-aaaaaaa3", "Lantern", "2019-01-08"))
        assertSame(split, completedFromTvMaze(split, null, oneListed + tm(3, 1, 3, "Fog", "2019-01-15") + tm(4, 1, 4, "Bell", "2019-01-22"), record, ids = ids))
    }

    @Test
    fun `a season numbered by a contributor is left alone`() {
        val s = series(1 to listOf(one[0])).let { it.copy(provenance = it.provenance - "orderings.aired") }
        assertSame(s, withTvMazeSeasons(s, s, oneListed, record, byTvMaze = false) {})
        assertSame(s, withTvMazeSeasons(s, s, oneListed, record, byTvMaze = true) {})
    }

    @Test
    fun `TVmaze's numbering joins long episodes counted as two, and keeps the listed order`() {
        val pilot = listOf(ep("ep-ddddddd1", "Spark", "2018-12-20"), ep("ep-ddddddd2", "Spark", "2018-12-20"))
        val finale = listOf(ep("ep-ddddddd3", "Storm", "2019-01-15"), ep("ep-ddddddd4", "Calm", "2019-01-15"))
        val s = series(1 to pilot + one + finale)
        val listed = oneListed + tm(3, 1, 3, "Storm and Calm", "2019-01-15") + tm(9, 1, null, "Spark", "2018-12-18", "significant_special")
        val done = numberedByTvMaze(s, null, listed, record, ids)
        assertEquals(one.map { it.id }, done.season(1).take(2))
        assertEquals(3, done.season(1).size)
        assertTrue(done.season(1)[2] !in finale.map { it.id })
        assertEquals(1, done.season(0).size)
        assertEquals((pilot + one + finale).map { it.id }, done.season(1, LISTED_ORDERING))
        assertEquals(TVMAZE, done.provenance["orderings.aired"]?.source)
        done.assertValid()
        assertEquals(done, numberedByTvMaze(s, done, listed, record, ids))
        assertEquals(done.orderings, numberedByTvMaze(s, done, null, record, ids).orderings)
    }

    @Test
    fun `a story's parts are episodes of their own`() {
        val s = series(1 to listOf(ep("ep-eeeeeee1", "The Trap", "2019-01-01"), ep("ep-eeeeeee2", "The Key", "2019-01-08")))
        val listed = listOf(tm(1, 1, 1, "The Trap (1)", "2019-01-01"), tm(2, 1, 2, "The Trap (2)", "2019-01-02"), tm(3, 1, 3, "The Key (1)", "2019-01-08"), tm(4, 1, 4, "The Key (2)", "2019-01-09"))
        assertNull(placesOnTvMaze(s.episodes, listed))
        val done = numberedByTvMaze(s, null, listed, record, ids)
        assertEquals(4, done.season(1).size)
        assertTrue(done.season(1).none { it.startsWith("ep-eeeeeee") })
        assertEquals(2, done.season(1, LISTED_ORDERING).size)
        done.assertValid()
        assertNotNull(done.provenance["orderings.$LISTED_ORDERING"])
    }

    @Test
    fun `a part's number may be written differently`() {
        assertEquals("thetrap" to 2, titleAndPart("The Trap (2)"))
        assertEquals("thetrap" to 2, titleAndPart("The Trap, Part Two"))
        assertEquals("thetrap" to 2, titleAndPart("The Trap: Part II"))
        assertEquals("thetrap" to null, titleAndPart("The Trap"))
        assertEquals("apart" to null, titleAndPart("Apart"))
        val s = series(1 to listOf(ep("ep-eeeeeee1", "The Trap: Part I", "2019-01-01"), ep("ep-eeeeeee2", "The Trap: Part II", "2019-01-01")))
        val listed = listOf(tm(1, 1, 1, "The Trap (1)", "2019-01-01"), tm(2, 1, 2, "The Trap (2)", "2019-01-01"), tm(3, 1, 3, "The Key", "2019-01-08"))
        assertEquals(s.season(1), completedFromTvMaze(s, null, listed, record, ids = ids).season(1).take(2))
        // Or left off, on both parts or only the first.
        for (titles in listOf("The Trap" to "The Trap", "The Trap" to "The Trap, part 2")) {
            assertEquals(listOf(0, 1), placesOnTvMaze(listOf(ep("ep-eeeeeee1", titles.first, "2019-01-01"), ep("ep-eeeeeee2", titles.second, "2019-01-01")), listed))
        }
    }

    @Test
    fun `an episode imported again is found by title, then place, then date`() {
        val there = listOf(ep("ep-aaaaaaa1", "Trap", "2019-01-01"), ep("ep-aaaaaaa2", "Trap", "2019-01-01"), ep("ep-aaaaaaa3", "Key", "2019-01-08"))
        assertEquals("ep-aaaaaaa3", likeRow("Key", "2019-02-02", there, "ep-aaaaaaa1"))
        assertEquals("ep-aaaaaaa2", likeRow("Trap", "2019-01-01", there, "ep-aaaaaaa2")) // two alike: the place decides
        assertEquals("ep-aaaaaaa3", likeRow("Renamed", "2019-01-08", there, "ep-aaaaaaa1"))
        assertNull(likeRow("New", "2020-01-01", there, "ep-aaaaaaa1"))
    }

    @Test
    fun `a season numbered as planned is put in the order it aired when TVmaze agrees`() {
        val planned = listOf(ep("ep-aaaaaaa1", "Harbour", "2019-01-01"), ep("ep-aaaaaaa2", "Lantern", "2019-01-15"), ep("ep-aaaaaaa3", "Compass", "2019-01-08"))
        val shown = listOf(tm(1, 1, 1, "Harbour", "2019-01-01"), tm(3, 1, 2, "Compass", "2019-01-08"), tm(2, 1, 3, "Lantern", "2019-01-15"))
        val s = series(1 to planned)
        val done = inAiredOrder(s, null, shown, record)
        assertEquals(listOf("ep-aaaaaaa1", "ep-aaaaaaa3", "ep-aaaaaaa2"), done.season(1))
        assertEquals(s.episodes, done.episodes)
        done.assertValid()
        assertSame(done, inAiredOrder(done, done, shown, record))
        assertEquals(done.season(1), inAiredOrder(s, done, null, record).season(1)) // TVmaze can't be read: stays settled
        // Imported again, each row keeps its episode's id rather than its old place's.
        assertEquals(planned.map { it.id }, movedRows(planned.map { it.title["en"] }, done.season(1).map { id -> done.episodes.first { it.id == id } }))
        assertNull(movedRows(listOf("Harbour", "Lantern", "Other"), planned))
        assertNull(movedRows(planned.map { it.title["en"] }, planned))
    }

    @Test
    fun `dates out of order are left alone when TVmaze doesn't confirm them`() {
        val s = series(1 to listOf(ep("ep-aaaaaaa1", "Harbour", "2029-01-01"), ep("ep-aaaaaaa2", "Lantern", "2019-01-08"))) // a mistyped year
        val notes = mutableListOf<String>()
        assertSame(s, inAiredOrder(s, null, oneListed, record) { notes += it })
        assertEquals(1, notes.size)
        assertSame(s, inAiredOrder(s, null, null, record))
    }

    @Test
    fun `an episode list from other years is another series'`() {
        assertTrue(isAnotherSeries("1996-09-08", null, listOf("1978-03-10", null, "1982-05-12")))
        assertEquals(false, isAnotherSeries("1996-09-08", null, listOf("1996-09-08", "1997-11-23")))
        assertTrue(isAnotherSeries("1978-09-17", "1979-04-29", listOf("2004-10-18")))
        assertEquals(false, isAnotherSeries("2000-08-14", null, listOf("2003-01-01"))) // only its beginning is missing
        assertEquals(false, isAnotherSeries(null, null, listOf("1978-03-10")))
        assertEquals(false, isAnotherSeries("1996-09-08", null, listOf(null)))
    }

    @Test
    fun `a series can end where its revival has an entry of its own`() {
        assertEquals(mapOf("Q1" to "1996-12-31"), seriesEnds("# about\nseries Q1  1996-12-31  # Lamp Post\nseries Q2\n"))
        val seasons = mapOf(1 to listOf("1963-11-23", null), 2 to listOf(null), 27 to listOf("2005-03-26"))
        assertEquals(setOf(1, 2), seasonsUntil("1996-12-31", seasons) { it }.keys)
        assertEquals(seasons, seasonsUntil(null, seasons) { it })
        assertEquals(setOf(1, 2), seasonsUntil("1996-12-31", seasons + (28 to listOf(null))) { it }.keys)
    }

    @Test
    fun `specials come from TVmaze when there are none`() {
        val s = series(1 to one)
        val listed = oneListed + tm(8, 1, null, "Winter Night", "2019-12-25", "significant_special") + tm(9, 1, null, "Lantern", "2019-01-08", "significant_special") +
            tm(10, 1, null, "Making of", "2019-02-01", "insignificant_special") + tm(11, 1, null, "Short", "2019-01-05", "significant_special").copy(runtime = 4)
        val done = withTvMazeSpecials(s, null, listed, record, ids)
        val specials = done.season(0).map { id -> done.episodes.first { it.id == id } }
        assertEquals(listOf("Short" to SpecialKind.WEBISODE, "Winter Night" to SpecialKind.SPECIAL), specials.map { it.title["en"] to it.kind })
        assertEquals(SpecialPlacement(airsAfterSeason = 1), done.orderings.getValue("aired").specials[specials[1].id])
        done.assertValid()
        // Again, or when TVmaze can't be read: the same, with the same ids. And its own specials stay as they are.
        assertEquals(done, withTvMazeSpecials(s, done, listed, record, ids))
        assertEquals(done.season(0), withTvMazeSpecials(s, done, null, record, ids).season(0))
        assertSame(done, withTvMazeSpecials(done, done, listed, record, ids))
    }
}
