package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Official websites, trailers, production companies, film series, people's other names and gender, episode types. */
class NewFieldsTest {
    private fun problems(root: java.nio.file.Path) = validate(root).problems.map { it.message }

    private fun assertProblem(root: java.nio.file.Path, fragment: String) {
        val found = problems(root)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private val starWars = MovieCollection(mapOf("en" to "Star Wars"), mapOf("wikidata" to "Q22092344", "tmdb" to "10"))

    @Test
    fun `the new fields are accepted when right`() {
        val root = repo(
            series = listOf(EXAMPLE_SERIES.copy(homepage = "https://www.example.org/show?id=1", studios = listOf("Example Studios"), trailers = listOf(Trailer(VideoSite.YOUTUBE, "dQw4w9WgXcQ")))),
            movies = listOf(movie.copy(homepage = "http://example.com", collection = starWars)),
            people = listOf(alice.copy(otherNames = listOf(OtherName("en", "Alice E.")), gender = Gender.NON_BINARY), bruno),
        )
        assertEquals(emptyList(), problems(root))
    }

    @Test
    fun `a homepage is a plain web address, and links stay out of everything else`() {
        fun withHomepage(url: String) = repo(series = listOf(EXAMPLE_SERIES.copy(homepage = url)))
        assertProblem(withHomepage("javascript:alert(1)"), "script address")
        assertProblem(withHomepage("ftp://example.org"), "not a web address")
        assertProblem(withHomepage("https://user:pass@example.org"), "not a web address")
        assertProblem(withHomepage("https://example.org/<script>"), "markup")
        assertProblem(withHomepage("https://example.org/" + "a".repeat(600)), "not a web address")
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(studios = listOf("https://example.org")))), "link")
    }

    @Test
    fun `trailers are YouTube ids, not links, and not repeated`() {
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(trailers = listOf(Trailer(VideoSite.YOUTUBE, "https://youtu.be/x"))))), "not a YouTube video id")
        val t = Trailer(VideoSite.YOUTUBE, "dQw4w9WgXcQ")
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(trailers = listOf(t, t)))), "listed twice")
    }

    @Test
    fun `a film series needs its Wikidata item, and every movie of it names it the same`() {
        assertProblem(repo(movies = listOf(movie.copy(collection = MovieCollection(mapOf("en" to "Star Wars"))))), "needs external_ids.wikidata")
        assertProblem(repo(movies = listOf(movie.copy(collection = starWars.copy(externalIds = mapOf("wikidata" to "Q1", "imdb" to "tt1234567"))))), "only wikidata and tmdb")
        val other = movie.copy(id = "mv-8f2h4j6m", externalIds = emptyMap(), collection = starWars.copy(name = mapOf("en" to "Star Wars saga")))
        assertProblem(repo(movies = listOf(movie.copy(collection = starWars), other)), "named differently")
    }

    @Test
    fun `other names are new names in valid languages`() {
        assertProblem(repo(people = listOf(alice.copy(otherNames = listOf(OtherName("en", "Alice Example"))), bruno)), "already the name")
        assertProblem(repo(people = listOf(alice.copy(otherNames = listOf(OtherName("en", "A"), OtherName("en", "A"))), bruno)), "listed twice")
    }

    @Test
    fun `series type comes from classes and genres`() {
        assertEquals(SeriesType.SCRIPTED, seriesType(listOf("Q5398426"), listOf("drama television series")))
        assertEquals(SeriesType.MINISERIES, seriesType(listOf("Q1259759"), listOf("historical drama")))
        assertEquals(SeriesType.REALITY, seriesType(listOf("Q5398426"), listOf("reality television", "drama")))
        assertEquals(SeriesType.GAME_SHOW, seriesType(emptyList(), listOf("game show")))
        assertEquals(SeriesType.TALK_SHOW, seriesType(emptyList(), listOf("late-night talk show")))
        assertEquals(SeriesType.DOCUMENTARY, seriesType(listOf("Q1259759"), listOf("nature documentary")))
        assertEquals(SeriesType.NEWS, seriesType(emptyList(), listOf("news program")))
        assertEquals(null, seriesType(emptyList(), emptyList()))
    }

    @Test
    fun `episode types come from where episodes fall`() {
        val seasons = listOf(
            Season(1, episodes = listOf("a1", "a2", "a3")),
            Season(2, episodes = (1..8).map { "b$it" }),
            Season(0, episodes = listOf("s1")),
        )
        // Season 2 airs weekly with a six-week break after its fourth episode.
        val aired = mapOf("b1" to "2020-01-01", "b2" to "2020-01-08", "b3" to "2020-01-15", "b4" to "2020-01-22",
            "b5" to "2020-03-04", "b6" to "2020-03-11", "b7" to "2020-03-18", "b8" to "2020-03-25")
        val ended = episodeTypes(seasons, aired, ended = true)
        assertEquals(EpisodeType.SERIES_PREMIERE, ended["a1"])
        assertEquals(EpisodeType.SEASON_FINALE, ended["a3"])
        assertEquals(EpisodeType.SEASON_PREMIERE, ended["b1"])
        assertEquals(EpisodeType.MID_SEASON_FINALE, ended["b4"])
        assertEquals(EpisodeType.SERIES_FINALE, ended["b8"])
        assertEquals(null, ended["a2"])
        assertEquals(null, ended["s1"])
        // Still running: the last season's end isn't known yet.
        assertEquals(null, episodeTypes(seasons, aired, ended = false)["b8"])
    }
}
