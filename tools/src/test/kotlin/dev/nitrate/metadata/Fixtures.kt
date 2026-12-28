package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

// A made-up series, film and cast.
internal const val SERIES = "tv-3k9x2m7q"
internal const val MOVIE = "mv-8f2h4j6k"
internal const val ALICE = "pp-a1b2c3d4"
internal const val BRUNO = "pp-e5f6g7h8"
internal const val E1 = "ep-00000001"
internal const val E2 = "ep-00000002"
internal const val E3 = "ep-00000003"
internal const val E4 = "ep-00000004"
internal const val SPECIAL = "ep-0000000s"

internal val genres = listOf(Genre("drama", mapOf("en" to "Drama")), Genre("mystery", mapOf("en" to "Mystery")))

internal val tags = listOf(
    Tag("isolation", TagCategory.THEME, mapOf("en" to "Isolation"), mapOf("en" to "Characters cut off from the rest of the world.")),
    Tag("island", TagCategory.SETTING, mapOf("en" to "Island", "fr" to "Île"), mapOf("en" to "Set mostly on an island.")),
    Tag("storms", TagCategory.CONTENT_NOTE, mapOf("en" to "Storms"), mapOf("en" to "Intense storm scenes.")),
)

internal val sources = listOf(
    Source("wikidata", "Wikidata", "CC0-1.0", "https://www.wikidata.org", "https://www.wikidata.org/wiki/Wikidata:Licensing", "2026-12-06", "Includes data from Wikidata (CC0)."),
    Source("wikipedia", "Wikipedia", "CC-BY-SA-4.0", "https://www.wikipedia.org", "https://foundation.wikimedia.org/wiki/Policy:Terms_of_Use", "2026-12-06", "Includes text from Wikipedia.", languageEditions = true),
    Source("tvmaze", "TVmaze", "CC-BY-SA-4.0", "https://www.tvmaze.com", "https://www.tvmaze.com/api", "2026-12-12", "Includes episode data from TVmaze."),
)

internal val EXAMPLE_SERIES = Series(
    id = SERIES,
    title = mapOf("en" to "The Lighthouse Keepers", "fr" to "Les Gardiens du phare"),
    originalLanguage = "en",
    aliases = listOf(Alias("en", "Lighthouse Keepers"), Alias("fr", "Les Gardiens de l'Île")),
    overview = mapOf("en" to "Two keepers on a remote island."),
    status = SeriesStatus.ENDED,
    firstAired = "2019-03-01",
    lastAired = "2020-04-10",
    countries = listOf("GB"),
    networks = listOf("Example One"),
    genres = listOf("drama", "mystery"),
    tags = listOf(TagRef("island"), TagRef("isolation", source = "wikipedia:en", aiGenerated = true)),
    runtimeMinutes = 45,
    contentRatings = mapOf("GB" to "15"),
    externalIds = mapOf("tvdb" to "999001", "imdb" to "tt9990001"),
    credits = listOf(Credit(ALICE, Role.ACTOR, "Maud"), Credit(BRUNO, Role.CREATOR)),
    episodes = listOf(
        Episode(E1, title = mapOf("en" to "Arrival"), aired = "2019-03-01"),
        Episode(E2, title = mapOf("en" to "Fog"), aired = "2019-03-08", tags = listOf(TagRef("storms", source = "wikidata")), credits = listOf(Credit(BRUNO, Role.GUEST_STAR, "The Pilot"))),
        Episode(E3, title = mapOf("en" to "Return"), aired = "2020-04-03"),
        Episode(E4, title = mapOf("en" to "Light"), aired = "2020-04-10"),
        Episode(SPECIAL, title = mapOf("en" to "Winter Night"), aired = "2019-12-24"),
    ),
    orderings = mapOf(
        "aired" to Ordering(
            type = OrderingType.AIRED,
            seasons = listOf(
                Season(0, name = mapOf("en" to "Specials"), episodes = listOf(SPECIAL)),
                Season(1, episodes = listOf(E1, E2)),
                Season(2, episodes = listOf(E3, E4)),
            ),
            specials = mapOf(SPECIAL to SpecialPlacement(airsBeforeSeason = 2, airsBeforeEpisode = 1)),
        ),
        "dvd" to Ordering(type = OrderingType.DVD, seasons = listOf(Season(1, episodes = listOf(E1, E2, E3, E4)))),
        "absolute" to Ordering(type = OrderingType.ABSOLUTE, seasons = listOf(Season(1, episodes = listOf(E1, E2, E3, E4)))),
    ),
)

internal val movie = Movie(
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

internal val alice = Person(ALICE, name = mapOf("en" to "Alice Example"), birthDate = "1980-05")
internal val bruno = Person(BRUNO, name = mapOf("en" to "Bruno Sample"), birthDate = "1971-02-11", externalIds = mapOf("imdb" to "nm9990001"))

/** A repository holding [series], [movies] and [people] (the example by default), in canonical form. */
fun repo(
    series: List<Series> = listOf(EXAMPLE_SERIES),
    movies: List<Movie> = listOf(movie),
    people: List<Person> = listOf(alice, bruno),
    collections: List<TitleCollection> = emptyList(),
): Path {
    val root = Files.createTempDirectory("nmdb")
    write(root, "genres.json", ListSerializer(Genre.serializer()), genres)
    write(root, "tags.json", ListSerializer(Tag.serializer()), tags)
    write(root, "sources.json", ListSerializer(Source.serializer()), sources)
    series.forEach { write(root, pathFor(it.id), Series.serializer(), it) }
    movies.forEach { write(root, pathFor(it.id), Movie.serializer(), it) }
    people.forEach { write(root, pathFor(it.id), Person.serializer(), it) }
    collections.forEach { write(root, pathFor(it.id), TitleCollection.serializer(), it) }
    return root
}

internal fun <T> write(root: Path, relative: String, serializer: KSerializer<T>, value: T) {
    val path = root.resolve("data").resolve(relative)
    path.parent.createDirectories()
    path.writeText(canonical(serializer, value))
}

