package dev.nitrate.metadata

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createDirectories
import kotlinx.serialization.json.jsonObject
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

// Reading English Wikipedia's episode lists from Wikimedia's downloads instead of its API.
//
// Wikimedia publishes all of English Wikipedia twice a month as one 27 GB file, made of small
// compressed blocks of 100 articles each, with an index saying where each block starts. One pass
// fetches the file a piece at a time (about 16 MB), unpacks the blocks, keeps only articles with
// episode tables ({{Episode list}}) and the redirects to them, and throws the rest away, so it
// needs almost no disk. What it keeps goes into a small local SQLite store that the importer reads
// instead of asking Wikipedia's API. A pass can stop and pick up where it left off.

/** Where the store goes, under the repository; `.cache/` is not committed. */
fun defaultEpisodeListStore(root: Path): Path = root.resolve(".cache").resolve("wikipedia-en-episode-lists.sqlite")

/** One finished dump on the server: its date and the paths of its data file and index. */
data class DumpFiles(val date: String, val data: String, val dataSize: Long, val index: String)

/** The dumps server. One connection at a time, as Wikimedia asks. */
class DumpServer(private val base: String = "https://dumps.wikimedia.org") {
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build()

    private fun request(path: String) = HttpRequest.newBuilder(URI(base + path)).header("User-Agent", USER_AGENT).timeout(Duration.ofMinutes(10))

    fun text(path: String): String? = retrying(path) {
        val response = client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString())
        when (response.statusCode()) {
            200 -> response.body()
            404 -> null
            else -> error("HTTP ${response.statusCode()} for $path")
        }
    }

    /** Bytes [from] (inclusive) to [to] (exclusive) of [path]. */
    fun range(path: String, from: Long, to: Long): ByteArray = retrying(path) {
        val response = client.send(request(path).header("Range", "bytes=$from-${to - 1}").GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        check(response.statusCode() == 206) { "HTTP ${response.statusCode()} for a range of $path" }
        response.body().also { check(it.size.toLong() == to - from) { "short read of $path: ${it.size} of ${to - from} bytes" } }
    }

    fun stream(path: String): InputStream = retrying(path) {
        val response = client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
        check(response.statusCode() == 200) { "HTTP ${response.statusCode()} for $path" }
        response.body()
    }

    private fun <T> retrying(path: String, block: () -> T): T {
        repeat(6) { attempt ->
            try {
                return block()
            } catch (e: Exception) {
                if (attempt == 5) throw e
                System.err.println("  dumps server: ${e.message ?: e}; trying $path again")
                Thread.sleep(5000L shl attempt)
            }
        }
        error("unreachable")
    }

    /** The newest [wiki] dump whose multistream file and index are finished. */
    fun latest(wiki: String = "enwiki"): DumpFiles {
        val listing = text("/$wiki/") ?: error("no dumps listed for $wiki")
        val dates = Regex("href=\"(\\d{8})/\"").findAll(listing).map { it.groupValues[1] }.toList().sortedDescending()
        for (date in dates.take(4)) {
            val status = text("/$wiki/$date/dumpstatus.json")?.let { DataJson.parseToJsonElement(it).jsonObject } ?: continue
            val job = status["jobs"]?.jsonObject?.get("articlesmultistreamdumprecombine")?.jsonObject ?: continue
            if (job["status"]?.string() != "done") continue
            val files = job["files"]?.jsonObject ?: continue
            val data = files["$wiki-$date-pages-articles-multistream.xml.bz2"]?.jsonObject ?: continue
            val index = files["$wiki-$date-pages-articles-multistream-index.txt.bz2"]?.jsonObject ?: continue
            return DumpFiles(date, data.getValue("url").string()!!, data.getValue("size").string()!!.toLong(), index.getValue("url").string()!!)
        }
        error("no finished $wiki dump among ${dates.take(4)}")
    }
}

/** The episode-list articles of one dump, and the redirects to them. */
class EpisodeListStore(path: Path) : AutoCloseable {
    private val connection: Connection

    init {
        path.toAbsolutePath().parent?.createDirectories()
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        connection.createStatement().use { s ->
            s.executeUpdate("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            s.executeUpdate("CREATE TABLE IF NOT EXISTS pages (title TEXT PRIMARY KEY, text BLOB NOT NULL)")
            s.executeUpdate("CREATE TABLE IF NOT EXISTS redirects (title TEXT PRIMARY KEY, target TEXT NOT NULL)")
            s.executeUpdate("CREATE TABLE IF NOT EXISTS done (chunk INTEGER PRIMARY KEY)")
        }
    }

    /** The dump date, e.g. `20261201`, once a pass over it has finished; null before. */
    val completeDate: String? get() = meta("date")?.takeIf { meta("complete") == "true" }

    @Synchronized fun meta(key: String): String? =
        connection.prepareStatement("SELECT value FROM meta WHERE key = ?").use { it.setString(1, key); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null } }

    @Synchronized fun setMeta(key: String, value: String) {
        connection.prepareStatement("INSERT OR REPLACE INTO meta VALUES (?, ?)").use { it.setString(1, key); it.setString(2, value); it.executeUpdate() }
    }

    /** Starts over for the dump of [date]. */
    @Synchronized fun reset(date: String) {
        connection.createStatement().use { s -> listOf("meta", "pages", "redirects", "done").forEach { s.executeUpdate("DELETE FROM $it") } }
        setMeta("date", date)
    }

    @Synchronized fun doneChunks(): Set<Int> =
        connection.createStatement().use { s -> s.executeQuery("SELECT chunk FROM done").use { r -> buildSet { while (r.next()) add(r.getInt(1)) } } }

    /** Saves what one piece of the file held, and marks it done, together. */
    @Synchronized fun saveChunk(chunk: Int, pages: List<Pair<String, String>>, redirects: List<Pair<String, String>>) {
        connection.autoCommit = false
        try {
            connection.prepareStatement("INSERT OR REPLACE INTO pages VALUES (?, ?)").use { st ->
                pages.forEach { (title, text) -> st.setString(1, title); st.setBytes(2, gzip(text)); st.addBatch() }
                st.executeBatch()
            }
            connection.prepareStatement("INSERT OR REPLACE INTO redirects VALUES (?, ?)").use { st ->
                redirects.forEach { (title, target) -> st.setString(1, title); st.setString(2, target); st.addBatch() }
                st.executeBatch()
            }
            connection.prepareStatement("INSERT OR REPLACE INTO done VALUES (?)").use { it.setInt(1, chunk); it.executeUpdate() }
            connection.commit()
        } catch (e: Exception) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    /** Ends a pass: drops redirects to pages that weren't kept, and the progress list. */
    @Synchronized fun finish() {
        connection.createStatement().use { s ->
            s.executeUpdate("DELETE FROM redirects WHERE target NOT IN (SELECT title FROM pages)")
            s.executeUpdate("DELETE FROM done")
        }
        setMeta("complete", "true")
        connection.createStatement().use { it.executeUpdate("VACUUM") }
    }

    /** The wikitext of [title], following a redirect; null if the dump has no episode list by that name. */
    @Synchronized fun wikitext(title: String): String? {
        val name = canonicalTitle(title)
        val target = page(name)?.let { return it } ?: connection.prepareStatement("SELECT target FROM redirects WHERE title = ?").use {
            it.setString(1, name); it.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
        }
        return target?.let { page(canonicalTitle(it)) }
    }

    @Synchronized fun counts(): Pair<Int, Int> = connection.createStatement().use { s ->
        val pages = s.executeQuery("SELECT count(*) FROM pages").use { it.next(); it.getInt(1) }
        val redirects = s.executeQuery("SELECT count(*) FROM redirects").use { it.next(); it.getInt(1) }
        pages to redirects
    }

    private fun page(title: String): String? = connection.prepareStatement("SELECT text FROM pages WHERE title = ?").use {
        it.setString(1, title); it.executeQuery().use { r -> if (r.next()) gunzip(r.getBytes(1)) else null }
    }

    override fun close() = connection.close()

    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
    private fun gunzip(bytes: ByteArray): String = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().decodeToString() }
}

/** A title as Wikipedia stores it: spaces, not underscores, first letter capital, no section. */
internal fun canonicalTitle(title: String): String =
    title.substringBefore('#').replace('_', ' ').replace(Regex("\\s+"), " ").trim().replaceFirstChar { it.uppercaseChar() }

/** An article in the dump's XML. */
internal class DumpPage(val title: String, val namespace: Int, val redirect: String?, val text: String)

/** The articles in a piece of the dump's XML (a block of `<page>` elements). */
internal fun pagesIn(xml: String): Sequence<DumpPage> = sequence {
    var at = 0
    while (true) {
        val start = xml.indexOf("<page>", at)
        if (start < 0) break
        val end = xml.indexOf("</page>", start)
        if (end < 0) break
        at = end + 7
        val page = xml.substring(start, end)
        val title = between(page, "<title>", "</title>")?.let(::unescapeXml) ?: continue
        val namespace = between(page, "<ns>", "</ns>")?.trim()?.toIntOrNull() ?: continue
        val redirect = Regex("<redirect title=\"([^\"]*)\"").find(page)?.groupValues?.get(1)?.let(::unescapeXml)
        val textTag = page.indexOf("<text")
        val text = if (textTag < 0) "" else {
            val close = page.indexOf('>', textTag)
            if (close < 0 || page[close - 1] == '/') "" else unescapeXml(page.substring(close + 1, page.indexOf("</text>", close).takeIf { it >= 0 } ?: page.length))
        }
        yield(DumpPage(title, namespace, redirect, text))
    }
}

private fun between(text: String, open: String, close: String): String? {
    val a = text.indexOf(open).takeIf { it >= 0 } ?: return null
    val b = text.indexOf(close, a + open.length).takeIf { it >= 0 } ?: return null
    return text.substring(a + open.length, b)
}

internal fun unescapeXml(text: String): String {
    if ('&' !in text) return text
    return text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#039;", "'").replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { String(Character.toChars(it.groupValues[1].toInt())) }
        .replace("&amp;", "&")
}

private val EPISODE_TABLE = Regex("(?i)\\{\\{\\s*episode[ _]list")
private val MAYBE_EPISODE_LIST = Regex("(?i)episode|season|series|\\(tv|miniseries|serial|part \\d|volume|chapter")

/** What a pass keeps of an article: the article itself, as a redirect worth keeping, or nothing. */
internal fun kept(page: DumpPage): Pair<String, String>? = when {
    page.namespace != 0 -> null
    page.redirect != null -> if (MAYBE_EPISODE_LIST.containsMatchIn(page.title)) page.title to page.redirect else null
    EPISODE_TABLE.containsMatchIn(page.text) -> page.title to page.text
    else -> null
}

/** The start of each compressed block, from the index's lines (`offset:page id:title`), plus the file's end. */
internal fun blockStarts(index: InputStream, fileSize: Long): LongArray {
    val starts = ArrayList<Long>(300_000).apply { add(0L) }
    BZip2CompressorInputStream(index.buffered(1 shl 20), true).bufferedReader().useLines { lines ->
        lines.forEach { line ->
            val offset = line.substring(0, line.indexOf(':').coerceAtLeast(0)).toLongOrNull() ?: return@forEach
            if (offset > starts.last()) starts += offset
        }
    }
    if (fileSize > starts.last()) starts += fileSize
    return starts.toLongArray()
}

/** Groups blocks into pieces of about [size] bytes: each piece is a list of indexes into [starts]. */
internal fun pieces(starts: LongArray, size: Long): List<IntRange> {
    val result = mutableListOf<IntRange>()
    var first = 0
    for (i in 1 until starts.size) {
        if (starts[i] - starts[first] >= size || i == starts.size - 1) {
            result += first until i
            first = i
        }
    }
    return result
}

/**
 * Makes one pass over the dump: [fetch] gives bytes of the data file, [index] streams its index.
 * Pieces already done (from a pass that stopped) are skipped. [workers] threads unpack and read the
 * pieces while the next one downloads.
 */
fun passOverDump(
    store: EpisodeListStore,
    files: DumpFiles,
    fetch: (from: Long, to: Long) -> ByteArray,
    index: () -> InputStream,
    workers: Int = 3,
    pieceBytes: Long = 16L shl 20,
    log: (String) -> Unit = ::println,
) {
    if (store.meta("date") != files.date) store.reset(files.date)
    log("Reading the index of the ${files.date} dump…")
    val starts = index().use { blockStarts(it, files.dataSize) }
    val all = pieces(starts, pieceBytes)
    val done = store.doneChunks()
    val todo = all.indices.filter { it !in done }
    log("${starts.size - 1} blocks in ${all.size} pieces; ${todo.size} to go")

    val pool = Executors.newFixedThreadPool(workers)
    val inFlight = Semaphore(workers + 1)
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
    val bytesDone = AtomicLong()
    val totalBytes = todo.sumOf { starts[all[it].last + 1] - starts[all[it].first] }
    val began = System.nanoTime()
    var lastReport = 0L
    try {
        for (n in todo) {
            failure.get()?.let { throw it }
            val blocks = all[n]
            val from = starts[blocks.first]
            val to = starts[blocks.last + 1]
            val bytes = fetch(from, to)
            inFlight.acquire()
            pool.execute {
                try {
                    val pages = mutableListOf<Pair<String, String>>()
                    val redirects = mutableListOf<Pair<String, String>>()
                    for (b in blocks) {
                        val offset = (starts[b] - from).toInt()
                        val length = (starts[b + 1] - starts[b]).toInt()
                        val xml = BZip2CompressorInputStream(ByteArrayInputStream(bytes, offset, length)).use { it.readBytes().decodeToString() }
                        pagesIn(xml).forEach { page ->
                            val keep = kept(page) ?: return@forEach
                            if (page.redirect != null) redirects += keep else pages += keep
                        }
                    }
                    store.saveChunk(n, pages, redirects)
                    bytesDone.addAndGet(to - from)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    inFlight.release()
                }
            }
            val now = System.nanoTime()
            if (now - lastReport > 60_000_000_000L) {
                lastReport = now
                val seconds = (now - began) / 1e9
                val rate = bytesDone.get() / seconds.coerceAtLeast(1.0)
                val left = if (rate > 0) ((totalBytes - bytesDone.get()) / rate / 60).toInt() else -1
                val (kept, _) = store.counts()
                log("  %.1f%% (%.1f MB/s), %d episode lists so far, about %d min left".format(100.0 * bytesDone.get() / totalBytes, rate / 1e6, kept, left))
            }
        }
    } finally {
        // Let pieces already fetched finish and be saved, even when stopping on an error.
        pool.shutdown()
        pool.awaitTermination(1, java.util.concurrent.TimeUnit.HOURS)
    }
    failure.get()?.let { throw it }
    store.finish()
    val (pages, redirects) = store.counts()
    log("Done: $pages articles with episode tables, $redirects redirects to them, from the ${files.date} dump")
}
