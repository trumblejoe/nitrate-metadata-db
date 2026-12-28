package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What [removeSource] changed. */
class RemovalReport(val changedFiles: List<String>, val deletedFiles: List<String>, val removedValues: Int)

/**
 * Takes everything that came from [source] out of `data/` and `full/` under [root]: every value whose provenance
 * names it, its records in `sources`, and tags based on it. `wikipedia` covers every edition;
 * `wikipedia:en` only one. Values contributors added stay. An entry left without its title (or a
 * person without a name) is deleted, with credits pointing to a deleted person; an episode left
 * with nothing but its id is taken out of the series and its orderings.
 */
fun removeSource(root: Path, source: String): RemovalReport {
    val changed = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    val deletedPeople = hashSetOf<String>()
    var removed = 0

    val files = entryFolders(root).flatMap { data -> Kind.entries.filter { it != Kind.EPISODE }.map { data to it } }.flatMap { (data, kind) ->
        val folder = data.resolve(kind.folder!!)
        if (folder.exists()) folder.walk().filter { it.isRegularFile() && it.toString().endsWith(".json") }.sorted().map { kind to it }.toList() else emptyList()
    }

    val deletedTitles = hashSetOf<String>()

    fun relative(path: Path) = root.relativize(path).toString().replace('\\', '/')

    // People first, so credits to deleted people can be dropped from everything else.
    for ((kind, path) in files.filter { it.first != Kind.COLLECTION }.sortedBy { if (it.first == Kind.PERSON) 0 else 1 }) {
        val entry = DataJson.parseToJsonElement(path.readText()).jsonObject.toMutableMap()
        var count = strip(entry, source)
        if (kind == Kind.SERIES) count += stripEpisodes(entry, source)
        count += dropCredits(entry, deletedPeople)
        val required = if (kind == Kind.PERSON) "name" else "title"
        if ((entry[required] as? JsonObject).isNullOrEmpty()) {
            path.deleteExisting()
            deleted += relative(path)
            (if (kind == Kind.PERSON) deletedPeople else deletedTitles) += (entry["id"] as JsonPrimitive).content
            removed += count
            continue
        }
        if (count > 0) {
            path.writeText(reformat(serializerFor(kind), DataJson.encodeToString(JsonObject.serializer(), JsonObject(entry))))
            changed += relative(path)
            removed += count
        }
    }

    // Collections last, and again while any goes: one left without a name or anything in it is deleted,
    // and taken out of those that contain it.
    var left = files.filter { it.first == Kind.COLLECTION }.map { it.second }
    do {
        val before = left.size
        left = left.filter { path ->
            val entry = DataJson.parseToJsonElement(path.readText()).jsonObject.toMutableMap()
            var count = strip(entry, source)
            fun drop(map: MutableMap<String, JsonElement>, list: String, keep: (JsonElement) -> Boolean) = map.filterList(list) { i -> keep(i).also { if (!it) count++ } }
            drop(entry, "contains") { i ->
                i.jsonObject["source"]?.jsonPrimitive?.contentOrNull?.let { sourceMatches(it, source) } != true &&
                    i.jsonObject["id"]?.jsonPrimitive?.contentOrNull !in deletedTitles
            }
            removed += count
            if ((entry["name"] as? JsonObject).isNullOrEmpty() || (entry["contains"] as? JsonArray).isNullOrEmpty()) {
                path.deleteExisting()
                deleted += relative(path)
                deletedTitles += (entry["id"] as JsonPrimitive).content
                return@filter false
            }
            if (count > 0) {
                path.writeText(reformat(serializerFor(Kind.COLLECTION), DataJson.encodeToString(JsonObject.serializer(), JsonObject(entry))))
                changed += relative(path)
            }
            true
        }
    } while (left.size < before)
    return RemovalReport(changed.distinct() - deleted.toSet(), deleted, removed)
}

private fun serializerFor(kind: Kind) = when (kind) {
    Kind.SERIES -> Series.serializer()
    Kind.MOVIE -> Movie.serializer()
    Kind.PERSON -> Person.serializer()
    Kind.COLLECTION -> TitleCollection.serializer()
    Kind.EPISODE -> error("episodes live in their series")
}

/** Removes [source]'s values, records and tags from one entry or episode; returns how many values went. */
private fun strip(entry: MutableMap<String, JsonElement>, source: String): Int {
    var count = 0
    val provenance = (entry["provenance"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    provenance.entries.removeAll { (key, p) ->
        val from = p.jsonObject["source"]?.jsonPrimitive?.contentOrNull ?: return@removeAll false
        if (!sourceMatches(from, source)) return@removeAll false
        val field = key.substringBefore('.')
        val sub = key.substringAfter('.', "")
        if (sub.isEmpty()) {
            if (entry.remove(field) != null) count++
        } else {
            val map = (entry[field] as? JsonObject)?.toMutableMap()
            if (map?.remove(sub) != null) {
                count++
                if (map.isEmpty()) entry.remove(field) else entry[field] = JsonObject(map)
            }
        }
        true
    }
    entry.setOrRemove("provenance", if (provenance.isEmpty()) null else JsonObject(provenance))
    entry.filterList("sources") { r -> !sourceMatches(r.jsonObject.getValue("source").jsonPrimitive.content, source) }
    entry.filterList("tags") { t ->
        val from = t.jsonObject["source"]?.jsonPrimitive?.contentOrNull
        (from == null || !sourceMatches(from, source)).also { if (!it) count++ }
    }
    return count
}

/** Strips each episode; episodes left with only their id leave the series and its orderings. */
private fun stripEpisodes(series: MutableMap<String, JsonElement>, source: String): Int {
    val episodes = (series["episodes"] as? JsonArray) ?: return 0
    var count = 0
    val gone = hashSetOf<String>()
    val kept = episodes.mapNotNull { e ->
        val episode = e.jsonObject.toMutableMap()
        count += strip(episode, source)
        if (episode.keys == setOf("id")) {
            gone += episode.getValue("id").jsonPrimitive.content
            null
        } else {
            JsonObject(episode)
        }
    }
    series.setOrRemove("episodes", if (kept.isEmpty()) null else JsonArray(kept))
    if (gone.isEmpty()) return count

    val orderings = (series["orderings"] as? JsonObject)?.mapValues { (_, o) ->
        val ordering = o.jsonObject.toMutableMap()
        val seasons = (ordering["seasons"] as? JsonArray).orEmpty().mapNotNull { s ->
            val season = s.jsonObject.toMutableMap()
            val ids = season.getValue("episodes").jsonArray().filter { it.jsonPrimitive.content !in gone }
            if (ids.isEmpty()) null else JsonObject(season + ("episodes" to JsonArray(ids)))
        }
        ordering["seasons"] = JsonArray(seasons)
        ordering.filterMap("specials") { id -> id !in gone }
        JsonObject(ordering)
    }?.filterValues { (it.jsonObject["seasons"] as JsonArray).isNotEmpty() }
    series.setOrRemove("orderings", if (orderings.isNullOrEmpty()) null else JsonObject(orderings))
    return count
}

/** Drops credits to [people] from an entry and its episodes. */
private fun dropCredits(entry: MutableMap<String, JsonElement>, people: Set<String>): Int {
    if (people.isEmpty()) return 0
    var count = 0
    fun drop(map: MutableMap<String, JsonElement>) = map.filterList("credits") { c ->
        (c.jsonObject.getValue("person").jsonPrimitive.content !in people).also { if (!it) count++ }
    }
    drop(entry)
    (entry["episodes"] as? JsonArray)?.let { episodes ->
        entry["episodes"] = JsonArray(episodes.map { e -> JsonObject(e.jsonObject.toMutableMap().also { drop(it) }) })
    }
    return count
}

private fun JsonElement.jsonArray() = this as JsonArray

private fun MutableMap<String, JsonElement>.setOrRemove(key: String, value: JsonElement?) {
    if (value == null) remove(key) else this[key] = value
}

private fun MutableMap<String, JsonElement>.filterList(key: String, keep: (JsonElement) -> Boolean) {
    val list = this[key] as? JsonArray ?: return
    val kept = list.filter(keep)
    setOrRemove(key, if (kept.isEmpty()) null else JsonArray(kept))
}

private fun MutableMap<String, JsonElement>.filterMap(key: String, keep: (String) -> Boolean) {
    val map = this[key] as? JsonObject ?: return
    val kept = map.filterKeys(keep)
    setOrRemove(key, if (kept.isEmpty()) null else JsonObject(kept))
}
