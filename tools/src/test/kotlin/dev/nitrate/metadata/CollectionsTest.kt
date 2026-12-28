package dev.nitrate.metadata

import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Collections: the rules of their files, what the database holds of them, and making them from Wikidata. */
class CollectionsTest {
    private val films = "co-00000001"
    private val franchise = "co-00000002"
    private val missing = CollectionItem(type = TitleType.MOVIE, title = mapOf("en" to "Landfall"), released = "2020", externalIds = mapOf("tmdb" to "77", "wikidata" to "Q77"))
    private val filmSeries = TitleCollection(films, CollectionKind.SERIES, mapOf("en" to "Keepers films"), contains = listOf(CollectionItem(MOVIE), missing), externalIds = mapOf("wikidata" to "Q10", "tmdb" to "5"))
    private val whole = TitleCollection(
        franchise, CollectionKind.FRANCHISE, mapOf("en" to "Keepers"), contains = listOf(CollectionItem(films), CollectionItem(SERIES)),
        orders = mapOf("story" to CollectionOrder(items = listOf(MOVIE, SERIES, "Q77"))),
    )

    private fun problems(vararg collections: TitleCollection) = validate(repo(collections = collections.toList())).problems.map { it.message }

    private fun assertProblem(fragment: String, vararg collections: TitleCollection) {
        val found = problems(*collections)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    @Test
    fun `a collection of films, series, other collections and titles not here yet is accepted`() {
        assertEquals(emptyList(), problems(filmSeries, whole))
    }

    @Test
    fun `what a collection contains is there, once, and never itself`() {
        assertProblem("nothing in it", filmSeries.copy(contains = emptyList()))
        assertProblem("no such entry", filmSeries.copy(contains = listOf(CollectionItem("mv-00000009"))))
        assertProblem("not a movie, series or collection id", filmSeries.copy(contains = listOf(CollectionItem(ALICE))))
        assertProblem("listed twice", filmSeries.copy(contains = listOf(CollectionItem(MOVIE), CollectionItem(MOVIE))))
        assertProblem("can't contain itself", filmSeries.copy(contains = listOf(CollectionItem(films))))
        assertProblem("inside itself", filmSeries.copy(contains = listOf(CollectionItem(franchise))), whole.copy(orders = emptyMap()))
        assertProblem("contained as well", filmSeries.copy(excluded = listOf(MOVIE)))
        assertProblem("contained as well", filmSeries.copy(excluded = listOf("Q77")))
        assertProblem("nor a Wikidata item", filmSeries.copy(excluded = listOf("Star Wars")))
        assertProblem("needs at least one language", filmSeries.copy(name = emptyMap()))
    }

    @Test
    fun `a title not here is named and can be matched, and one that is here is only its id`() {
        fun with(item: CollectionItem) = filmSeries.copy(contains = listOf(item))
        assertProblem("needs an external id", with(missing.copy(externalIds = emptyMap())))
        assertProblem("needs a type", with(missing.copy(type = null)))
        assertProblem("needs at least one language", with(missing.copy(title = emptyMap())))
        assertProblem("not a date", with(missing.copy(released = "soon")))
        assertProblem("movie's imdb id", with(missing.copy(externalIds = mapOf("imdb" to "nm1234567"))))
        assertProblem("an id says everything", with(missing.copy(id = MOVIE)))
        assertProblem("not one we may use", with(missing.copy(source = "elsewhere")))
    }

    @Test
    fun `an order names only titles in the collection or inside it, and release order is worked out`() {
        fun with(key: String, vararg items: String) = arrayOf(filmSeries, whole.copy(orders = mapOf(key to CollectionOrder(items = items.toList()))))
        assertProblem("isn't a title in this collection", *with("story", "mv-00000009"))
        assertProblem("isn't a title in this collection", *with("story", films))
        assertProblem("listed twice", *with("story", MOVIE, MOVIE))
        assertProblem("no items", *with("story"))
        assertProblem("worked out", *with("release", MOVIE))
        assertProblem("lower case words", *with("Story order", MOVIE))
    }

    @Test
    fun `two collections can't share an outside id`() {
        assertProblem("already used", filmSeries, whole.copy(externalIds = mapOf("wikidata" to "Q10")))
    }

    @Test
    fun `collections live in data only, and can be locked`() {
        val root = repo(collections = listOf(filmSeries))
        val to = root.resolve("full").resolve(pathFor(films))
        to.parent.createDirectories()
        Files.move(root.resolve("data").resolve(pathFor(films)), to)
        assertTrue(validate(root).problems.any { "live in data/ only" in it.message })

        val lockable = repo(collections = listOf(filmSeries))
        setUpOwner(lockable)
        lockEntry(lockable, films, "boss", "Complete")
        assertEquals(setOf(films), validate(lockable).database.governance.lockedIds)
    }

    private fun setUpOwner(root: Path) {
        root.resolve(GOVERNANCE_DIR).createDirectories()
        Files.writeString(root.resolve(GOVERNANCE_DIR).resolve(TRUST_FILE), "{\n  \"owner\": \"boss\"\n}\n")
    }

    private fun rows(root: Path, tier: Tier, sql: String): List<String> {
        val result = validate(root)
        assertEquals(emptyList(), result.problems)
        val out = Files.createTempDirectory("nmdb-collections")
        build(result.database, out, sourceCommit = null, tier = tier)
        return DriverManager.getConnection("jdbc:sqlite:${out.resolve(tier.databaseFile)}").use { c ->
            c.createStatement().executeQuery(sql).use { rs ->
                buildList { while (rs.next()) add((1..rs.metaData.columnCount).joinToString(" ") { rs.getString(it) ?: "-" }) }
            }
        }
    }

    private val itemsSql = "SELECT collection_id, position, item_id, type, title, released, tmdb FROM collection_items ORDER BY 1, 2"

    @Test
    fun `the database holds each collection's titles in release order, and its other orders`() {
        val root = repo(collections = listOf(filmSeries, whole))
        assertEquals(
            listOf("$films 0 - movie Landfall 2020 77", "$films 1 $MOVIE movie - - -", "$franchise 0 $SERIES series - - -", "$franchise 1 $films collection - - -"),
            rows(root, Tier.CORE, itemsSql),
        )
        assertEquals(listOf("$franchise story 0 $MOVIE", "$franchise story 1 $SERIES", "$franchise story 2 Q77"), rows(root, Tier.CORE, "SELECT * FROM collection_orders"))
        assertEquals(listOf("$films series", "$franchise franchise"), rows(root, Tier.CORE, "SELECT * FROM collections ORDER BY id"))
        assertEquals(listOf("$films 5"), rows(root, Tier.CORE, "SELECT entity_id, value FROM external_ids WHERE source = 'tmdb' AND entity_id LIKE 'co-%'"))
    }

    @Test
    fun `a title added since it was listed by name is that entry, and one only full has is named in core`() {
        val added = movie.copy(id = "mv-00000009", title = mapOf("en" to "Landfall"), externalIds = mapOf("tmdb" to "77"), releaseDates = listOf(ReleaseDate("GB", "2020-02-02", ReleaseType.PREMIERE)))
        val root = repo(movies = listOf(movie, added), collections = listOf(filmSeries))
        assertEquals("$films 0 mv-00000009 movie - - -", rows(root, Tier.CORE, itemsSql).first())
        moveEntries(root, Tier.FULL, listOf(MOVIE))
        assertEquals("$films 1 - movie The Lighthouse Keepers: The Film 2021-10-01 999002", rows(root, Tier.CORE, itemsSql).last())
        assertEquals("$films 1 $MOVIE movie - - -", rows(root, Tier.FULL, itemsSql).last())
    }

    @Test
    fun `taking a source out takes its titles out, and collections left with nothing`() {
        fun wd(id: String) = CollectionItem(id, source = "wikidata")
        val root = repo(collections = listOf(
            filmSeries.copy(contains = listOf(wd(MOVIE))),
            whole.copy(contains = listOf(CollectionItem(films), CollectionItem(SERIES), missing.copy(source = "wikidata")), orders = emptyMap()),
        ))
        removeSource(root, "wikidata")
        val left = validate(root)
        assertEquals(emptyList(), left.problems)
        assertEquals(listOf(CollectionItem(SERIES)), left.database.collections.values.single().contains)
    }

    @Test
    fun `kinds come from Wikidata's classes`() {
        assertEquals(CollectionKind.FRANCHISE, collectionKind(listOf("Q196600", "Q24856"), false))
        assertEquals(CollectionKind.SERIES, collectionKind(listOf("Q24856", "Q431289"), false))
        assertEquals(CollectionKind.LIST, collectionKind(listOf("Q13406463", "Q56884562"), false))
        assertEquals(CollectionKind.FRANCHISE, collectionKind(listOf("Q5398426"), isTitle = true))
        assertEquals(null, collectionKind(listOf("Q15961987"), false))
    }

    @Test
    fun `collections nest without circles or skipped steps`() {
        val kinds = mapOf("A" to CollectionKind.FRANCHISE, "B" to CollectionKind.SERIES, "C" to CollectionKind.SERIES, "L" to CollectionKind.LIST, "S" to CollectionKind.SERIES, "T" to CollectionKind.SERIES)
        val partOf = mapOf("B" to setOf("A", "L"), "C" to setOf("A", "B"), "A" to setOf("B", "C"))
        val inside = nesting(kinds, partOf, mapOf("A" to setOf("1", "2", "3"), "S" to setOf("1", "2"), "T" to setOf("1", "2", "4"), "L" to setOf("1", "2")))
        assertEquals(mapOf("A" to setOf("B", "S"), "B" to setOf("C"), "C" to emptySet(), "L" to emptySet(), "S" to emptySet(), "T" to setOf("S")), inside)
    }

    /** Wikidata with a franchise (Q1) holding the example series, and a film series (Q2) in it holding the film and one not here. */
    private class FakeWikidata(var titles: Map<String, List<String>>) : Http() {
        private fun facts(id: String, name: String, vararg claims: Pair<String, String>) =
            (claims.map { (p, item) -> "http://www.wikidata.org/prop/direct/$p" to "http://www.wikidata.org/entity/$item" } + ("label/en" to name))
                .map { (key, value) -> """{"item":{"value":"http://www.wikidata.org/entity/$id"},"key":{"value":"$key"},"value":{"value":"$value"}}""" }

        override fun get(url: String, accept: String): String? {
            val asked = URLDecoder.decode(url, Charsets.UTF_8)
            if ("rdfs:label ?value" in asked) {
                val known = mapOf("Q1" to facts("Q1", "Keepers", "P31" to "Q196600"), "Q2" to facts("Q2", "Keepers films", "P31" to "Q24856", "P179" to "Q1"))
                return """{"results":{"bindings":[${known.filterKeys { "wd:$it " in asked }.values.flatten().joinToString()}]}}"""
            }
            val rows = titles.filterKeys { "wd:$it " in asked }.flatMap { (c, items) -> items.map { it.split('|') }.map { (item, prop, id, title, date) ->
                fun v(name: String, value: String) = """"$name":{"value":"$value"}"""
                "{${listOf(v("in", "http://x/$c"), v("item", "http://x/$item"), v(prop, id), v("links", "9"), v("title", title), v("part", "${title.startsWith("Episode")}"), v("day", "${date}T00:00:00Z")).joinToString()}}"
            } }
            return """{"results":{"bindings":[${rows.joinToString()}]}}"""
        }
    }

    private val film = "Q101|movie|999002|The Film|2021-10-01"
    private val other = "Q102|movie|77|Landfall|2024-01-01"
    /** TMDB has it as a film, so it comes back with a film's id: not listed all the same. */
    private val episode = "Q104|movie|78|Episode in two parts|2020-01-01"
    private val tv = "Q103|show|12|The Lighthouse Keepers|2019-03-01"

    private fun import(root: Path, titles: Map<String, List<String>>): List<TitleCollection> {
        Importer(root, FakeWikidata(titles), editions = emptyList()).collections(only = listOf("Q2"))
        val result = validate(root)
        assertEquals(emptyList(), result.problems)
        return result.database.collections.values.sortedBy { it.kind }
    }

    private fun wikidataRepo() = repo(series = listOf(EXAMPLE_SERIES.copy(externalIds = EXAMPLE_SERIES.externalIds + ("wikidata" to "Q103"))))

    @Test
    fun `an import makes the series a title is in, and the franchise around it, with each title once`() {
        val (outer, inner) = import(wikidataRepo(), mapOf("Q1" to listOf(film, tv, episode), "Q2" to listOf(film, other, episode)))
        assertEquals(listOf(inner.id, SERIES), outer.contains.map { it.id })
        assertEquals(CollectionKind.FRANCHISE to CollectionKind.SERIES, outer.kind to inner.kind)
        assertEquals(listOf(MOVIE, "Q102"), inner.contains.map { it.key() })
        assertEquals("2024", inner.contains.last().released)
        assertTrue(inner.contains.all { it.source == "wikidata" })
    }

    @Test
    fun `importing again keeps what people added, changed and took out`() {
        val root = wikidataRepo()
        val titles = mapOf("Q1" to listOf(film, tv), "Q2" to listOf(film, other))
        val (outer, inner) = import(root, titles)
        assertEquals(listOf(outer, inner), import(root, titles), "nothing changes when nothing did")
        val edited = inner.copy(
            name = mapOf("en" to "The Keepers"), provenance = inner.provenance - "name.en",
            contains = listOf(inner.contains.first(), CollectionItem(SERIES)), excluded = listOf("Q102"),
        )
        write(root, pathFor(inner.id), TitleCollection.serializer(), edited)
        val again = import(root, titles).last()
        assertEquals("The Keepers", again.name["en"])
        assertEquals(setOf(MOVIE, SERIES), again.contains.map { it.key() }.toSet())
        assertEquals(listOf("Q102"), again.excluded)
        // Named in an order, it stays even when Wikidata drops it.
        val order = again.copy(orders = mapOf("story" to CollectionOrder(items = listOf(MOVIE))))
        write(root, pathFor(inner.id), TitleCollection.serializer(), order)
        assertTrue(import(root, titles + ("Q2" to listOf(other))).last().contains.any { it.id == MOVIE })
        write(root, pathFor(inner.id), TitleCollection.serializer(), again)
        // Wikidata no longer says the film is in it: it goes, and what a person added stays.
        assertEquals(listOf(SERIES), import(root, titles + ("Q2" to listOf(other))).last().contains.map { it.key() })
    }

    @Test
    fun `one title isn't a collection`() {
        val root = wikidataRepo()
        import(root, mapOf("Q2" to listOf(film)))
        assertFalse(root.resolve("data/collections").let { it.exists() && it.walk().any() })
    }
}
