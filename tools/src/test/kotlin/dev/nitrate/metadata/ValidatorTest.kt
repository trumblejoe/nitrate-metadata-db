package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ValidatorTest {
    private fun problems(root: Path) = validate(root).problems.map { it.message }

    private fun assertProblem(root: Path, fragment: String) {
        val found = problems(root)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private fun withOrdering(name: String, ordering: Ordering) = EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings + (name to ordering))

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
        val twin = EXAMPLE_SERIES.copy(id = "tv-22222222", externalIds = emptyMap())
        assertProblem(repo(series = listOf(EXAMPLE_SERIES, twin), movies = listOf(movie, sameEpisode)), "id $E1: already used")
    }

    @Test
    fun `credits need people that exist`() {
        assertProblem(repo(people = listOf(alice)), "no person $BRUNO")
    }

    @Test
    fun `guest stars belong on episodes and only actors play characters`() {
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(credits = listOf(Credit(ALICE, Role.GUEST_STAR))))), "guest stars are credited on episodes")
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(credits = listOf(Credit(BRUNO, Role.CREATOR, "Maud"))))), "only actors and guest stars")
    }

    @Test
    fun `every episode needs a place in some ordering, and aired is required`() {
        val aired = EXAMPLE_SERIES.orderings.getValue("aired")
        val missing = aired.copy(seasons = aired.seasons.map { if (it.number == 2) it.copy(episodes = listOf(E3)) else it })
        val withoutE4 = EXAMPLE_SERIES.copy(orderings = mapOf("aired" to missing))
        assertProblem(repo(series = listOf(withoutE4)), "episode $E4: not in any ordering")
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings - "aired"))), "needs aired")
    }

    @Test
    fun `a cut can have episodes of its own`() {
        // A streaming re-edit: two shorter episodes in place of E1 and E2, then the shared season 2.
        val recutA = Episode("ep-0000000a", title = mapOf("en" to "Arrival, part 1"))
        val recutB = Episode("ep-0000000b", title = mapOf("en" to "Arrival, part 2"))
        val recutC = Episode("ep-0000000c", title = mapOf("en" to "Fog"))
        val digital = Ordering(
            name = mapOf("en" to "Streaming version (re-cut)"),
            description = mapOf("en" to "Season 1 re-edited into shorter episodes."),
            seasons = listOf(Season(1, episodes = listOf(recutA.id, recutB.id, recutC.id)), Season(2, episodes = listOf(E3, E4))),
        )
        val series = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes + listOf(recutA, recutB, recutC))
        assertEquals(emptyList(), problems(repo(series = listOf(series.copy(orderings = series.orderings + ("digital" to digital))))))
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
        assertProblem(repo(series = listOf(withOrdering("production", Ordering(seasons = listOf(Season(1, episodes = listOf(E1))))))), "unknown ordering")
        val split = Ordering(seasons = listOf(Season(1, episodes = listOf(E1, E2)), Season(2, episodes = listOf(E3, E4))))
        assertProblem(repo(series = listOf(withOrdering("absolute", split))), "single season")
    }

    @Test
    fun `specials are placed against seasons and episodes that exist`() {
        val aired = EXAMPLE_SERIES.orderings.getValue("aired")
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
        val bad = EXAMPLE_SERIES.copy(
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
