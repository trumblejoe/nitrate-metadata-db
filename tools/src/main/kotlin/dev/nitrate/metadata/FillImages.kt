package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

// Fills in pictures for entries already in data/, without importing them again: the poster and
// logo Wikidata names for each series and movie, and the photo it names for each person, with the
// license and author their Commons pages state (Commons.kt). Locked entries and entries that
// already have pictures (a contributor's or an import's) are left alone.

data class ImageReport(val filled: Int, val pictures: Int)

fun fillImages(root: Path, http: Http = Http()): ImageReport {
    val db = validate(root).database
    val commons = Commons(http)
    val data = root.resolve("data")
    var filled = 0
    var pictures = 0

    // Kinds of entry and how to rewrite one; people are many, so Wikidata is read 500 entries at a time.
    fun <T> pass(entries: List<T>, id: (T) -> String, wikidataId: (T) -> String?, has: (T) -> Boolean, kinds: Map<String, ImageKind>, write: (String, List<Image>) -> Unit) {
        entries.filter { it -> id(it) !in db.governance.lockedIds && !has(it) && wikidataId(it) != null }.chunked(500).forEach { chunk ->
            val wikidata = Wikidata(http, emptyList())
            val entities = wikidata.entities(chunk.mapNotNull(wikidataId))
            chunk.forEach { entry ->
                val e = entities[wikidataId(entry)] ?: return@forEach
                val images = imagesOf(e, commons, kinds)
                if (images.isEmpty()) return@forEach
                write(id(entry), images)
                filled++
                pictures += images.size
            }
        }
    }

    fun sources(old: List<EntrySource>, images: List<Image>): List<EntrySource> {
        val today = java.time.LocalDate.now().toString()
        return (old + images.map { EntrySource(COMMONS, "File:${it.file}", today) })
            .distinctBy { it.source to it.id }.sortedWith(compareBy({ it.source }, { it.id }))
    }

    pass(db.series.values.sortedBy { it.id }, { it.id }, { it.externalIds[WIKIDATA] }, { it.images.isNotEmpty() }, TITLE_IMAGES) { id, images ->
        val path = data.resolve(pathFor(id))
        val s = DataJson.decodeFromString(Series.serializer(), path.readText())
        path.writeText(canonical(Series.serializer(), s.copy(images = images, sources = sources(s.sources, images), provenance = s.provenance + ("images" to Provenance(COMMONS)))))
    }
    pass(db.movies.values.sortedBy { it.id }, { it.id }, { it.externalIds[WIKIDATA] }, { it.images.isNotEmpty() }, TITLE_IMAGES) { id, images ->
        val path = data.resolve(pathFor(id))
        val m = DataJson.decodeFromString(Movie.serializer(), path.readText())
        path.writeText(canonical(Movie.serializer(), m.copy(images = images, sources = sources(m.sources, images), provenance = m.provenance + ("images" to Provenance(COMMONS)))))
    }
    pass(db.people.values.sortedBy { it.id }, { it.id }, { it.externalIds[WIKIDATA] }, { it.images.isNotEmpty() }, PERSON_IMAGES) { id, images ->
        val path = data.resolve(pathFor(id))
        val p = DataJson.decodeFromString(Person.serializer(), path.readText())
        path.writeText(canonical(Person.serializer(), p.copy(images = images, sources = sources(p.sources, images), provenance = p.provenance + ("images" to Provenance(COMMONS)))))
    }
    return ImageReport(filled, pictures)
}
