package dev.nitrate.metadata

import java.nio.file.Files
import java.time.LocalDate
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscoverTest {
    @Test
    fun `new titles are asked for by when they came out, best known first`() {
        val q = recentQuery(QueueKind.SERIES, LocalDate.parse("2026-10-12"), LocalDate.parse("2026-12-11"), 2, 50)
        assertTrue("wdt:P580|wdt:P577 ?date" in q, "series by start time or publication date")
        assertTrue("\"2026-10-12T00:00:00Z\"^^xsd:dateTime" in q && "\"2026-12-11T23:59:59Z\"^^xsd:dateTime" in q)
        assertTrue(">= 2" in q && "en.wikipedia.org" in q && "ORDER BY DESC(?links) LIMIT 50" in q)
        val films = recentQuery(QueueKind.MOVIE, LocalDate.parse("2026-10-12"), LocalDate.parse("2026-12-11"), 2, 50)
        assertTrue("wd:Q11424" in films && "wdt:P577 ?date" in films && "P580" !in films)
    }

    @Test
    fun `backfill takes the best known of any year, lowering the bar step by step`() {
        val q = bestKnownQuery(QueueKind.MOVIE, 25, 900)
        assertTrue("wd:Q11424" in q && ">= 25" in q && "LIMIT 900" in q && "?date" !in q)
        assertEquals(BACKFILL_STEPS.sortedDescending(), BACKFILL_STEPS, "best known first")
    }

    private fun series(id: String, item: String?, status: SeriesStatus?, lastAired: String? = null) = EXAMPLE_SERIES.copy(
        id = id, title = mapOf("en" to id), status = status, lastAired = lastAired,
        externalIds = item?.let { mapOf(WIKIDATA to it) } ?: emptyMap(),
    )

    @Test
    fun `series still running, or ended lately, are refreshed`() {
        val db = Database(emptyList(), emptyList(), emptyList(), listOf(
            series("tv-running", "Q3", SeriesStatus.CONTINUING),
            series("tv-unknown", "Q1", null),
            series("tv-soon", "Q2", SeriesStatus.UPCOMING),
            series("tv-justended", "Q4", SeriesStatus.ENDED, "2026-11-20"),
            series("tv-longended", "Q5", SeriesStatus.ENDED, "2020-04-10"),
            series("tv-noitem", null, SeriesStatus.CONTINUING),
        ).associateBy { it.id }, emptyMap(), emptyMap())
        assertEquals(listOf("Q1", "Q2", "Q3", "Q4"), airingSeries(db, LocalDate.parse("2026-12-11")).map { it.first })
    }

    @Test
    fun `airing is queued with update after everything else, and not again while queued`() {
        val dir = Files.createTempDirectory("nmdb-discover")
        val list = dir.resolve("airing.txt")
        val queue = dir.resolve("queue.txt")
        queue.writeText("# Queue\nimports/discovered-series.txt 1-\n")
        assertTrue(queueAiring(list, queue, listOf("Q1" to "One", "Q2" to "Two")))
        assertEquals(listOf("Q1", "Q2"), listItems(list.readText()))
        assertEquals("# Queue\nimports/discovered-series.txt 1-\nimports/airing.txt 0 update\n", queue.readText())

        // The import has moved the line on but not finished it: the list is left alone.
        queue.writeText("# Queue\nimports/airing.txt 11-20 update\n")
        assertFalse(queueAiring(list, queue, listOf("Q9" to "Nine")))
        assertEquals(listOf("Q1", "Q2"), listItems(list.readText()))

        // Done (line removed): the next refresh rewrites it.
        queue.writeText("# Queue\n")
        assertTrue(queueAiring(list, queue, listOf("Q9" to "Nine")))
        assertEquals(listOf("Q9"), listItems(list.readText()))
    }

    @Test
    fun `entries are refreshed a slice a day, going round the whole database, leaving running and locked ones out`() {
        val db = Database(emptyList(), emptyList(), emptyList(), listOf(
            series("tv-a", "Q1", SeriesStatus.ENDED, "2010-01-01"),
            series("tv-b", "Q2", SeriesStatus.ENDED, "2010-01-01"),
            series("tv-c", "Q3", SeriesStatus.ENDED, "2010-01-01"),
            series("tv-running", "Q4", SeriesStatus.CONTINUING),
        ).associateBy { it.id }, mapOf("mv-x" to movie.copy(id = "mv-x", externalIds = mapOf(WIKIDATA to "Q9"))), emptyMap())
        val day = LocalDate.parse("2026-12-11")
        // Three ended series, two a day: two slices, alternating.
        val seen = (0L..3L).map { refreshSlice(db, day.plusDays(it), series = 2, movies = 5).map { t -> t.second } }
        assertEquals(seen[0], seen[2])
        assertEquals(setOf("Q1", "Q2", "Q3", "Q9"), (seen[0] + seen[1]).toSet())
        assertTrue(seen.none { "Q4" in it })

        val dir = Files.createTempDirectory("nmdb-refresh")
        val list = dir.resolve("refresh.txt")
        val queue = dir.resolve("queue.txt")
        queue.writeText("# Queue\n")
        val slice = refreshSlice(db, day, series = 3, movies = 5)
        assertTrue(queueRefresh(list, queue, slice))
        assertEquals(listOf("Q1", "Q2", "Q3", "Q9"), listItems(list.readText()))
        assertTrue(list.readText().contains("movie Q9"))
        assertEquals("# Queue\nimports/refresh.txt 0 update\n", queue.readText())
        assertFalse(queueRefresh(list, queue, slice), "not again while queued")
    }
}
