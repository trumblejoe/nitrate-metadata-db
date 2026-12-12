package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Television programmes and films: which ones the queues take. */
class QueueClassesTest {
    private val wikidata = Wikidata(Http(), listOf("en"))

    private fun item(vararg classes: String, more: Map<String, List<WdValue>> = emptyMap()) = WdEntity(
        "Q1", mapOf("en" to "Example"), emptyMap(),
        (mapOf("P31" to classes.map { WdValue.Item(it) }) + more).mapValues { (_, v) -> v.map { Statement(it, emptyMap()) } },
        mapOf("enwiki" to "Example"),
    )

    @Test
    fun `a television programme is a series only with seasons or episodes, and never an event`() {
        assertTrue(QueueKind.SERIES.accepts(item(TELEVISION_PROGRAM, more = mapOf("P1113" to listOf(WdValue.Str("120")))), wikidata))
        assertTrue(QueueKind.SERIES.accepts(item(TELEVISION_PROGRAM, more = mapOf("P2437" to listOf(WdValue.Str("4")))), wikidata))
        assertFalse(QueueKind.SERIES.accepts(item(TELEVISION_PROGRAM), wikidata))
        // A song contest (an annual music competition) with episodes is still an event.
        assertFalse(QueueKind.SERIES.accepts(item(TELEVISION_PROGRAM, "Q106594041", more = mapOf("P1113" to listOf(WdValue.Str("3")))), wikidata))
        assertFalse(QueueKind.SERIES.accepts(item(TELEVISION_PROGRAM, "Q4504495", more = mapOf("P2437" to listOf(WdValue.Str("1")))), wikidata))
        assertTrue(QueueKind.SERIES.accepts(item("Q5398426"), wikidata))
        assertTrue(TELEVISION_PROGRAM in QueueKind.SERIES.classes)
    }

    @Test
    fun `television films are films, unless they belong to a series`() {
        assertTrue(TELEVISION_FILM in QueueKind.MOVIE.classes)
        assertTrue(QueueKind.MOVIE.accepts(item(TELEVISION_FILM), wikidata))
        assertTrue(QueueKind.MOVIE.accepts(item("Q11424"), wikidata))
        assertFalse(QueueKind.MOVIE.accepts(item("Q11424", "Q2627975"), wikidata))
    }
}
