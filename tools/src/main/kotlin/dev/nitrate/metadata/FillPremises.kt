package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

// Fills in premises from Wikipedia for entries already in data/, without importing them again:
// for each series and movie that has no premise in an edition's language, the premise section of
// the article its record in that edition names (Wikimedia.kt, premiseSection). Locked entries and
// premises that are already there (a contributor's, Wikipedia's or an AI's) are left alone.

/**
 * The title's own article in a Wikipedia edition. A series records its episode list there too
 * ("List of … episodes", for episode titles), which has no premise of the show.
 */
internal fun mainArticle(sources: List<EntrySource>, edition: String): String? =
    sources.filter { it.source == "wikipedia:$edition" }.map { it.id }.firstOrNull { !it.startsWith("List of ") }

data class FillReport(val filled: Int, val checked: Int)

fun fillPremises(root: Path, editions: Collection<String>, http: Http = Http()): FillReport {
    val db = validate(root).database
    val wikipedia = Wikipedia(http)
    val data = root.resolve("data")
    var filled = 0
    var checked = 0

    fun found(id: String, isSeries: Boolean, premise: Map<String, String>, sources: List<EntrySource>): Map<String, String> = buildMap {
        WIKIPEDIA_EDITIONS.filterKeys { it in editions && it in PREMISE_HEADINGS }.forEach { (edition, tag) ->
            if (tag in premise || tag in this) return@forEach
            val title = mainArticle(sources, edition) ?: return@forEach
            checked++
            wikipedia.premise(edition, title, isSeries)?.let { put(tag, it) }
        }
        if (isNotEmpty()) println("$id: ${keys.joinToString()}")
    }

    fun provenance(added: Map<String, String>) =
        added.keys.associate { tag -> "premise.$tag" to Provenance("wikipedia:" + WIKIPEDIA_EDITIONS.entries.first { it.value == tag }.key) }

    db.series.values.sortedBy { it.id }.filter { it.id !in db.governance.lockedIds }.forEach { s ->
        val added = found(s.id, true, s.premise, s.sources)
        if (added.isEmpty()) return@forEach
        val path = data.resolve(pathFor(s.id))
        val updated = DataJson.decodeFromString(Series.serializer(), path.readText())
            .let { it.copy(premise = it.premise + added, provenance = it.provenance + provenance(added)) }
        path.writeText(canonical(Series.serializer(), updated))
        filled++
    }
    db.movies.values.sortedBy { it.id }.filter { it.id !in db.governance.lockedIds }.forEach { m ->
        val added = found(m.id, false, m.premise, m.sources)
        if (added.isEmpty()) return@forEach
        val path = data.resolve(pathFor(m.id))
        val updated = DataJson.decodeFromString(Movie.serializer(), path.readText())
            .let { it.copy(premise = it.premise + added, provenance = it.provenance + provenance(added)) }
        path.writeText(canonical(Movie.serializer(), updated))
        filled++
    }
    return FillReport(filled, checked)
}
