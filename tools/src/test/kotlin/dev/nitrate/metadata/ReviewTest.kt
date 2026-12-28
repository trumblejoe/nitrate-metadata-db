package dev.nitrate.metadata

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReviewTest {
    private fun git(root: Path, vararg args: String) {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false", *args))
            .directory(root.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        p.waitFor(60, TimeUnit.SECONDS)
        check(p.exitValue() == 0) { "git ${args.joinToString(" ")}: $out" }
    }

    /** A repository with the example data, the owner "boss", trusted "helper", and the example series locked. */
    private fun base(locked: Boolean = true): Path {
        val root = repo(series = listOf(sourced))
        root.resolve(GOVERNANCE_DIR).createDirectories()
        root.resolve(GOVERNANCE_DIR).resolve(TRUST_FILE).writeText("{\n  \"owner\": \"boss\",\n  \"trusted\": [\n    {\n      \"github\": \"helper\",\n      \"added\": \"2026-12-06\"\n    }\n  ]\n}\n")
        root.resolve(GOVERNANCE_DIR).resolve(LOCKS_FILE).writeText("[]\n")
        if (locked) lockEntry(root, SERIES, "boss", "Complete")
        git(root, "init", "-q", "-b", "main")
        git(root, "add", "-A")
        git(root, "commit", "-q", "-m", "base")
        return root
    }

    private val sourced = EXAMPLE_SERIES.copy(
        overview = mapOf("en" to "Imported overview."),
        sources = listOf(EntrySource("wikidata", "Q100", "2026-12-06"), EntrySource("wikipedia:en", "The Lighthouse Keepers", "2026-12-06")),
        provenance = mapOf("overview.en" to Provenance("wikipedia:en"), "first_aired" to Provenance("wikidata")),
    )

    private fun change(root: Path, series: Series) = write(root, pathFor(series.id), Series.serializer(), series)

    private fun messages(report: ReviewReport, severity: Severity) = report.findings.filter { it.severity == severity }.map { it.message }

    @Test
    fun `an entry moved between data and full is reviewed as a move, not a deletion and an addition`() {
        val root = base(locked = false)
        moveEntries(root, Tier.FULL, listOf(SERIES))
        val report = review(root, "HEAD", null, "stranger")
        val file = report.files.single { it.entry == SERIES }
        assertEquals("moved", file.status)
        assertEquals(listOf(0, 0, 0), listOf(file.added, file.changed, file.removed))
        assertEquals(emptyList(), report.findings.filter { it.severity != Severity.INFO }, "${report.findings}")
        assertEquals(1, report.files.count { it.entry == SERIES })
    }

    @Test
    fun `a locked entry may be changed only by the owner or trusted people`() {
        val root = base()
        change(root, sourced.copy(title = sourced.title + ("de" to "Die Leuchtturmwärter")))
        val stranger = review(root, "HEAD", null, "stranger")
        assertTrue(stranger.blocked)
        assertTrue(messages(stranger, Severity.BLOCK).any { "is locked" in it }, "${stranger.findings}")
        assertEquals(1, stranger.files.single().added)
        assertTrue(!review(root, "HEAD", null, "helper").blocked)
        assertTrue(!review(root, "HEAD", null, "boss").blocked)
    }

    @Test
    fun `people can't credit their own values to an import source`() {
        val root = base(locked = false)
        change(root, sourced.copy(overview = mapOf("en" to "My own words."), firstAired = "2019-03-02"))
        val report = review(root, "HEAD", null, "stranger")
        assertTrue(messages(report, Severity.BLOCK).any { "overview.en" in it && "still credited" in it }, "${report.findings}")
        // Done properly: the provenance entry goes with the edit.
        change(root, sourced.copy(overview = mapOf("en" to "My own words."), provenance = sourced.provenance - "overview.en"))
        assertTrue(!review(root, "HEAD", null, "stranger").blocked)
        // The Import workflow updates what it imported.
        change(root, sourced.copy(overview = mapOf("en" to "Wikipedia's new words.")))
        assertEquals(emptyList(), review(root, "HEAD", null, IMPORT_BOT).findings)
    }

    @Test
    fun `AI-written text is checked against its source, then against the whole article`() {
        val root = base(locked = false)
        var fetched = 0
        val article = "The Lighthouse Keepers follows Ada and Tom, keepers on Gull Island."
        val ai = AiTextCheck({ setOf("keepers", "island") }) { _, _ -> fetched++; article }
        fun premise(text: String, source: String = "wikipedia:en") = sourced.copy(
            premise = mapOf("en" to text),
            provenance = sourced.provenance + ("premise.en" to Provenance(source, aiGenerated = true)),
        )
        // Not in the overview kept, but in the article it was condensed from.
        change(root, premise("On Gull Island, the keepers Ada and Tom tend the light."))
        assertEquals(emptyList(), review(root, "HEAD", null, "boss", ai = ai).findings.filter { it.severity != Severity.INFO })
        assertEquals(1, fetched)
        // In neither: written from memory?
        change(root, premise("On Gull Island, Ada and Tom tend the light with Spock until 2266."))
        val report = review(root, "HEAD", null, "boss", ai = ai)
        assertTrue(messages(report, Severity.WARN).any { "premise.en" in it && "Spock" in it && "2266" in it && "memory" in it }, "${report.findings}")
    }

    @Test
    fun `governance, workflows and code in text are checked`() {
        val root = base(locked = false)
        root.resolve(GOVERNANCE_DIR).resolve(LOCKS_FILE).writeText("[]\n\n")
        root.resolve("audit").createDirectories()
        root.resolve("audit/2026-12.jsonl").writeText("{}\n")
        root.resolve(".github/workflows").createDirectories()
        root.resolve(".github/workflows/x.yml").writeText("on: push\n")
        change(root, sourced.copy(title = sourced.title + ("fr" to "<script>alert(1)</script>")))
        val report = review(root, "HEAD", null, "helper")
        val blocks = messages(report, Severity.BLOCK)
        assertTrue(blocks.any { "only the owner may change governance" in it }, "$blocks")
        assertTrue(blocks.any { "markup" in it }, "$blocks")
        assertTrue(blocks.any { "audit log" in it }, "$blocks")
        assertTrue(messages(report, Severity.WARN).any { "workflows" in it })
        assertTrue(review(root, "HEAD", null, "stranger").findings.any { it.severity == Severity.BLOCK && "workflows" in it.message })
    }

    @Test
    fun `mass deletions and changed ids are flagged`() {
        val root = base(locked = false)
        change(root, sourced.copy(episodes = emptyList(), orderings = emptyMap(), externalIds = sourced.externalIds + ("imdb" to "tt9999999")))
        val report = review(root, "HEAD", null, "stranger")
        val warns = messages(report, Severity.WARN)
        assertTrue(warns.any { "values removed" in it }, "$warns")
        assertTrue(warns.any { "external_ids.imdb" in it }, "$warns")
        assertTrue(warns.any { "ordering removed" in it }, "$warns")
        assertTrue(report.markdown().contains("Needs a look"))
    }

    @Test
    fun `the report names what changed, and says the same thing about several entries once`() {
        val warn = { f: String -> Finding(Severity.WARN, f, "overview.en: changed by boss") }
        val files = listOf("Fog" to "tv-aaaaaaa1", "Bell [x](y)" to "tv-aaaaaaa2").map { (n, id) -> FileChange("data/series/aa/$id.json", "modified", id, n) } +
            FileChange("data/people/bb/pp-bbbbbbb1.json", "added", "pp-bbbbbbb1", "Ann Example") + FileChange("docs/x.md", "modified")
        val text = ReviewReport("t", "a", "b", "boss", "owner", null, files, listOf(warn(files[0].file), warn(files[1].file))).markdown()
        assertTrue("**Series (2):** Bell \\[x](y), Fog\n" in text, text)
        assertTrue("**People (1):** Ann Example" in text, text)
        assertTrue("| ⚠️ | Fog, Bell \\[x](y) | overview.en: changed by boss |" in text, text)
        assertTrue("| Fog | `tv-aaaaaaa1` | modified |" in text, text)
    }

    @Test
    fun `an entry is shown by its English title and year`() {
        fun name(json: String) = displayName(DataJson.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject)
        assertEquals("Fog (2019)", name("""{"title":{"de":"Nebel","en":"Fog"},"first_aired":"2019-02-01"}"""))
        assertEquals("Nebel (2003)", name("""{"title":{"fr":"Brume","de":"Nebel"},"original_language":"de","release_dates":[{"date":"2004-01-01"},{"date":"2003-05"}]}"""))
        assertEquals("Ann Example", name("""{"name":{"en":"Ann Example"}}"""))
        assertEquals(null, displayName(null))
    }

    @Test
    fun `a title taken out of a collection is excluded too, and what's put in isn't credited to an import`() {
        val root = base(locked = false)
        val c = TitleCollection("co-00000001", CollectionKind.FRANCHISE, mapOf("en" to "Keepers"), contains = listOf(CollectionItem(SERIES, source = "wikidata"), CollectionItem(MOVIE, source = "wikidata")))
        fun save(c: TitleCollection) = write(root, pathFor(c.id), TitleCollection.serializer(), c)
        save(c)
        git(root, "add", "-A")
        git(root, "commit", "-q", "-m", "collection")
        save(c.copy(contains = c.contains.take(1)))
        assertTrue(messages(review(root, "HEAD", null, "stranger"), Severity.WARN).any { MOVIE in it && "add it to excluded" in it })
        save(c.copy(contains = c.contains.take(1), excluded = listOf(MOVIE)))
        assertEquals(emptyList(), messages(review(root, "HEAD", null, "stranger"), Severity.WARN))
        save(c.copy(contains = c.contains + CollectionItem("mv-00000009", source = "wikidata")))
        assertTrue(messages(review(root, "HEAD", null, "stranger"), Severity.BLOCK).any { "credited to wikidata" in it })
    }
}
