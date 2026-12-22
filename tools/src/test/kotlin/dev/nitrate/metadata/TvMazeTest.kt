package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Episodes and summaries from TVmaze. */
class TvMazeTest {
    private val record = EntrySource(TVMAZE, "4321", "2026-12-12")

    private fun ep(id: Long, season: Int, number: Int?, name: String, airdate: String, summary: String? = "<p>Something <b>happens</b> on the island that night.</p>", type: String = "regular") =
        TvMazeEpisode(id, name, season, number, type, airdate, 45, summary)

    private val list = listOf(
        ep(1, 1, 1, "Arrival", "2019-03-01"),
        ep(2, 1, 2, "Episode 2", "2019-03-08"),
        ep(3, 2, 1, "Return", "2020-04-10"),
        ep(4, 1, null, "Winter Night", "2019-12-24", type = "significant_special"),
        ep(5, 1, null, "Making Of", "2019-12-30", type = "insignificant_special"),
    )

    @Test
    fun `a series with no episodes gets TVmaze's, in seasons, and still validates`() {
        val empty = EXAMPLE_SERIES.copy(episodes = emptyList(), orderings = emptyMap(), editions = emptyMap())
        var n = 0
        val built = episodesFromTvMaze(empty, list, record) { "ep-tvmaze0${n++}" }!!
        val aired = built.orderings.getValue("aired")
        assertEquals(listOf(0, 1, 2), aired.seasons.map { it.number })
        assertEquals(4, built.episodes.size) // the minor special is left out
        assertEquals(mapOf("en" to "Arrival"), built.episodes[0].title)
        assertEquals("Something happens on the island that night.", built.episodes[0].overview["en"])
        assertTrue(built.episodes[1].title.isEmpty()) // "Episode 2" is a placeholder
        assertEquals(SpecialKind.SPECIAL, built.episodes.last().kind)
        assertEquals(Provenance(TVMAZE), built.provenance["orderings.aired"])
        val problems = validate(repo(series = listOf(built))).problems.map { it.message }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `summaries go only where the number and the date or title agree`() {
        val s = EXAMPLE_SERIES
        val aired = s.orderings.getValue("aired")
        val first = aired.seasons.first { it.number == 1 }.episodes[0]
        val second = aired.seasons.first { it.number == 1 }.episodes[1]
        val bare = s.copy(episodes = s.episodes.map { it.copy(overview = emptyMap(), provenance = it.provenance - "overview.en") })
        val firstAired = bare.episodes.first { it.id == first }.aired
        val listed = listOf(
            ep(1, 1, 1, "Something else", firstAired!!),          // same date: matched
            ep(2, 1, 2, "Not the title", "1999-01-01"),          // neither agrees: left alone
        )
        val (updated, count) = summariesFromTvMaze(bare, listed, record)
        assertEquals(1, count)
        assertEquals("Something happens on the island that night.", updated.episodes.first { it.id == first }.overview["en"])
        assertTrue("en" !in updated.episodes.first { it.id == second }.overview)
        assertEquals(emptyList(), validate(repo(series = listOf(updated))).problems.map { it.message })
    }

    @Test
    fun `summaries are plain text and placeholder titles are dropped`() {
        assertEquals("The keepers argue. Tom & Ada make up.", tvMazeText("<p>The keepers argue.</p><p>Tom &amp; Ada <i>make up</i>.</p>"))
        assertNull(tvMazeText("<p>Short.</p>"))
        assertNull(tvMazeText("<p>See it at https://example.org tonight, everyone.</p>"))
        assertNull(tvMazeTitle("Episode 12"))
        assertNull(tvMazeTitle("Capítulo 3"))
        assertEquals("Winter Is Coming", tvMazeTitle("Winter Is Coming"))
    }

    @Test
    fun `a show's language and first day are read, and the hand-made links to shows`() {
        assertEquals(TvMazeShow("ja", "2019-02-01"), tvMazeShow("""{"id":5,"language":"Japanese","premiered":"2019-02-01"}"""))
        assertEquals(TvMazeShow(null, null), tvMazeShow("""{"id":5,"language":null,"premiered":""}"""))
        assertEquals(mapOf("Q1" to "72"), tvMazeIds("# about\nseries Q1  72  # Lamp Post\nseries Q2\n"))
    }
}
