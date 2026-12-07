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
    fun `text is plain, with no markup, scripts, entities, links or invisible characters`() {
        fun withOverview(text: String) = repo(series = listOf(EXAMPLE_SERIES.copy(overview = mapOf("en" to text))))
        assertProblem(withOverview("Nice <script>alert(1)</script>"), "markup")
        assertProblem(withOverview("<img src=x onerror=alert(1)>"), "markup")
        assertProblem(withOverview("Click javascript:alert(1)"), "script address")
        assertProblem(withOverview("Tom &amp; Jerry"), "HTML entity")
        assertProblem(withOverview("Watch it at https://example.org"), "link")
        assertProblem(withOverview("Download magnet:?xt=urn:btih:abc"), "link")
        assertProblem(withOverview("Get it at www.example.com today"), "link")
        assertProblem(withOverview("abc\u202Edcba"), "invisible formatting character")
        assertProblem(withOverview("zero\u200Bwidth"), "invisible formatting character")
        assertProblem(withOverview("bell\u0007"), "control character")
        assertEquals(emptyList(), problems(withOverview("Love <3, 2 > 1, Tom & Jerry, \"quotes\", ہیلو\u200Cدنیا, עברית")))
    }

    @Test
    fun `imported text is made plain, or dropped`() {
        assertEquals("zero width", plainText("zero\u200B width\uFEFF"))
        assertEquals("a b", plainText("a\n\tb"))
        assertEquals(null, plainText("see https://example.org"))
        assertEquals(null, plainText("<b>bold</b>"))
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
        assertProblem(repo(series = listOf(EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings - "aired"))), "needs one of type aired")
    }

    @Test
    fun `a cut can have episodes of its own`() {
        // A streaming re-edit: two shorter episodes in place of E1 and E2, then the shared season 2.
        val recutA = Episode("ep-0000000a", title = mapOf("en" to "Arrival, part 1"))
        val recutB = Episode("ep-0000000b", title = mapOf("en" to "Arrival, part 2"))
        val recutC = Episode("ep-0000000c", title = mapOf("en" to "Fog"))
        val digital = Ordering(
            type = OrderingType.DIGITAL,
            name = mapOf("en" to "Streaming version (re-cut)"),
            description = mapOf("en" to "Season 1 re-edited into shorter episodes."),
            seasons = listOf(Season(1, episodes = listOf(recutA.id, recutB.id, recutC.id)), Season(2, episodes = listOf(E3, E4))),
        )
        val series = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes + listOf(recutA, recutB, recutC))
        assertEquals(emptyList(), problems(repo(series = listOf(series.copy(orderings = series.orderings + ("digital" to digital))))))
    }

    @Test
    fun `an episode appears once per ordering, and only this series' episodes`() {
        val twice = Ordering(type = OrderingType.DVD, seasons = listOf(Season(1, episodes = listOf(E1, E2)), Season(2, episodes = listOf(E2, E3, E4))))
        assertProblem(repo(series = listOf(withOrdering("dvd", twice))), "episode $E2 is already in season 1")
        val stranger = Ordering(type = OrderingType.DVD, seasons = listOf(Season(1, episodes = listOf(E1, "ep-99999999"))))
        assertProblem(repo(series = listOf(withOrdering("dvd", stranger))), "no episode ep-99999999")
    }

    @Test
    fun `ordering keys are short hyphenated words and absolute has one season`() {
        assertProblem(repo(series = listOf(withOrdering("Netflix Cut", Ordering(type = OrderingType.DIGITAL, seasons = listOf(Season(1, episodes = listOf(E1))))))), "keys are lower case words")
        val split = Ordering(type = OrderingType.ABSOLUTE, seasons = listOf(Season(1, episodes = listOf(E1, E2)), Season(2, episodes = listOf(E3, E4))))
        assertProblem(repo(series = listOf(withOrdering("absolute", split))), "single season")
    }

    @Test
    fun `several orderings of a type need one default, and only one aired`() {
        fun digital(default: Boolean = false) = Ordering(type = OrderingType.DIGITAL, default = default, seasons = listOf(Season(1, episodes = listOf(E1, E2, E3, E4))))
        val two = EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings + ("netflix" to digital()) + ("other-streamer" to digital()))
        assertProblem(repo(series = listOf(two)), "mark the one Jellyfin should use")
        val bothDefault = EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings + ("netflix" to digital(true)) + ("other-streamer" to digital(true)))
        assertProblem(repo(series = listOf(bothDefault)), "only one may be")
        val oneDefault = EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings + ("netflix" to digital(true)) + ("other-streamer" to digital()))
        assertEquals(emptyList(), problems(repo(series = listOf(oneDefault))))
        val secondAired = withOrdering("original", EXAMPLE_SERIES.orderings.getValue("aired"))
        assertProblem(repo(series = listOf(secondAired)), "only one may be of type aired")
    }

    @Test
    fun `fan cuts have an editor and a name, are never default, and can replace earlier versions`() {
        fun fan(vararg makers: Maker, name: Map<String, String> = mapOf("en" to "Condensed"), default: Boolean = false, replaces: String? = null, version: String? = null) =
            Ordering(type = OrderingType.FAN, name = name, madeBy = makers.toList(), default = default, replaces = replaces, version = version, released = "2023-01",
                seasons = listOf(Season(1, episodes = listOf(E1, E3))))
        val v1 = fan(Maker(person = ALICE))
        val v2 = fan(Maker(person = ALICE), replaces = "fan-condensed", version = "2.0")
        val byGroup = fan(Maker(name = "The Example Fan Edit Group"))
        val good = EXAMPLE_SERIES.copy(orderings = EXAMPLE_SERIES.orderings + ("fan-condensed" to v1) + ("fan-condensed-v2" to v2) + ("fan-group" to byGroup))
        assertEquals(emptyList(), problems(repo(series = listOf(good))))

        assertProblem(repo(series = listOf(withOrdering("fan-x", fan()))), "needs made_by")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(person = ALICE), name = emptyMap())))), "a fan cut needs a name")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(person = ALICE), default = true)))), "never the default")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(person = "pp-zzzzzzzz"))))), "no person pp-zzzzzzzz")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(name = "Someone", person = ALICE))))), "either a name or a person")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(person = ALICE), replaces = "fan-gone")))), "which this series doesn't have")
        assertProblem(repo(series = listOf(withOrdering("fan-x", fan(Maker(person = ALICE), replaces = "dvd")))), "a different type")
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
    fun `tags must be listed, open-sourced, and AI tags name their source`() {
        fun tagged(vararg refs: TagRef) = repo(series = listOf(EXAMPLE_SERIES.copy(tags = refs.toList())))
        assertProblem(tagged(TagRef("heist")), "heist: unknown tag")
        assertProblem(tagged(TagRef("island"), TagRef("island")), "island listed twice")
        assertProblem(tagged(TagRef("island", source = "tvdb")), "tvdb is not one we may use")
        assertProblem(tagged(TagRef("island", source = "wikipedia")), "wikipedia needs its language edition")
        assertProblem(tagged(TagRef("island", aiGenerated = true)), "needs the source it was based on")
        assertEquals(emptyList(), problems(tagged(TagRef("island", source = "wikidata"), TagRef("storms", source = "wikipedia:pt-br", aiGenerated = true))))
    }

    @Test
    fun `the tag list is checked`() {
        val root = repo()
        write(root, "tags.json", kotlinx.serialization.builtins.ListSerializer(Tag.serializer()), tags + Tag("Bad Id", TagCategory.MOOD, mapOf("fr" to "Mauvais")))
        assertProblem(root, "id must be lower case")
        assertProblem(root, "name needs English")
        assertProblem(root, "description needs English")
        root.resolve("data/tags.json").toFile().delete()
        assertProblem(root, "missing: the list of tags")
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

    private fun problems(series: Series) = problems(repo(series = listOf(series)))

    @Test
    fun `kinds and parts belong to specials`() {
        val withKinds = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) it.copy(kind = SpecialKind.SPECIAL) else it })
        assertEquals(emptyList(), problems(withKinds))
        val onRegular = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == E1) it.copy(kind = SpecialKind.FILM) else it })
        assertTrue(problems(onRegular).any { "only specials" in it })
        val partsOfRegular = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) it.copy(parts = listOf(E1, E2)) else it })
        assertTrue(problems(partsOfRegular).any { "isn't a special" in it })
        val onePart = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) it.copy(parts = listOf(SPECIAL)) else it })
        assertTrue(problems(onePart).any { "lists itself" in it })
        assertTrue(problems(onePart).any { "at least two" in it })
    }

    @Test
    fun `a cut names another episode of the series, isn't a cut of a cut, and is extended`() {
        fun special(change: (Episode) -> Episode) = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) change(it) else it })
        assertEquals(emptyList(), problems(special { it.copy(kind = SpecialKind.EXTENDED, cutOf = E1) }))
        assertEquals(emptyList(), problems(special { it.copy(cutOf = E1) }))
        assertTrue(problems(special { it.copy(cutOf = SPECIAL) }).any { "names itself" in it })
        assertTrue(problems(special { it.copy(cutOf = "ep-99999999") }).any { "no episode" in it })
        assertTrue(problems(special { it.copy(kind = SpecialKind.RECAP, cutOf = E1) }).any { "kind is extended" in it })
        val onRegular = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == E2) it.copy(cutOf = E1) else it })
        assertTrue(problems(onRegular).any { "only specials" in it })
        val chain = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map {
            when (it.id) { SPECIAL -> it.copy(cutOf = E2); E2 -> it.copy(cutOf = E1); else -> it }
        })
        assertTrue(problems(chain).any { "is itself a cut" in it })
    }
}
