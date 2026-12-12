package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.GZIPInputStream
import kotlin.io.path.copyTo
import kotlin.io.path.inputStream
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Update files: what changed between two releases, applied the way the plugin applies them. */
class PatchTest {
    private fun built(root: Path): Path {
        val result = validate(root)
        assertEquals(emptyList(), result.problems)
        return Files.createTempDirectory("nmdb-patch").also { build(result.database, it, sourceCommit = null) }
    }

    private fun manifest(out: Path) = DataJson.decodeFromString(Manifest.serializer(), out.resolve(MANIFEST_FILE).readText())

    private val before = repo()
    private val after = repo(
        series = listOf(EXAMPLE_SERIES.copy(
            title = EXAMPLE_SERIES.title + ("de" to "Die Leuchtturmwärter"),
            overview = mapOf("en" to "Two keepers, one island."),
            premise = mapOf("en" to "The supply boat is late."),
        )),
        movies = listOf(movie.copy(runtimeMinutes = 99)),
    )

    /** Applies [patch] to [database] as the plugin does: deletes by key, replaced groups, then inserts. */
    private fun apply(patch: Path, database: Path) {
        val body = GZIPInputStream(patch.inputStream()).use { DataJson.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
        DriverManager.getConnection("jdbc:sqlite:$database").use { c ->
            c.autoCommit = false
            fun value(v: kotlinx.serialization.json.JsonElement): Any? = (v as? JsonPrimitive)?.let { p -> if (p.isString) p.content else p.longOrNull }
            body.getValue("tables").jsonArray.map { it.jsonObject }.forEach { t ->
                val name = t.getValue("name").jsonPrimitive.content
                val columns = t.getValue("columns").jsonArray.map { it.jsonPrimitive.content }
                t["replace_by"]?.let { by ->
                    c.prepareStatement("DELETE FROM \"$name\" WHERE \"${by.jsonPrimitive.content}\" = ?").use { s ->
                        t.getValue("replace").jsonArray.forEach { g -> s.setObject(1, value(g)); s.executeUpdate() }
                    }
                }
                t["key"]?.let { key ->
                    val where = key.jsonArray.joinToString(" AND ") { "\"${it.jsonPrimitive.content}\" = ?" }
                    c.prepareStatement("DELETE FROM \"$name\" WHERE $where").use { s ->
                        t.getValue("delete").jsonArray.forEach { row -> row.jsonArray.forEachIndexed { i, v -> s.setObject(i + 1, value(v)) }; s.executeUpdate() }
                    }
                }
                c.prepareStatement("INSERT INTO \"$name\" (${columns.joinToString(",") { "\"$it\"" }}) VALUES (${columns.joinToString(",") { "?" }})").use { s ->
                    t.getValue("insert").jsonArray.forEach { row -> row.jsonArray.forEachIndexed { i, v -> s.setObject(i + 1, value(v)) }; s.executeUpdate() }
                }
            }
            c.commit()
        }
    }

    @Test
    fun `a patched database holds what a fresh build of the new data holds`() {
        val old = built(before)
        val new = built(after)
        val outcome = writePatch(old.resolve(DATABASE_FILE), new)
        assertIs<PatchOutcome.Written>(outcome)
        val m = manifest(new)
        assertEquals(outcome.patch, m.patch)
        assertEquals(manifest(old).contentSha256, m.patch!!.from)
        assertNotEquals(m.contentSha256, m.patch!!.from)

        val copy = Files.createTempDirectory("nmdb-apply").resolve("db.sqlite")
        old.resolve(DATABASE_FILE).copyTo(copy)
        apply(new.resolve(PATCH_FILE), copy)
        assertEquals(m.contentSha256, contentSha256(copy))
    }

    @Test
    fun `only what changed is in it, and the title search is replaced per entry`() {
        val old = built(before)
        val new = built(after)
        writePatch(old.resolve(DATABASE_FILE), new)
        val body = GZIPInputStream(new.resolve(PATCH_FILE).inputStream()).use { DataJson.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
        val tables = body.getValue("tables").jsonArray.associate { it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject }
        assertEquals(setOf("movies", "search", "texts"), tables.keys)
        assertEquals(JsonArray(listOf(JsonPrimitive(SERIES))), tables.getValue("search").getValue("replace"))
        assertEquals(1, tables.getValue("movies").getValue("delete").jsonArray.size)
    }

    @Test
    fun `the contents hash ignores how the file is laid out, and nothing is written when nothing changed`() {
        val a = built(before)
        val b = built(before)
        assertEquals(manifest(a).contentSha256, contentSha256(a.resolve(DATABASE_FILE)))
        assertIs<PatchOutcome.Skipped>(writePatch(a.resolve(DATABASE_FILE), b))
        assertNull(manifest(b).patch)
    }

    @Test
    fun `the manifest names the contents hash`() {
        val out = built(before)
        val json = DataJson.parseToJsonElement(out.resolve(MANIFEST_FILE).readText()) as JsonObject
        assertEquals(64, json.getValue("content_sha256").jsonPrimitive.content.length)
    }
}
