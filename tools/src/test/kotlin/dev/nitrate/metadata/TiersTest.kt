package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Core and full (Tiers.kt): what each database holds, where entries live, and moving between them. */
class TiersTest {
    private val carla = "pp-c9d8e7f6"

    /** The example repository, with a Japanese title on the series and a third person only the movie credits. */
    private fun repo(): Path {
        val series = EXAMPLE_SERIES.copy(title = EXAMPLE_SERIES.title + ("ja" to "灯台守"))
        val film = movie.copy(credits = movie.credits + Credit(carla, Role.COMPOSER))
        return repo(series = listOf(series), movies = listOf(film), people = listOf(alice, bruno, Person(carla, name = mapOf("en" to "Carla Example"))))
    }

    /** Moves [id]'s file from data/ to full/, as `nmdb move full` would without placing people. */
    private fun toFull(root: Path, id: String) {
        val to = root.resolve("full").resolve(pathFor(id))
        to.parent.createDirectories()
        Files.move(root.resolve("data").resolve(pathFor(id)), to)
    }

    private fun built(root: Path, tier: Tier): Pair<Path, Manifest> {
        val result = validate(root)
        assertEquals(emptyList(), result.problems)
        val out = Files.createTempDirectory("nmdb-tier")
        return out to build(result.database, out, sourceCommit = "abc123", tier = tier)
    }

    private fun strings(db: Path, sql: String, vararg args: Any): List<String> =
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.prepareStatement(sql).use { s ->
                args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
                s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    @Test
    fun `core keeps text in English and Japanese only, but finds titles in every language`() {
        val (out, manifest) = built(repo(), Tier.CORE)
        val db = out.resolve(Tier.CORE.databaseFile)
        assertEquals(listOf("en", "ja"), strings(db, "SELECT lang FROM texts WHERE entity_id = ? AND field = 'title' ORDER BY lang", SERIES))
        assertEquals(listOf(SERIES), strings(db, "SELECT DISTINCT entity_id FROM search WHERE search MATCH 'gardiens'"))
        assertEquals(emptyList(), strings(db, "SELECT value FROM tag_texts WHERE lang = 'fr'"))
        assertEquals("core", manifest.tier)
        assertEquals(Tier.CORE.archiveFile, manifest.file)
    }

    @Test
    fun `a title with no English or Japanese one keeps its original language in core`() {
        val film = movie.copy(title = mapOf("fr" to "Les Gardiens : le film", "de" to "Die Wärter"), originalLanguage = "fr")
        val root = repo(movies = listOf(film))
        val (out) = built(root, Tier.CORE)
        assertEquals(listOf("fr"), strings(out.resolve(Tier.CORE.databaseFile), "SELECT lang FROM texts WHERE entity_id = ? AND field = 'title'", MOVIE))
    }

    @Test
    fun `full keeps every language, in files of its own`() {
        val (out, manifest) = built(repo(), Tier.FULL)
        val db = out.resolve(Tier.FULL.databaseFile)
        assertEquals(listOf("en", "fr", "ja"), strings(db, "SELECT lang FROM texts WHERE entity_id = ? AND field = 'title' ORDER BY lang", SERIES))
        assertEquals("full", manifest.tier)
        assertEquals("nitrate-metadata-full.sqlite.gz", manifest.file)
        assertTrue(out.resolve("nitrate-metadata-full.json").exists())
        assertFalse(out.resolve(MANIFEST_FILE).exists())
    }

    @Test
    fun `entries in full are left out of core and are in full`() {
        val root = repo()
        toFull(root, MOVIE)
        toFull(root, carla)
        val (core, coreManifest) = built(root, Tier.CORE)
        assertEquals(emptyList(), strings(core.resolve(Tier.CORE.databaseFile), "SELECT id FROM movies"))
        assertEquals(listOf(ALICE, BRUNO), strings(core.resolve(Tier.CORE.databaseFile), "SELECT id FROM people ORDER BY id"))
        assertEquals(Counts(series = 1, episodes = 5, movies = 0, people = 2, collections = 0), coreManifest.counts)
        val (full) = built(root, Tier.FULL)
        assertEquals(listOf(MOVIE), strings(full.resolve(Tier.FULL.databaseFile), "SELECT id FROM movies"))
        assertEquals(listOf(ALICE, carla, BRUNO), strings(full.resolve(Tier.FULL.databaseFile), "SELECT id FROM people ORDER BY id"))
    }

    @Test
    fun `a core entry's people must be in core, and an entry in one folder only`() {
        val root = repo()
        toFull(root, ALICE)
        val problems = validate(root).problems.map { it.toString() }
        assertTrue(problems.any { it.startsWith("data/series/") && "$ALICE is in full/people" in it }, problems.joinToString("\n"))

        val twice = repo()
        val copy = twice.resolve("full").resolve(pathFor(MOVIE))
        copy.parent.createDirectories()
        Files.copy(twice.resolve("data").resolve(pathFor(MOVIE)), copy)
        assertTrue(validate(twice).problems.any { "already used" in it.message }, validate(twice).problems.joinToString("\n"))
    }

    @Test
    fun `moving a title takes the people only it credits along, and back`() {
        val root = repo()
        moveEntries(root, Tier.FULL, listOf(MOVIE))
        assertTrue(root.resolve("full").resolve(pathFor(MOVIE)).exists())
        assertTrue(root.resolve("full").resolve(pathFor(carla)).exists())
        // Alice and Bruno are credited by the series too, which is core.
        assertTrue(root.resolve("data").resolve(pathFor(ALICE)).exists())
        assertEquals(emptyList(), validate(root).problems)
        assertEquals(setOf(MOVIE, carla), validate(root).database.full)

        moveEntries(root, Tier.CORE, listOf(MOVIE))
        assertTrue(root.resolve("data").resolve(pathFor(carla)).exists())
        assertEquals(emptySet(), validate(root).database.full)
    }

    @Test
    fun `core's backfill stops at its bar, and full's starts below it`() {
        assertTrue(backfillSteps(Tier.CORE).all { it >= CORE_MIN_WIKIPEDIAS })
        assertTrue(backfillSteps(Tier.FULL).all { it < CORE_MIN_WIKIPEDIAS })
        assertEquals(BACKFILL_STEPS, backfillSteps(Tier.CORE) + backfillSteps(Tier.FULL))
        assertEquals("imports/full/discovered-movie.txt", importsPath(Path.of("x", "imports", "full", "discovered-movie.txt")))
        assertEquals("imports/discovered-movie.txt", importsPath(Path.of("x", "imports", "discovered-movie.txt")))
    }

    @Test
    fun `provenance of dropped text is dropped with it`() {
        assertEquals("fr", textLanguage("overview.fr"))
        assertEquals("en", textLanguage("premise.en"))
        assertEquals(null, textLanguage("external_ids.tmdb"))
        assertEquals(null, textLanguage("aired"))
        assertTrue(inCore("ja-Latn"))
        assertFalse(inCore("fr"))
    }

    @Test
    fun `full's files are checked like data's`() {
        val root = repo()
        toFull(root, MOVIE)
        val path = root.resolve("full").resolve(pathFor(MOVIE))
        Files.writeString(path, path.readText().replace("\n", "\n  ").trimEnd() + "\n")
        assertTrue(validate(root).problems.any { it.file.startsWith("full/movies/") })
    }
}
