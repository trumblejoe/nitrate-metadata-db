package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.zip.GZIPInputStream
import kotlin.io.path.inputStream
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BuildTest {
    private fun built(tier: Tier = Tier.CORE): Pair<Path, Manifest> {
        val result = validate(repo())
        assertEquals(emptyList(), result.problems)
        val out = Files.createTempDirectory("nmdb-build")
        return out to build(result.database, out, sourceCommit = "abc123", tier = tier)
    }

    private fun <T> query(out: Path, sql: String, vararg args: Any, read: (java.sql.ResultSet) -> T): List<T> =
        DriverManager.getConnection("jdbc:sqlite:${out.resolve(DATABASE_FILE).takeIf { Files.exists(it) } ?: out.resolve(Tier.FULL.databaseFile)}").use { c: Connection ->
            c.prepareStatement(sql).use { s ->
                args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
                s.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
            }
        }

    private fun strings(out: Path, sql: String, vararg args: Any) = query(out, sql, *args) { it.getString(1) }

    @Test
    fun `episodes are found by number in each ordering`() {
        val (out) = built()
        val sql = "SELECT episode_id FROM episode_numbers WHERE series_id = ? AND ordering = ? AND season = ? AND number = ?"
        assertEquals(listOf(E3), strings(out, sql, SERIES, "aired", 2, 1))
        assertEquals(listOf(E3), strings(out, sql, SERIES, "dvd", 1, 3))
        assertEquals(listOf(SPECIAL), strings(out, sql, SERIES, "aired", 0, 1))
        assertEquals(
            listOf(listOf(2, 1, null)),
            query(out, "SELECT airs_before_season, airs_before_episode, airs_after_season FROM special_placements WHERE episode_id = ?", SPECIAL) { rs ->
                (1..3).map { i -> rs.getObject(i) as Int? }
            },
        )
        assertEquals(listOf(E2), strings(out, "SELECT id FROM episodes WHERE series_id = ? AND aired = ?", SERIES, "2019-03-08"))
    }

    @Test
    fun `specials keep their kind and a combined special its parts in order`() {
        val p1 = "ep-000000p1"
        val p2 = "ep-000000p2"
        val aired = EXAMPLE_SERIES.orderings.getValue("aired")
        val series = EXAMPLE_SERIES.copy(
            episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) it.copy(kind = SpecialKind.SPECIAL, parts = listOf(p1, p2)) else it } +
                listOf(Episode(p1, title = mapOf("en" to "Part One"), kind = SpecialKind.WEBISODE), Episode(p2, title = mapOf("en" to "Part Two"), kind = SpecialKind.WEBISODE)),
            orderings = EXAMPLE_SERIES.orderings + ("aired" to aired.copy(seasons = aired.seasons.map { if (it.number == 0) it.copy(episodes = listOf(p1, p2) + it.episodes) else it })),
        )
        val result = validate(repo(series = listOf(series)))
        assertEquals(emptyList(), result.problems)
        val out = Files.createTempDirectory("nmdb-build")
        build(result.database, out, sourceCommit = "abc123")
        assertEquals(listOf("webisode", "webisode", "special"), listOf(p1, p2, SPECIAL).flatMap { strings(out, "SELECT kind FROM episodes WHERE id = ?", it) })
        assertEquals(listOf(p1, p2), strings(out, "SELECT part_id FROM episode_parts WHERE episode_id = ? ORDER BY position", SPECIAL))
        assertEquals(listOf(null), strings(out, "SELECT kind FROM episodes WHERE id = ?", E1))

        val cut = EXAMPLE_SERIES.copy(episodes = EXAMPLE_SERIES.episodes.map { if (it.id == SPECIAL) it.copy(kind = SpecialKind.EXTENDED, cutOf = E1) else it })
        val withCut = validate(repo(series = listOf(cut)))
        assertEquals(emptyList(), withCut.problems)
        val out2 = Files.createTempDirectory("nmdb-build")
        build(withCut.database, out2, sourceCommit = "abc123")
        assertEquals(listOf(SPECIAL), strings(out2, "SELECT id FROM episodes WHERE cut_of = ?", E1))
    }

    @Test
    fun `entries are found by external id and by title`() {
        val (out) = built()
        assertEquals(listOf(SERIES), strings(out, "SELECT entity_id FROM external_ids WHERE source = 'tvdb' AND value = '999001'"))
        val search = "SELECT DISTINCT entity_id FROM search WHERE search MATCH ? ORDER BY entity_id"
        assertEquals(listOf(MOVIE, SERIES), strings(out, search, "lighthouse keepers"))
        assertEquals(listOf(SERIES), strings(out, search, "gardiens phare"))
        assertEquals(listOf(SERIES), strings(out, search, "ile"), "accents are ignored")
        assertEquals(listOf(BRUNO), strings(out, search, "bruno"))
    }

    @Test
    fun `text, lists and credits keep their order and languages`() {
        // Full keeps every language (core only English and Japanese: TiersTest).
        val (out) = built(Tier.FULL)
        assertEquals(listOf("Les Gardiens du phare"), strings(out, "SELECT value FROM texts WHERE entity_id = ? AND field = 'title' AND lang = 'fr'", SERIES))
        assertEquals(listOf("drama", "mystery"), strings(out, "SELECT value FROM entity_values WHERE entity_id = ? AND kind = 'genre' ORDER BY position", SERIES))
        assertEquals(listOf("$ALICE actor Maud", "$BRUNO creator null"), query(out, "SELECT person_id, role, character FROM credits WHERE entity_id = ? ORDER BY position", SERIES) {
            "${it.getString(1)} ${it.getString(2)} ${it.getString(3)}"
        })
        assertEquals(listOf("2021"), strings(out, "SELECT year FROM movies WHERE id = ?", MOVIE))
        assertEquals(listOf("2019"), strings(out, "SELECT year FROM series WHERE id = ?", SERIES))
        assertEquals(listOf("absolute absolute 1", "aired aired 1", "dvd dvd 1"), query(out, "SELECT ordering, type, is_default FROM orderings WHERE series_id = ? ORDER BY ordering", SERIES) {
            "${it.getString(1)} ${it.getString(2)} ${it.getInt(3)}"
        })
        assertEquals(listOf("island null 0", "isolation wikipedia:en 1"), query(out, "SELECT tag, source, ai_generated FROM entity_tags WHERE entity_id = ? ORDER BY position", SERIES) {
            "${it.getString(1)} ${it.getString(2)} ${it.getInt(3)}"
        })
        assertEquals(listOf("storms"), strings(out, "SELECT tag FROM entity_tags WHERE entity_id = ?", E2))
        assertEquals(listOf("setting Île"), query(out, "SELECT category, value FROM tags JOIN tag_texts ON tag = id WHERE id = 'island' AND field = 'name' AND lang = 'fr'") {
            "${it.getString(1)} ${it.getString(2)}"
        })
        assertEquals(listOf("Specials"), strings(out, "SELECT value FROM season_texts WHERE series_id = ? AND ordering = 'aired' AND number = 0", SERIES))
    }

    @Test
    fun `the database and manifest carry the license and reservation`() {
        val (out, manifest) = built()
        assertEquals(listOf(LICENSE_ID), strings(out, "SELECT value FROM meta WHERE key = 'license'"))
        assertEquals(listOf(TDM_RESERVATION), strings(out, "SELECT value FROM meta WHERE key = 'tdm_reservation'"))
        assertEquals(listOf(SCHEMA_VERSION.toString()), strings(out, "SELECT value FROM meta WHERE key = 'schema_version'"))
        assertEquals(Counts(series = 1, episodes = 5, movies = 1, people = 2, collections = 0), manifest.counts)
        assertEquals(manifest, DataJson.decodeFromString(Manifest.serializer(), out.resolve(MANIFEST_FILE).readText()))
        val written = out.resolve(MANIFEST_FILE).readText()
        listOf("\"license\"", "\"credit\"", "\"tdm_reservation\"").forEach { assertTrue(it in written, "$it missing from $written") }
        assertEquals(manifest.sha256, sha256(out.resolve(ARCHIVE_FILE)))
    }

    @Test
    fun `the archive holds the database`() {
        val (out) = built()
        val unpacked = GZIPInputStream(out.resolve(ARCHIVE_FILE).inputStream()).use { it.readBytes() }
        assertContentEquals(out.resolve(DATABASE_FILE).readBytes(), unpacked)
    }

    @Test
    fun `the same data builds the same bytes`() {
        val (_, first) = built()
        val (_, second) = built()
        assertEquals(first.databaseSha256, second.databaseSha256)
        assertEquals(first.sha256, second.sha256)
    }
}
