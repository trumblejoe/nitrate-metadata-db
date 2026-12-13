package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

// Content ratings from Wikidata, which records each country's rating board's decision as an item
// (MPA's "PG-13", the FSK's "FSK 16"). Each item is stored as the words Jellyfin's own rating table
// for that country recognises (Emby.Server.Implementations/Localization/Ratings/<country>.json),
// so parental controls work; the plugin writes a country other than the US as "DE-16". Ratings
// with no current equivalent (the US's "GP" and "X", Britain's "A" and "AA", France's "warning")
// are left out.

/** Wikidata's rating property for each country, and its values as Jellyfin's words. */
internal val RATINGS: Map<String, Pair<String, Map<String, String>>> = mapOf(
    "US" to ("P1657" to mapOf("Q18665330" to "G", "Q18665334" to "PG", "Q18665339" to "PG-13", "Q18665344" to "R", "Q206904" to "R", "Q18665349" to "NC-17")),
    "GB" to ("P2629" to mapOf(
        "Q23301853" to "U", "Q23301854" to "PG", "Q23301855" to "12A", "Q23301856" to "12", "Q4550895" to "15", "Q4557532" to "18", "Q7274429" to "R18",
    )),
    "DE" to ("P1981" to mapOf("Q20644794" to "0", "Q20644795" to "6", "Q20644796" to "12", "Q20644797" to "16", "Q20644798" to "18")),
    "FR" to ("P2758" to mapOf(
        "Q23817729" to "U", "Q23817740" to "12", "Q23817741" to "16", "Q23817742" to "18", "Q23926014" to "X", "Q23925995" to "X",
    )),
    "ES" to ("P3306" to mapOf(
        "Q27253939" to "A", "Q27253957" to "A", "Q27253940" to "7", "Q27253945" to "12", "Q27253947" to "16", "Q27253952" to "18", "Q27253956" to "X",
    )),
    "NL" to ("P2684" to mapOf(
        "Q23649980" to "AL", "Q23649981" to "6", "Q23649982" to "9", "Q23649983" to "12", "Q83154238" to "14", "Q23649984" to "16", "Q83154241" to "18",
    )),
    "JP" to ("P2756" to mapOf("Q23790275" to "G", "Q23790279" to "PG12", "Q23790282" to "R15+", "Q23790322" to "18+")),
    "BR" to ("P3216" to mapOf(
        "Q26678731" to "L", "Q26678732" to "10", "Q26678733" to "12", "Q26678734" to "14", "Q26678735" to "16", "Q26678736" to "18",
    )),
    "KR" to ("P3818" to mapOf("Q28951019" to "ALL", "Q28951020" to "12", "Q28951021" to "15", "Q28951022" to "19", "Q28951023" to "Restricted Screening")),
    "MX" to ("P3834" to mapOf("Q28980093" to "AA", "Q28980099" to "A", "Q28980109" to "B", "Q28980118" to "B-15", "Q28980122" to "C", "Q28980127" to "D")),
    "DK" to ("P5970" to mapOf(
        "Q56887384" to "A", "Q56887459" to "7", "Q56887490" to "11", "Q80654859" to "12", "Q56887761" to "15", "Q80655145" to "16", "Q80656032" to "16",
    )),
    "IN" to ("P6452" to mapOf("Q56898391" to "U", "Q56902726" to "UA", "Q135186961" to "U/A 13+", "Q135186965" to "U/A 16+", "Q56902855" to "A")),
    "NZ" to ("P7327" to mapOf(
        "Q57737154" to "G", "Q57737319" to "PG", "Q66812880" to "M", "Q66812892" to "R13", "Q66812884" to "RP13", "Q66812927" to "R16",
        "Q66812920" to "RP16", "Q66813043" to "R18", "Q66813072" to "Objectionable", "Q98282213" to "Exempt",
    )),
    "IE" to ("P7573" to mapOf(
        "Q74434523" to "G", "Q74434548" to "G", "Q74434526" to "PG", "Q74434556" to "PG", "Q74434531" to "12A", "Q74434561" to "12",
        "Q74434535" to "15A", "Q74434564" to "15", "Q74434540" to "16", "Q74434545" to "18", "Q74434569" to "18",
    )),
    "HU" to ("P2363" to mapOf(
        "Q21571486" to "KN", "Q21571487" to "6", "Q21571488" to "12", "Q21571489" to "16", "Q21571490" to "18", "Q21571491" to "X",
    )),
    "RO" to ("P3402" to mapOf(
        "Q27915574" to "AG", "Q27915575" to "AP-12", "Q27915576" to "N-15", "Q27915577" to "IM-18", "Q27915578" to "IM-18-XXX", "Q27915579" to "IC",
    )),
)

/** The ratings Wikidata records on [e], by country, as Jellyfin's words; the first of its best statements when it has several. */
internal fun ratingsOf(e: WdEntity): SortedMap<String> =
    RATINGS.mapNotNull { (country, rule) ->
        val (property, values) = rule
        e.items(property).firstNotNullOfOrNull { values[it] }?.let { country to it }
    }.toMap().toSortedMap()

data class RatingReport(val filled: Int, val ratings: Int)

/**
 * Adds Wikidata's ratings to series and movies already in data/ that have none, without importing
 * them again; locked entries and entries with ratings (a contributor's or an import's) are left alone.
 */
fun fillRatings(root: Path, http: Http = Http()): RatingReport {
    val db = validate(root).database
    val data = root.resolve("data")
    var filled = 0
    var ratings = 0

    fun <T> pass(entries: List<T>, id: (T) -> String, wikidataId: (T) -> String?, has: (T) -> Boolean, write: (String, SortedMap<String>) -> Unit) {
        entries.filter { id(it) !in db.governance.lockedIds && !has(it) && wikidataId(it) != null }.chunked(500).forEach { chunk ->
            val entities = Wikidata(http, emptyList()).entities(chunk.mapNotNull(wikidataId))
            chunk.forEach { entry ->
                val found = entities[wikidataId(entry)]?.let(::ratingsOf).orEmpty()
                if (found.isEmpty()) return@forEach
                write(id(entry), found)
                filled++
                ratings += found.size
            }
        }
    }

    fun provenance(old: SortedMap<Provenance>, found: Map<String, String>): SortedMap<Provenance> =
        old + found.keys.map { "content_ratings.$it" to Provenance(WIKIDATA) }

    pass(db.series.values.sortedBy { it.id }, { it.id }, { it.externalIds[WIKIDATA] }, { it.contentRatings.isNotEmpty() }) { id, found ->
        val path = data.resolve(pathFor(id))
        val s = DataJson.decodeFromString(Series.serializer(), path.readText())
        path.writeText(canonical(Series.serializer(), s.copy(contentRatings = found, provenance = provenance(s.provenance, found))))
    }
    pass(db.movies.values.sortedBy { it.id }, { it.id }, { it.externalIds[WIKIDATA] }, { it.contentRatings.isNotEmpty() }) { id, found ->
        val path = data.resolve(pathFor(id))
        val m = DataJson.decodeFromString(Movie.serializer(), path.readText())
        path.writeText(canonical(Movie.serializer(), m.copy(contentRatings = found, provenance = provenance(m.provenance, found))))
    }
    return RatingReport(filled, ratings)
}
