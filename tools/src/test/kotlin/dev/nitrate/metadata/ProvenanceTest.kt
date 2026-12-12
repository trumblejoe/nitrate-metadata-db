package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class ProvenanceTest {
    private fun problems(root: Path) = validate(root).problems.map { it.message }

    private fun assertProblem(root: Path, fragment: String) {
        val found = problems(root)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private val wikidataRecord = EntrySource("wikidata", "Q100", "2026-12-06")
    private val wikipediaRecord = EntrySource("wikipedia:en", "The Lighthouse Keepers", "2026-12-06")

    /** The example series with its English title and overview from sources, and its French title from a contributor. */
    private val sourced = EXAMPLE_SERIES.copy(
        externalIds = EXAMPLE_SERIES.externalIds + ("wikidata" to "Q100"),
        sources = listOf(wikidataRecord, wikipediaRecord),
        provenance = mapOf(
            "title.en" to Provenance("wikidata"),
            "first_aired" to Provenance("wikidata"),
            "external_ids.wikidata" to Provenance("wikidata"),
            "overview.en" to Provenance("wikipedia:en"),
        ),
    )

    @Test
    fun `values can say where they came from`() {
        assertEquals(emptyList(), problems(repo(series = listOf(sourced))))
    }

    @Test
    fun `provenance must name values that exist and recorded, listed sources`() {
        fun with(vararg p: Pair<String, Provenance>, records: List<EntrySource> = sourced.sources) =
            repo(series = listOf(sourced.copy(provenance = sourced.provenance + p, sources = records)))
        assertProblem(with("title.de" to Provenance("wikidata")), "provenance.title.de: no such value")
        assertProblem(with("tagline" to Provenance("wikidata")), "provenance.tagline: no such value")
        assertProblem(with("genres" to Provenance("tvdb")), "tvdb is not one we may use")
        assertProblem(with("genres" to Provenance("wikipedia")), "needs its language edition")
        assertProblem(with("genres" to Provenance("wikidata:en")), "wikidata has no editions")
        assertProblem(with("genres" to Provenance("wikipedia:fr")), "wikipedia:fr isn't in the entry's sources")
        assertProblem(with(records = listOf(wikidataRecord)), "wikipedia:en isn't in the entry's sources")
        assertProblem(with(records = sourced.sources + wikidataRecord), "Q100 listed twice")
        assertProblem(with(records = listOf(wikidataRecord.copy(retrieved = "yesterday"), wikipediaRecord)), "retrieved: not a date")
    }

    @Test
    fun `only overviews, taglines and biographies may be AI-written`() {
        val aiOverview = sourced.copy(provenance = sourced.provenance + ("overview.en" to Provenance("wikipedia:en", aiGenerated = true)))
        assertEquals(emptyList(), problems(repo(series = listOf(aiOverview))))
        val aiTitle = sourced.copy(provenance = sourced.provenance + ("title.en" to Provenance("wikidata", aiGenerated = true)))
        assertProblem(repo(series = listOf(aiTitle)), "only overview, premise, tagline, biography may be AI-written")
    }

    @Test
    fun `episodes and people carry their own provenance`() {
        val episode = sourced.episodes[0].copy(
            externalIds = mapOf("wikidata" to "Q101"),
            sources = listOf(EntrySource("wikidata", "Q101", "2026-12-06")),
            provenance = mapOf("aired" to Provenance("wikidata"), "title.fr" to Provenance("wikidata")),
        )
        assertProblem(repo(series = listOf(sourced.copy(episodes = listOf(episode) + sourced.episodes.drop(1)))), "episode $E1: provenance.title.fr: no such value")
        val person = alice.copy(sources = listOf(wikidataRecord), provenance = mapOf("birth_date" to Provenance("wikidata")))
        assertEquals(emptyList(), problems(repo(people = listOf(person, bruno))))
    }

    @Test
    fun `the source list is required and checked`() {
        val root = repo()
        write(root, "sources.json", kotlinx.serialization.builtins.ListSerializer(Source.serializer()), sources + sources[0].copy(id = "Bad", termsChecked = "soon"))
        assertProblem(root, "source Bad: id must be lower case")
        assertProblem(root, "terms_checked: not a date")
        root.resolve("data/sources.json").toFile().delete()
        assertProblem(root, "missing: the list of sources")
    }

    @Test
    fun `removing a source keeps what contributors added`() {
        val root = repo(series = listOf(sourced))
        val report = removeSource(root, "wikipedia")
        assertEquals(2, report.removedValues, "the overview and the tag based on Wikipedia")
        var series = validate(root).database.series.getValue(SERIES)
        assertEquals(emptyMap(), series.overview)
        assertEquals(listOf("island"), series.tags.map { it.tag })
        assertEquals(listOf(wikidataRecord), series.sources)
        assertEquals("The Lighthouse Keepers", series.title["en"])

        removeSource(root, "wikidata")
        series = validate(root).database.series.getValue(SERIES)
        assertEquals(mapOf("fr" to "Les Gardiens du phare"), series.title, "the contributor's French title stays")
        assertEquals(null, series.firstAired)
        assertFalse("wikidata" in series.externalIds)
        assertEquals(emptyList(), series.sources)
        assertEquals(emptyMap(), series.provenance)
        assertProblem(root, "title: needs the original language (en)") // left for a person to fix
    }

    @Test
    fun `removing a source deletes entries and episodes that were all from it`() {
        val record = EntrySource("wikidata", "Q200", "2026-12-06")
        val importedPerson = Person("pp-zzzzzzz1", mapOf("en" to "Imported Person"), sources = listOf(record), provenance = mapOf("name.en" to Provenance("wikidata")))
        val importedEpisode = Episode("ep-zzzzzzz2", title = mapOf("en" to "Imported"), sources = listOf(EntrySource("wikidata", "Q201", "2026-12-06")), provenance = mapOf("title.en" to Provenance("wikidata")))
        val series = EXAMPLE_SERIES.copy(
            credits = EXAMPLE_SERIES.credits + Credit(importedPerson.id, Role.WRITER),
            episodes = EXAMPLE_SERIES.episodes + importedEpisode,
            orderings = EXAMPLE_SERIES.orderings + ("extra" to Ordering(OrderingType.ALTERNATE, seasons = listOf(Season(1, episodes = listOf(importedEpisode.id))))),
        )
        val root = repo(series = listOf(series), people = listOf(alice, bruno, importedPerson))
        val report = removeSource(root, "wikidata")
        assertEquals(listOf("data/${pathFor(importedPerson.id)}"), report.deletedFiles)
        assertFalse(root.resolve("data").resolve(pathFor(importedPerson.id)).exists())
        assertEquals(emptyList(), problems(root))
        val after = validate(root).database.series.getValue(SERIES)
        assertEquals(EXAMPLE_SERIES.credits, after.credits)
        assertEquals(EXAMPLE_SERIES.episodes.map { it.copy(tags = it.tags.filter { t -> t.source != "wikidata" }) }, after.episodes, "only the imported episode, and the tag based on Wikidata, are gone")
        assertEquals(EXAMPLE_SERIES.orderings.keys, after.orderings.keys)
    }

    private fun json(series: Series): JsonObject = DataJson.encodeToJsonElement(Series.serializer(), series).jsonObject
    private fun series(json: JsonObject): Series = DataJson.decodeFromJsonElement(Series.serializer(), json)

    @Test
    fun `an AI-written premise survives importing again, until the source has its own`() {
        val withAi = sourced.copy(
            premise = mapOf("en" to "Two keepers wait for a boat."),
            provenance = sourced.provenance + ("premise.en" to Provenance("wikipedia:en", aiGenerated = true)),
        )
        val kept = series(ImportMerger(note = { }).merge(json(withAi), json(sourced), isSeries = true, what = "test"))
        assertEquals(withAi.premise, kept.premise)
        assertEquals(true, kept.provenance["premise.en"]?.aiGenerated)

        val fromWikipedia = sourced.copy(
            premise = mapOf("en" to "The boat is late."),
            provenance = sourced.provenance + ("premise.en" to Provenance("wikipedia:en")),
        )
        val replaced = series(ImportMerger(note = { }).merge(json(withAi), json(fromWikipedia), isSeries = true, what = "test"))
        assertEquals(mapOf("en" to "The boat is late."), replaced.premise)
        assertEquals(false, replaced.provenance["premise.en"]?.aiGenerated)
    }

    @Test
    fun `importing again updates only values from the same source`() {
        val notes = mutableListOf<String>()
        val merger = ImportMerger(note = { notes += it })
        // The contributor corrected the date Wikidata gave, and added a German title.
        val old = sourced.copy(
            firstAired = "2019-03-02",
            title = sourced.title + ("de" to "Die Leuchtturmwärter"),
            provenance = sourced.provenance - "first_aired",
        )
        val fresh = sourced.copy(
            title = mapOf("en" to "The Lighthouse Keepers (2019)"),
            overview = emptyMap(),
            firstAired = "2019-03-01",
            sources = listOf(wikidataRecord.copy(retrieved = "2027-01-01")),
            provenance = mapOf("title.en" to Provenance("wikidata"), "first_aired" to Provenance("wikidata"), "external_ids.wikidata" to Provenance("wikidata")),
            episodes = emptyList(), orderings = emptyMap(), credits = emptyList(),
        )
        val merged = series(merger.merge(json(old), json(fresh), isSeries = true, what = "test"))
        assertEquals("The Lighthouse Keepers (2019)", merged.title["en"], "Wikidata's own value is updated")
        assertEquals("Die Leuchtturmwärter", merged.title["de"], "the contributor's title stays")
        assertEquals("2019-03-02", merged.firstAired, "the contributor's correction stays")
        assertTrue(notes.any { "kept the existing first_aired" in it })
        assertEquals(emptyMap(), merged.overview, "Wikipedia's overview, gone from the source, is removed")
        assertEquals(EXAMPLE_SERIES.episodes, merged.episodes, "episodes are kept")
        assertEquals("2027-01-01", merged.sources.single { it.source == "wikidata" }.retrieved, "the record's date moves when a value from it changed")
        assertEquals(wikipediaRecord, merged.sources.single { it.source == "wikipedia:en" }, "still cited: the AI tag is based on it")
        assertEquals(emptyList(), problems(repo(series = listOf(merged))))
    }

    @Test
    fun `a special the sources no longer list is removed, unless a contributor added to it`() {
        val importedSpecial = EXAMPLE_SERIES.episodes.single { it.id == SPECIAL }.copy(
            sources = listOf(EntrySource("wikipedia:en", "List of The Lighthouse Keepers episodes", "2026-12-06")),
            provenance = mapOf("title.en" to Provenance("wikipedia:en"), "aired" to Provenance("wikipedia:en")),
        )
        val old = sourced.copy(episodes = sourced.episodes.map { if (it.id == SPECIAL) importedSpecial else it }, provenance = sourced.provenance + ("orderings.aired" to Provenance("wikipedia:en")))
        val aired = old.orderings.getValue("aired")
        val fresh = old.copy(
            episodes = old.episodes.filter { it.id != SPECIAL },
            orderings = mapOf("aired" to aired.copy(seasons = aired.seasons.filter { it.number != 0 }, specials = emptyMap())),
            sources = listOf(wikidataRecord, wikipediaRecord),
        )
        // The example's other orderings place the special too; only the aired one is imported here.
        fun merged(old: Series) = series(ImportMerger(note = { }).merge(json(old.copy(orderings = old.orderings.filterKeys { it == "aired" })), json(fresh), isSeries = true, what = "test"))
        assertFalse(merged(old).episodes.any { it.id == SPECIAL }, "only imports gave it values: it goes")
        val touched = old.copy(episodes = old.episodes.map { if (it.id == SPECIAL) it.copy(overview = mapOf("en" to "A storm cuts the island off.")) else it })
        assertTrue(merged(touched).episodes.any { it.id == SPECIAL }, "a contributor wrote its overview: it stays")
    }

    @Test
    fun `values from sources an import didn't read are kept`() {
        val merger = ImportMerger({ }) { it == "wikidata" } // Wikipedia left out of this import
        val fresh = sourced.copy(overview = emptyMap(), sources = listOf(wikidataRecord), provenance = sourced.provenance - "overview.en")
        val merged = series(merger.merge(json(sourced), json(fresh), isSeries = true, what = "test"))
        assertEquals(sourced.overview, merged.overview)
        assertEquals(sourced.sources, merged.sources)
    }

    @Test
    fun `importing again without changes keeps the file as it is`() {
        val merger = ImportMerger(note = { })
        val fresh = sourced.copy(sources = sourced.sources.map { it.copy(retrieved = "2027-01-01") })
        assertEquals(json(sourced), merger.merge(json(sourced), json(fresh), isSeries = true, what = "test"))
    }

    @Test
    fun `imported style tags are replaced, others kept`() {
        val merger = ImportMerger(note = { })
        val old = sourced.copy(tags = sourced.tags + TagRef("silent_film", source = "wikidata") + TagRef("film_noir"))
        val fresh = sourced.copy(tags = listOf(TagRef("film_noir", source = "wikidata")))
        val merged = series(merger.merge(json(old), json(fresh), isSeries = true, what = "test"))
        assertEquals(sourced.tags + TagRef("film_noir") + TagRef("film_noir", source = "wikidata"), merged.tags,
            "Wikidata no longer says silent film; the contributor's tag and the AI's stay")
    }

    @Test
    fun `original languages lose their region but keep their script`() {
        assertEquals("en", withoutRegion("en-US"))
        assertEquals("pt", withoutRegion("pt-BR"))
        assertEquals("zh-Hant", withoutRegion("zh-Hant"))
        assertEquals("zh-Hant", withoutRegion("zh-Hant-TW"))
        assertEquals("es", withoutRegion("es-419"))
    }

    @Test
    fun `placeholder titles are recognized`() {
        listOf("Episode 3", "1. epizód", "Folge 12", "第3話", "Episodio 10").forEach { assertTrue(isPlaceholderTitle(it), it) }
        listOf("Chapter One: The Vanishing", "Episode", "Pilot", "22", "The 4th Episode Strikes").forEach { assertFalse(isPlaceholderTitle(it), it) }
    }

    @Test
    fun `the build keeps sources and credits them in the manifest`() {
        val root = repo(series = listOf(sourced))
        val out = root.resolve("out")
        val manifest = build(validate(root).database, out, null)
        assertEquals(listOf("wikidata", "wikipedia"), manifest.sources.map { it.id })
        java.sql.DriverManager.getConnection("jdbc:sqlite:${out.resolve(DATABASE_FILE)}").use { c ->
            c.createStatement().executeQuery("SELECT source FROM provenance WHERE entity_id = '$SERIES' AND field = 'overview.en'").use { r ->
                assertTrue(r.next()); assertEquals("wikipedia:en", r.getString(1))
            }
            c.createStatement().executeQuery("SELECT source_id FROM entity_sources WHERE entity_id = '$SERIES' AND source = 'wikipedia:en'").use { r ->
                assertTrue(r.next()); assertEquals("The Lighthouse Keepers", r.getString(1))
            }
        }
        val plain = build(validate(repo()).database, root.resolve("out2"), null)
        assertEquals(listOf("wikidata", "wikipedia"), plain.sources.map { it.id }, "the example's tags are based on Wikidata and Wikipedia")
    }
}
