package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

// A made-up series, film and cast.
private const val SERIES = "tv-3k9x2m7q"
private const val MOVIE = "mv-8f2h4j6k"
private const val ALICE = "pp-a1b2c3d4"
private const val BRUNO = "pp-e5f6g7h8"
private const val E1 = "ep-00000001"
private const val E2 = "ep-00000002"
private const val E3 = "ep-00000003"
private const val E4 = "ep-00000004"
private const val SPECIAL = "ep-0000000s"

private val genres = listOf(Genre("drama", mapOf("en" to "Drama")), Genre("mystery", mapOf("en" to "Mystery")))

private val series = Series(
    id = SERIES,
    title = mapOf("en" to "The Lighthouse Keepers", "fr" to "Les Gardiens du phare"),
    originalLanguage = "en",
    aliases = listOf(Alias("en", "Lighthouse Keepers")),
    overview = mapOf("en" to "Two keepers on a remote island."),
    status = SeriesStatus.ENDED,
    firstAired = "2019-03-01",
    lastAired = "2020-04-10",
    countries = listOf("GB"),
    networks = listOf("Example One"),
    genres = listOf("drama", "mystery"),
    runtimeMinutes = 45,
    contentRatings = mapOf("GB" to "15"),
    externalIds = mapOf("tvdb" to "999001", "imdb" to "tt9990001"),
    credits = listOf(Credit(ALICE, Role.ACTOR, "Maud"), Credit(BRUNO, Role.CREATOR)),
    episodes = listOf(
        Episode(E1, title = mapOf("en" to "Arrival"), aired = "2019-03-01"),
        Episode(E2, title = mapOf("en" to "Fog"), aired = "2019-03-08", credits = listOf(Credit(BRUNO, Role.GUEST_STAR, "The Pilot"))),
        Episode(E3, title = mapOf("en" to "Return"), aired = "2020-04-03"),
        Episode(E4, title = mapOf("en" to "Light"), aired = "2020-04-10"),
        Episode(SPECIAL, title = mapOf("en" to "Winter Night"), aired = "2019-12-24"),
    ),
    orderings = mapOf(
        "aired" to Ordering(
            seasons = listOf(
                Season(0, name = mapOf("en" to "Specials"), episodes = listOf(SPECIAL)),
                Season(1, episodes = listOf(E1, E2)),
                Season(2, episodes = listOf(E3, E4)),
            ),
            specials = mapOf(SPECIAL to SpecialPlacement(airsBeforeSeason = 2, airsBeforeEpisode = 1)),
        ),
        "dvd" to Ordering(seasons = listOf(Season(1, episodes = listOf(E1, E2, E3, E4)))),
        "absolute" to Ordering(seasons = listOf(Season(1, episodes = listOf(E1, E2, E3, E4)))),
    ),
)

private val movie = Movie(
    id = MOVIE,
    title = mapOf("en" to "The Lighthouse Keepers: The Film"),
    originalLanguage = "en",
    tagline = mapOf("en" to "One more night."),
    releaseDates = listOf(ReleaseDate("GB", "2021-10-01", ReleaseType.THEATRICAL)),
    runtimeMinutes = 104,
    genres = listOf("drama"),
    externalIds = mapOf("tmdb" to "999002"),
    credits = listOf(Credit(ALICE, Role.ACTOR, "Maud"), Credit(BRUNO, Role.DIRECTOR)),
)

private val alice = Person(ALICE, name = mapOf("en" to "Alice Example"), birthDate = "1980-05")
private val bruno = Person(BRUNO, name = mapOf("en" to "Bruno Sample"), birthDate = "1971-02-11", externalIds = mapOf("imdb" to "nm9990001"))

class ValidatorTest {
    private fun repo(
        series: List<Series> = listOf(dev.nitrate.metadata.series),
        movies: List<Movie> = listOf(movie),
        people: List<Person> = listOf(alice, bruno),
    ): Path {
        val root = Files.createTempDirectory("nmdb")
        write(root, "genres.json", ListSerializer(Genre.serializer()), genres)
        series.forEach { write(root, pathFor(it.id), Series.serializer(), it) }
        movies.forEach { write(root, pathFor(it.id), Movie.serializer(), it) }
        people.forEach { write(root, pathFor(it.id), Person.serializer(), it) }
        return root
    }

    private fun <T> write(root: Path, relative: String, serializer: KSerializer<T>, value: T) {
        val path = root.resolve("data").resolve(relative)
        path.parent.createDirectories()
        path.writeText(canonical(serializer, value))
    }

    private fun problems(root: Path) = validate(root).problems.map { it.message }

    private fun assertProblem(root: Path, fragment: String) {
        val found = problems(root)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private fun withOrdering(name: String, ordering: Ordering) = series.copy(orderings = series.orderings + (name to ordering))

    @Test
    fun `the example is valid`() {
        assertEquals(emptyList(), problems(repo()))
        val db = validate(repo()).database
        assertEquals(1, db.series.size)
        assertEquals(5, db.series.getValue(SERIES).episodes.size)
    }

    @Test
    fun `files must be in canonical form`() {
        val root = repo()
        val path = root.resolve("data").resolve(pathFor(ALICE))
        path.writeText("""{"id": "$ALICE", "name": {"en": "Alice Example"}, "birth_date": "1980-05"}""")
        assertProblem(root, "not in canonical form")
    }

    @Test
    fun `unknown fields are rejected`() {
        val root = repo()
        root.resolve("data").resolve(pathFor(ALICE)).writeText("{\n  \"id\": \"$ALICE\",\n  \"nmae\": {}\n}\n")
        assertProblem(root, "can't read")
    }

    @Test
    fun `files must be where their id says`() {
        val root = repo(people = listOf(alice))
        write(root, "people/zz/$BRUNO.json", Person.serializer(), bruno)
        assertProblem(root, "belongs in data/people/e5/$BRUNO.json")
    }

    @Test
    fun `ids and external ids are unique`() {
        val copy = bruno.copy(id = "pp-zzzzzzzz")
        assertProblem(repo(people = listOf(alice, bruno, copy)), "nm9990001 is already used")
        val sameEpisode = movie.copy(id = "mv-11111111", externalIds = emptyMap())
        val twin = series.copy(id = "tv-22222222", externalIds = emptyMap())
        assertProblem(repo(series = listOf(series, twin), movies = listOf(movie, sameEpisode)), "id $E1: already used")
    }

    @Test
    fun `credits need people that exist`() {
        assertProblem(repo(people = listOf(alice)), "no person $BRUNO")
    }

    @Test
    fun `guest stars belong on episodes and only actors play characters`() {
        assertProblem(repo(series = listOf(series.copy(credits = listOf(Credit(ALICE, Role.GUEST_STAR))))), "guest stars are credited on episodes")
        assertProblem(repo(series = listOf(series.copy(credits = listOf(Credit(BRUNO, Role.CREATOR, "Maud"))))), "only actors and guest stars")
    }

    @Test
    fun `every episode needs a place in the aired order`() {
        val aired = series.orderings.getValue("aired")
        val missing = aired.copy(seasons = aired.seasons.map { if (it.number == 2) it.copy(episodes = listOf(E3)) else it })
        assertProblem(repo(series = listOf(withOrdering("aired", missing))), "episode $E4 is missing")
        assertProblem(repo(series = listOf(series.copy(orderings = series.orderings - "aired"))), "needs aired")
    }

    @Test
    fun `an episode appears once per ordering, and only this series' episodes`() {
        val twice = Ordering(seasons = listOf(Season(1, episodes = listOf(E1, E2)), Season(2, episodes = listOf(E2, E3, E4))))
        assertProblem(repo(series = listOf(withOrdering("dvd", twice))), "episode $E2 is already in season 1")
        val stranger = Ordering(seasons = listOf(Season(1, episodes = listOf(E1, "ep-99999999"))))
        assertProblem(repo(series = listOf(withOrdering("dvd", stranger))), "no episode ep-99999999")
    }

    @Test
    fun `orderings have known names and absolute has one season`() {
        assertProblem(repo(series = listOf(withOrdering("production", Ordering(listOf(Season(1, episodes = listOf(E1))))))), "unknown ordering")
        val split = Ordering(seasons = listOf(Season(1, episodes = listOf(E1, E2)), Season(2, episodes = listOf(E3, E4))))
        assertProblem(repo(series = listOf(withOrdering("absolute", split))), "single season")
    }

    @Test
    fun `specials are placed against seasons and episodes that exist`() {
        val aired = series.orderings.getValue("aired")
        fun placed(p: SpecialPlacement) = repo(series = listOf(withOrdering("aired", aired.copy(specials = mapOf(SPECIAL to p)))))
        assertProblem(placed(SpecialPlacement(airsBeforeSeason = 2, airsBeforeEpisode = 3)), "season 2 has no episode 3")
        assertProblem(placed(SpecialPlacement(airsBeforeSeason = 5)), "no season 5")
        assertProblem(placed(SpecialPlacement(airsAfterSeason = 2, airsBeforeSeason = 2)), "not both")
        assertProblem(placed(SpecialPlacement(airsBeforeEpisode = 1)), "needs airs_before_season")
        assertProblem(placed(SpecialPlacement()), "needs airs_before_season or airs_after_season")
        assertEquals(emptyList(), problems(placed(SpecialPlacement(airsAfterSeason = 2))))
        val regular = aired.copy(specials = mapOf(E1 to SpecialPlacement(airsAfterSeason = 2)))
        assertProblem(repo(series = listOf(withOrdering("aired", regular))), "only season 0 episodes")
    }

    @Test
    fun `fields are checked`() {
        val bad = series.copy(
            title = mapOf("fr" to "Les Gardiens du phare", "english" to " Padded "),
            countries = listOf("GBR"),
            genres = listOf("drama", "cooking"),
            firstAired = "2019-02-30",
            externalIds = mapOf("imdb" to "nm9990001", "netflix" to "1"),
        )
        val found = problems(repo(series = listOf(bad)))
        listOf(
            "title: needs the original language (en)",
            "title.english: not a language tag",
            "title.english: starts or ends with spaces",
            "countries GBR: not a country code",
            "unknown genre cooking",
            "first_aired: not a date",
            "imdb: nm9990001 doesn't look like a imdb id",
            "netflix: not an id source",
        ).forEach { fragment -> assertTrue(found.any { fragment in it }, "expected \"$fragment\" in $found") }
    }

    @Test
    fun `people may have partial dates`() {
        assertEquals(emptyList(), problems(repo(people = listOf(alice.copy(birthDate = "1980", deathDate = "2040-01"), bruno))))
        assertProblem(repo(people = listOf(alice.copy(birthDate = "1980-13"), bruno)), "no month 13")
        assertProblem(repo(people = listOf(alice.copy(birthDate = "1980-05-01", deathDate = "1979"), bruno)), "before birth_date")
    }

    @Test
    fun `stray files are reported`() {
        val root = repo()
        root.resolve("data/notes.txt").writeText("hello")
        assertProblem(root, "unexpected file")
    }

    @Test
    fun `new ids have the right shape and path`() {
        repeat(100) {
            val id = newId(Kind.SERIES)
            assertTrue(isId(id, Kind.SERIES), id)
            assertEquals("series/${id.substring(3, 5)}/$id.json", pathFor(id))
        }
    }
}
