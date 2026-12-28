package dev.nitrate.metadata

import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals

/** Queueing by franchise, and the titles collections name that the database doesn't have. */
class FranchiseQueueTest {
    private fun missing(item: String, type: TitleType) = CollectionItem(type = type, title = mapOf("en" to item), externalIds = mapOf("wikidata" to item))
    private val films = TitleCollection("co-00000001", CollectionKind.SERIES, mapOf("en" to "Star Trek"), contains = listOf(missing("Q11", TitleType.MOVIE), CollectionItem(MOVIE)), excluded = listOf("Q14"), externalIds = mapOf("wikidata" to "Q2"))
    private val whole = TitleCollection("co-00000002", CollectionKind.FRANCHISE, mapOf("en" to "Star Trek"), contains = listOf(CollectionItem(films.id), missing("Q12", TitleType.SERIES)), externalIds = mapOf("wikidata" to "Q1"))
    private val collections = listOf(films, whole).associateBy { it.id }

    /** Titles by item: class, and on how many Wikipedias. Q13's sister sites count as links but not as Wikipedias. */
    private val titles = mapOf("Q11" to ("Q11424" to 9), "Q12" to ("Q5398426" to 20), "Q13" to ("Q11424" to 1), "Q14" to ("Q11424" to 30), "Q15" to ("Q4504495" to 40), "Q16" to ("Q506240" to 50), "Q17" to ("Q21664088" to 45))

    private val http = object : Http() {
        override fun get(url: String, accept: String): String {
            val asked = URLDecoder.decode(url, Charsets.UTF_8)
            if ("wbsearchentities" in asked) return """{"search":[{"id":"Q90"},{"id":"Q91"},{"id":"Q92"}]}"""
            if ("rdfs:label ?value" in asked && "P179" in asked) return bindings(titles.filterKeys { "wd:$it " in asked }.flatMap { (id, t) ->
                (listOf("http://www.wikidata.org/prop/direct/P31" to "http://x/${t.first}", "label/en" to "Title $id") +
                    (1..t.second).map { "https://${"abcdefgh"[it / 8]}${"abcdefgh"[it % 8]}.wikipedia.org/" to "x" } + (if (id == "Q16") listOf("http://www.wikidata.org/prop/direct/P179" to "http://x/Q93") else emptyList()))
                    .map { (key, value) -> mapOf("item" to "http://x/$id", "key" to key, "value" to value) }
            })
            if ("rdfs:label ?value" in asked) return bindings(listOf("Q90" to "Q5", "Q91" to "Q24856", "Q92" to "Q196600", "Q93" to "Q5398426").filter { "wd:${it.first} " in asked }.map { (id, type) ->
                mapOf("item" to "http://x/$id", "key" to "http://www.wikidata.org/prop/direct/P31", "value" to "http://x/$type")
            })
            val rows = titles.filterKeys { "VALUES" !in asked || "wd:$it " in asked }
            return bindings(rows.map { (id, t) -> mapOf("item" to "http://x/$id", "links" to "${t.second + 9}", (if (id == "Q12") "show" else "movie") to "1") })
        }

        private fun bindings(rows: List<Map<String, String>>) =
            """{"results":{"bindings":[${rows.joinToString { r -> "{" + r.entries.joinToString { """"${it.key}":{"value":"${it.value}"}""" } + "}" }}]}}"""
    }
    private val wikidata = Wikidata(http, listOf("en"))

    @Test
    fun `a franchise is found by item, by a collection here, or on Wikidata`() {
        fun find(name: String) = findFranchise(http, wikidata, collections.values, name)?.item
        assertEquals("Q77", find(" Q77 "))
        assertEquals("Q1", find("star trek"), "the franchise before its film series")
        assertEquals("Q92", find("Elsewhere"), "a franchise before a film series, and never a person")
    }

    @Test
    fun `a franchise's titles not here are queued, films and series together, without what was excluded`() {
        val found = suggestByFranchise(wikidata, Franchise("Q1", "Star Trek"), collections, 10, 1, known = setOf("Q99"))
        // Q14 is excluded by the film series inside; Q15 is an award ceremony; Q16 a television film of a series, which arrives with it; Q17 an episode.
        assertEquals(listOf("series Q12", "movie Q11", "movie Q13"), found.map { "${it.kind.word} ${it.item}" })
        assertEquals(listOf("Q12"), suggestByFranchise(wikidata, Franchise("Q1", "Star Trek"), collections, 1, 1, known = emptySet()).map { it.item })
    }

    @Test
    fun `titles missing from collections are queued best known first, down to the bar`() {
        assertEquals(mapOf("Q11" to QueueKind.MOVIE, "Q12" to QueueKind.SERIES), missingFromCollections(collections.values, emptySet()))
        assertEquals(setOf("Q12"), missingFromCollections(collections.values, setOf("Q11")).keys)
        val missing = mapOf("Q11" to QueueKind.MOVIE, "Q12" to QueueKind.SERIES, "Q13" to QueueKind.MOVIE)
        assertEquals(listOf("Q12", "Q11"), discoverMissing(wikidata, missing, 10, 5).map { it.item }, "sister sites aren't Wikipedias")
        assertEquals(listOf("Q12"), discoverMissing(wikidata, missing, 1, 5).map { it.item })
        assertEquals(emptyList(), discoverMissing(wikidata, missing, 0, 5))
    }
}
