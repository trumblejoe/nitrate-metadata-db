package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Update files: what changed between two releases of the database, so a server that has the
// previous one downloads only that (docs/database.md, "Update files"). A patched database holds the
// same rows as a fresh build but not the same bytes, so both sides compare a hash of the contents
// ([contentSha256]) instead of the file's.

const val PATCH_FILE = "nitrate-metadata.patch.json.gz"

/** An update file is published only while it's no bigger than this share of the whole download. */
private const val MAX_PATCH_SHARE = 0.5

/** The update file in a release: from the database whose contents hash to [from], to this release's. */
@Serializable
data class ManifestPatch(val file: String, val size: Long, val sha256: String, val from: String)

private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

/** A table to hash and patch: its columns in order, and its primary key ([key] empty for a virtual table). */
internal class TableShape(val name: String, val columns: List<String>, val key: List<String>, val virtual: Boolean)

/**
 * The tables whose rows make up the contents, by name: ordinary tables and virtual ones (the title
 * search), without the virtual tables' own storage (`search_data`…), which follows from their rows.
 */
internal fun tableShapes(c: Connection, schema: String = "main"): List<TableShape> {
    val all = c.createStatement().use { s ->
        s.executeQuery("SELECT name, sql FROM $schema.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name").use { rs ->
            buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2).orEmpty()) }
        }
    }
    val virtual = all.filter { it.second.trimStart().startsWith("CREATE VIRTUAL TABLE", ignoreCase = true) }.map { it.first }.toSet()
    return all.map { it.first }.filter { name -> virtual.none { v -> name.startsWith(v + "_") } }.map { name ->
        val info = c.createStatement().use { s ->
            s.executeQuery("PRAGMA $schema.table_info(${quoted(name)})").use { rs ->
                buildList { while (rs.next()) add(Triple(rs.getString("name"), rs.getInt("pk"), rs.getInt("cid"))) }
            }
        }.sortedBy { it.third }
        TableShape(name, info.map { it.first }, info.filter { it.second > 0 }.sortedBy { it.second }.map { it.first }, name in virtual)
    }
}

/**
 * A hash of the database's contents: every table's rows, by table name and in the order of all
 * their columns, each value written with its kind. The plugin works it out the same way
 * (`DatabaseContent.Sha256`); only whole numbers, text and nulls are stored, so nothing depends on
 * how a platform writes decimals.
 */
fun contentSha256(c: Connection): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun put(text: String) = digest.update(text.toByteArray(Charsets.UTF_8))
    tableShapes(c).forEach { t ->
        put("T${t.name}\n")
        val order = (1..t.columns.size).joinToString(",")
        c.createStatement().use { s ->
            s.executeQuery("SELECT * FROM ${quoted(t.name)} ORDER BY $order").use { rs ->
                while (rs.next()) {
                    for (i in 1..t.columns.size) {
                        when (val v = rs.getObject(i)) {
                            null -> put("N")
                            is Int, is Long -> put("I$v;")
                            is String -> {
                                val bytes = v.toByteArray(Charsets.UTF_8)
                                put("S${bytes.size}:")
                                digest.update(bytes)
                            }
                            else -> error("${t.name}: a ${v::class.simpleName} value; only whole numbers, text and nulls can be hashed")
                        }
                    }
                    put("\n")
                }
            }
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun contentSha256(database: Path): String =
    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { contentSha256(it) }

/** Why there's no update file, or null if one was written. */
sealed interface PatchOutcome {
    data class Written(val patch: ManifestPatch) : PatchOutcome
    data class Skipped(val reason: String) : PatchOutcome
}

/**
 * Writes [PATCH_FILE] into [out], next to the database [build] made there, taking a server from
 * [previous] (the last release's database) to it, and names it in the manifest. Skipped when the
 * schemas differ or the file would be too big to be worth it.
 */
fun writePatch(previous: Path, out: Path, tier: Tier = Tier.CORE): PatchOutcome {
    val database = out.resolve(tier.databaseFile)
    val manifestPath = out.resolve(tier.manifestFile)
    val manifest = DataJson.decodeFromString(Manifest.serializer(), manifestPath.readText())
    val patchPath = out.resolve(tier.patchFile)
    patchPath.deleteIfExists()
    val from = contentSha256(previous)
    if (from == manifest.contentSha256) return PatchOutcome.Skipped("the previous database holds the same rows")

    val body = DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { c ->
        c.createStatement().use { it.execute("ATTACH DATABASE '${previous.toAbsolutePath().toString().replace("'", "''")}' AS old") }
        fun schema(name: String) = c.createStatement().use { s ->
            s.executeQuery("SELECT type, name, sql FROM $name.sqlite_master ORDER BY type, name").use { rs ->
                buildList { while (rs.next()) add(listOf(rs.getString(1), rs.getString(2), rs.getString(3))) }
            }
        }
        if (schema("main") != schema("old")) return PatchOutcome.Skipped("the schema changed")

        fun rows(sql: String, columns: Int): List<JsonArray> = c.createStatement().use { s ->
            s.executeQuery(sql).use { rs ->
                buildList {
                    while (rs.next()) add(JsonArray((1..columns).map { i ->
                        when (val v = rs.getObject(i)) {
                            null -> JsonNull
                            is Int -> JsonPrimitive(v.toLong())
                            is Long -> JsonPrimitive(v)
                            else -> JsonPrimitive(v.toString())
                        }
                    }))
                }
            }
        }

        val tables = tableShapes(c).mapNotNull { t ->
            val q = quoted(t.name)
            val all = (1..t.columns.size).joinToString(",")
            val columns = JsonArray(t.columns.map(::JsonPrimitive))
            if (t.virtual) {
                // No key: every row of each changed group (an entry's titles) is replaced.
                val by = t.columns.first()
                val groups = (rows("SELECT ${quoted(by)} FROM (SELECT * FROM old.$q EXCEPT SELECT * FROM main.$q)", 1) +
                    rows("SELECT ${quoted(by)} FROM (SELECT * FROM main.$q EXCEPT SELECT * FROM old.$q)", 1))
                    .map { it.first() }.distinct().sortedBy { it.toString() }
                if (groups.isEmpty()) return@mapNotNull null
                c.createStatement().use { it.execute("CREATE TEMP TABLE patch_groups (value)") }
                c.prepareStatement("INSERT INTO patch_groups VALUES (?)").use { s ->
                    groups.forEach { g -> s.setObject(1, (g as JsonPrimitive).content); s.executeUpdate() }
                }
                val inserts = rows("SELECT * FROM main.$q WHERE ${quoted(by)} IN (SELECT value FROM temp.patch_groups) ORDER BY $all", t.columns.size)
                c.createStatement().use { it.execute("DROP TABLE temp.patch_groups") }
                JsonObject(mapOf("name" to JsonPrimitive(t.name), "columns" to columns, "replace_by" to JsonPrimitive(by),
                    "replace" to JsonArray(groups), "insert" to JsonArray(inserts)))
            } else {
                if (t.key.isEmpty()) return PatchOutcome.Skipped("${t.name} has no primary key")
                val key = t.key.joinToString(",") { quoted(it) }
                val deletes = rows("SELECT $key FROM (SELECT * FROM old.$q EXCEPT SELECT * FROM main.$q) ORDER BY $key", t.key.size)
                val inserts = rows("SELECT * FROM main.$q EXCEPT SELECT * FROM old.$q ORDER BY $all", t.columns.size)
                if (deletes.isEmpty() && inserts.isEmpty()) return@mapNotNull null
                JsonObject(mapOf("name" to JsonPrimitive(t.name), "columns" to columns, "key" to JsonArray(t.key.map(::JsonPrimitive)),
                    "delete" to JsonArray(deletes), "insert" to JsonArray(inserts)))
            }
        }
        JsonObject(mapOf(
            "schema_version" to JsonPrimitive(manifest.schemaVersion),
            "from" to JsonPrimitive(from),
            "to" to JsonPrimitive(manifest.contentSha256),
            "tables" to JsonArray(tables),
        ))
    }

    // No file name or time in the gzip header, so the same change gives the same file.
    patchPath.outputStream().use { file -> GZIPOutputStream(file).use { gz -> gz.write(DataJson.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8)) } }
    if (patchPath.fileSize() > manifest.size * MAX_PATCH_SHARE) {
        patchPath.deleteIfExists()
        return PatchOutcome.Skipped("it would be more than half the size of the whole database")
    }
    val patch = ManifestPatch(tier.patchFile, patchPath.fileSize(), sha256(patchPath), from)
    Files.writeString(manifestPath, canonical(Manifest.serializer(), manifest.copy(patch = patch)))
    return PatchOutcome.Written(patch)
}
