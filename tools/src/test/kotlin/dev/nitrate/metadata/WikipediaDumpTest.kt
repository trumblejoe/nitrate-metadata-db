package dev.nitrate.metadata

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream

class WikipediaDumpTest {
    private fun bz2(text: String): ByteArray =
        ByteArrayOutputStream().also { out -> BZip2CompressorOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

    private fun page(title: String, text: String, ns: Int = 0, redirect: String? = null) =
        "  <page>\n    <title>${title.replace("&", "&amp;")}</title>\n    <ns>$ns</ns>\n    <id>1</id>\n" +
            (redirect?.let { "    <redirect title=\"$it\" />\n" } ?: "") +
            "    <revision><text bytes=\"1\" xml:space=\"preserve\">${text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")}</text></revision>\n  </page>\n"

    private val episodeList = "== Season 1 ==\n{{Episode table|episodes=\n{{Episode list|EpisodeNumber=1|EpisodeNumber2=1|Title=\"Pilot\" & more|OriginalAirDate={{Start date|2020|1|2}}}}\n}}"

    /** A small dump like Wikimedia's: a header block, blocks of pages, a footer; and its index. */
    private fun dump(): Pair<ByteArray, String> {
        val blocks = listOf(
            "<mediawiki><siteinfo><sitename>Wikipedia</sitename></siteinfo>\n",
            page("List of Example episodes", episodeList) + page("Banana", "A fruit. {{Infobox food}}") + page("Talk:Example", episodeList, ns = 1),
            page("Example episodes", "#REDIRECT [[List of Example episodes]]", redirect = "List of Example episodes") +
                page("Example (season 9)", "#REDIRECT [[Nowhere]]", redirect = "Nowhere") + page("Fruit", "#REDIRECT [[Banana]]", redirect = "Banana"),
            page("Example (season 2)", "Second season.\n" + episodeList),
            "</mediawiki>\n",
        )
        val out = ByteArrayOutputStream()
        val index = StringBuilder()
        blocks.forEachIndexed { i, block ->
            val offset = out.size()
            pagesIn(block).forEach { index.append("$offset:$i:${it.title}\n") }
            out.write(bz2(block))
        }
        return out.toByteArray() to index.toString()
    }

    @Test
    fun `one pass keeps episode lists and the redirects to them, and nothing else`() {
        val (data, index) = dump()
        val path = Files.createTempDirectory("dump").resolve("store.sqlite")
        val files = DumpFiles("20261201", "/data", data.size.toLong(), "/index")
        EpisodeListStore(path).use { store ->
            passOverDump(store, files, fetch = { from, to -> data.copyOfRange(from.toInt(), to.toInt()) },
                index = { ByteArrayInputStream(bz2(index)) }, workers = 2, pieceBytes = 1, log = { })
            assertEquals("20261201", store.completeDate)
            assertEquals(2 to 1, store.counts(), "two episode lists; only the redirect to one of them")
            val text = store.wikitext("List_of_Example_episodes")!!
            assertTrue("\"Pilot\" & more" in text, text)
            assertEquals(text, store.wikitext("example episodes"), "redirects are followed, titles made canonical")
            val season = parseEpisodeList(store.wikitext("Example (season 2)")!!)
            assertEquals("\"Pilot\" & more", season.single().episodes.single().title)
            assertNull(store.wikitext("Banana"))
            assertNull(store.wikitext("Talk:Example"))
        }
    }

    @Test
    fun `a pass that stopped picks up where it left off, and a new dump starts over`() {
        val (data, index) = dump()
        val path = Files.createTempDirectory("dump").resolve("store.sqlite")
        val files = DumpFiles("20261201", "/data", data.size.toLong(), "/index")
        var calls = 0
        EpisodeListStore(path).use { store ->
            runCatching {
                passOverDump(store, files, fetch = { from, to -> if (++calls == 3) error("network gone"); data.copyOfRange(from.toInt(), to.toInt()) },
                    index = { ByteArrayInputStream(bz2(index)) }, workers = 1, pieceBytes = 1, log = { })
            }
            assertNull(store.completeDate)
            val fetched = mutableListOf<Long>()
            passOverDump(store, files, fetch = { from, to -> fetched += from; data.copyOfRange(from.toInt(), to.toInt()) },
                index = { ByteArrayInputStream(bz2(index)) }, workers = 1, pieceBytes = 1, log = { })
            assertEquals(2, fetched.size, "of the four pieces, the two already done aren't fetched again")
            assertEquals(2 to 1, store.counts())

            passOverDump(store, files.copy(date = "20261220"), fetch = { from, to -> data.copyOfRange(from.toInt(), to.toInt()) },
                index = { ByteArrayInputStream(bz2(index)) }, workers = 1, pieceBytes = 1, log = { })
            assertEquals("20261220", store.completeDate)
        }
    }

    @Test
    fun `titles and xml`() {
        assertEquals("List of Example episodes", canonicalTitle("list_of_Example  episodes#Season 1"))
        assertEquals("<a> & \"b\" 'c' é", unescapeXml("&lt;a&gt; &amp; &quot;b&quot; &#039;c&#039; &#233;"))
        assertEquals("&lt;", unescapeXml("&amp;lt;"))
    }
}
