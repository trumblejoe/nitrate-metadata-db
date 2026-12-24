package dev.nitrate.metadata

import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueueTest {
    @Test
    fun `list entries are read from series and movie lines, comments aside`() {
        val text = "# A list\nseries Q1   # One\n\nmovie Q22 # Two\n# series Q3\n"
        assertEquals(listOf("Q1", "Q22"), listItems(text))
        assertEquals(2, entryCount(text))
    }

    @Test
    fun `a genre is a plain word or two before it goes into a query`() {
        assertEquals("fantasy", safeGenre(" Fantasy "))
        assertEquals("science fiction", safeGenre("science fiction"))
        assertNull(safeGenre("fantasy\") } DELETE"))
        assertNull(safeGenre("x"))
        val q = genreQuery(QueueKind.MOVIE, "fantasy", 5, 10)
        assertTrue("wd:Q11424" in q && "CONTAINS(LCASE(?gl), \"fantasy\")" in q && ">= 5" in q && "LIMIT 10" in q)
    }

    @Test
    fun `a country is a Wikidata item before it goes into a query`() {
        assertEquals("Q30", safeCountry(" q30 "))
        assertNull(safeCountry("United States"))
        assertNull(safeCountry("Q30 . } DELETE"))
        val q = countryQuery(QueueKind.SERIES, "Q30", 8, 10)
        assertTrue("wdt:P495 wd:Q30 " in q && "wd:Q5398426" in q && ">= 8" in q && "en.wikipedia.org" in q && "LIMIT 10" in q)
    }

    @Test
    fun `anime is found by its Wikidata class, and anime films count as films`() {
        assertTrue("wd:$ANIME_SERIES" in animeQuery(QueueKind.SERIES, 1, 50))
        assertTrue("wd:$ANIME_FILM" in animeQuery(QueueKind.MOVIE, 1, 50))
        assertTrue(ANIME_FILM in QueueKind.MOVIE.classes)
        assertTrue(ANIME_SERIES in QueueKind.SERIES.classes)
    }

    @Test
    fun `new entries are appended and queued from the first new line, once`() {
        val dir = Files.createTempDirectory("nmdb-queue")
        val list = dir.resolve("requested.txt")
        val queue = dir.resolve("queue.txt")
        queue.writeText("# Queue\nimports/scripted-focus.txt 1-300 update\n")
        addToList(list, queue, listOf(QueueItem(QueueKind.SERIES, "Q1", "One", 20), QueueItem(QueueKind.MOVIE, "Q2", "Two", 9, "fantasy")), "Asked for.")
        assertEquals(listOf("Q1", "Q2"), listItems(list.readText()))
        assertTrue("movie Q2          # Two (9 Wikipedias; fantasy)" in list.readText())
        assertEquals("# Queue\nimports/requested.txt 1-\nimports/scripted-focus.txt 1-300 update\n", queue.readText(), "new shows go ahead of updates")

        // Still queued (open-ended): the new entry is taken by that line, no second line.
        addToList(list, queue, listOf(QueueItem(QueueKind.SERIES, "Q3", "Three", 5)), "Asked for.")
        assertEquals(3, entryCount(list.readText()))
        assertEquals(1, queue.readText().lines().count { it.startsWith("imports/requested.txt") })

        // Once that line is done (removed), the next addition is queued from its own line.
        queue.writeText("# Queue\n")
        addToList(list, queue, listOf(QueueItem(QueueKind.SERIES, "Q4", "Four", 5)), "Asked for.")
        assertEquals("# Queue\nimports/requested.txt 4-\n", queue.readText())
    }
}
