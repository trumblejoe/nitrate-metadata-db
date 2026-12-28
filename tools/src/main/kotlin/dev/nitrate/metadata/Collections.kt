package dev.nitrate.metadata

import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Collections from Wikidata: the series (P179) and media franchises (P8345) that films and series
// say they're part of. Each is asked for everything in it, so it also names the titles the database
// doesn't have. Kept by the same rules as every import: what contributors added or changed stays,
// and what they took out (`excluded`) isn't put back.

/** Wikidata classes of franchises: everything of one story or world, whatever its form. */
private val FRANCHISE_CLASSES = setOf("Q196600", "Q130371093", "Q100707163", "Q141546978", "Q3275581", "Q18591554")

/** Film series, trilogies and the like. */
private val SERIES_CLASSES_OF_FILMS = setOf(
    "Q24856", "Q13593818", "Q67655225", "Q56884562", "Q29982285", "Q1443637", "Q2617970", "Q2656974", "Q10608125", "Q149010",
    "Q2621812", "Q7725310", "Q110940888", "Q113791292", "Q138511811", "Q133250", "Q138337574", "Q18956797",
)

/** What a franchise is when Wikidata calls it nothing better: a fictional universe, a brand, the books or games it began as. */
private val ORIGIN_CLASSES = setOf("Q559618", "Q431289", "Q57663626", "Q21198342", "Q1667921", "Q7058673", "Q867335", "Q21192427")

private const val LIST_ARTICLE = "Q13406463"

/** The fewest Wikipedia editions a title the database doesn't have is on to be named in a collection. */
private const val MIN_EDITIONS = 2

/** Which kind of collection an item of these [classes] is; null when it isn't one. [isTitle]: it's a film or series here. */
internal fun collectionKind(classes: Collection<String>, isTitle: Boolean): CollectionKind? = when {
    LIST_ARTICLE in classes -> CollectionKind.LIST
    classes.any { it in FRANCHISE_CLASSES } -> CollectionKind.FRANCHISE
    classes.any { it in SERIES_CLASSES_OF_FILMS } -> CollectionKind.SERIES
    // A series its films name as their franchise (The X-Files): it and them.
    isTitle || classes.any { it in ORIGIN_CLASSES } -> CollectionKind.FRANCHISE
    else -> null
}

/** Whether a collection of kind [inner] can be inside one of kind [outer]. */
private fun nests(inner: CollectionKind, outer: CollectionKind) =
    inner != CollectionKind.LIST && outer != CollectionKind.LIST && !(inner == CollectionKind.FRANCHISE && outer == CollectionKind.SERIES)

/**
 * Which collections are directly inside which (outer to inner), from what Wikidata says ([partOf])
 * and from the titles: a series all of whose titles ([titles], at least two) are in a franchise, or
 * in a longer series, is part of it (the original trilogy, of the Star Wars films). No circles, and no step skipped: one inside another inside a third isn't also
 * directly in the third.
 */
internal fun nesting(kinds: Map<String, CollectionKind>, partOf: Map<String, Set<String>>, titles: Map<String, Set<String>>): Map<String, Set<String>> {
    val inside = kinds.keys.associateWith { sortedSetOf<String>() }
    fun reaches(from: String, to: String, without: Pair<String, String>? = null): Boolean {
        val seen = hashSetOf(from)
        val left = ArrayDeque(listOf(from))
        while (left.isNotEmpty()) {
            val at = left.removeFirst()
            for (next in inside[at].orEmpty()) {
                if (without != null && at == without.first && next == without.second) continue
                if (next == to) return true
                if (seen.add(next)) left += next
            }
        }
        return false
    }
    fun add(outer: String, inner: String) {
        if (outer == inner || !nests(kinds.getValue(inner), kinds.getValue(outer)) || reaches(inner, outer)) return
        inside.getValue(outer) += inner
    }
    kinds.keys.sorted().forEach { inner -> partOf[inner].orEmpty().filter { it in kinds }.sorted().forEach { add(it, inner) } }
    kinds.keys.filter { kinds[it] == CollectionKind.SERIES }.sorted().forEach { inner ->
        val own = titles[inner].orEmpty()
        if (own.size >= 2) kinds.keys.sorted().filter { outer ->
            val all = titles[outer].orEmpty()
            all.containsAll(own) && (kinds[outer] == CollectionKind.FRANCHISE || all.size > own.size)
        }.forEach { add(it, inner) }
    }
    inside.forEach { (outer, inner) -> inner.removeAll(inner.filter { reaches(outer, it, without = outer to it) }.toSet()) }
    return inside
}

/** A title Wikidata says is in a collection. */
internal data class WikidataTitle(
    val item: String,
    val type: TitleType,
    val title: String?,
    val released: String?,
    val tmdb: String,
    /** How many Wikipedias (and sister sites) have it. */
    val editions: Int,
    /** An episode or season: not listed when it isn't here. */
    val part: Boolean = false,
)

/** A film or series of the database, as collections need it. */
internal class KnownTitle(val id: String, val type: TitleType, val externalIds: Map<String, String>, val released: String?)

class CollectionReport(val written: List<String>, val deleted: List<String>, val notes: List<String>)

/** Makes and updates `data/collections/` under [root]. */
internal class CollectionImporter(
    private val root: Path,
    private val wikidata: Wikidata,
    private val wikipedia: Wikipedia,
    editions: Collection<String>,
    private val existing: Map<String, TitleCollection>,
    private val locked: Set<String>,
    titles: Collection<KnownTitle>,
) {
    private val editions = editions.toMutableSet()
    private val today = LocalDate.now(ZoneOffset.UTC).toString()
    private val byId = titles.associateBy { it.id }
    private val byOutsideId = titles.flatMap { t -> t.externalIds.map { Triple(t.type, it.key, it.value) to t } }.toMap()
    private val byItem = titles.mapNotNull { t -> t.externalIds[WIKIDATA]?.let { it to t } }.toMap()
    private val collectionByItem = existing.values.mapNotNull { c -> c.externalIds[WIKIDATA]?.let { it to c } }.toMap()
    private val tmdbOwners = existing.values.mapNotNull { c -> c.externalIds["tmdb"]?.let { it to c.id } }.toMap().toMutableMap()

    /** Every title some order names: by id, or by Wikidata item. */
    private val inOrders = existing.values.flatMap { c -> c.orders.values.flatMap { it.items } }.toSet()

    private val written = mutableListOf<String>()
    private val deleted = mutableListOf<String>()
    private val notes = mutableListOf<String>()
    private val merger = ImportMerger({ notes += it }) { source ->
        source == WIKIDATA || (source.startsWith("wikipedia:") && source.substringAfter(':') in editions)
    }

    /** What everything here, or only [items], says it's part of, by asking Wikidata. */
    fun collectionsOf(items: Collection<String> = byItem.keys): Set<String> = items.sorted().chunked(200).flatMap { batch ->
        wikidata.query("SELECT DISTINCT ?item WHERE { VALUES ?title { ${batch.joinToString(" ") { "wd:$it" }} } ?title wdt:P179|wdt:P8345 ?item }")
    }.toSet()

    /** Makes or updates the collections of the Wikidata items [wanted], and those they're part of. */
    fun update(wanted: Collection<String>): CollectionReport {
        val facts = facts(wanted.toSet())
        val kinds = facts.mapNotNull { (item, e) ->
            val old = collectionByItem[item]
            // A kind a contributor gave decides what can be inside what, too.
            val kind = old?.kind?.takeIf { "kind" !in old.provenance } ?: collectionKind(e.items("P31"), item in byItem)
            kind?.let { item to it }
        }.toMap()
        (facts.keys - kinds.keys).forEach { notes += "$it (${facts.getValue(it).label()}): not a series or franchise on Wikidata, left out" }
        val members = members(kinds.keys)
        val direct = kinds.keys.associateWith { item ->
            val self = byItem[item]?.let { listOf(titleItem(it)) }.orEmpty()
            (self + members[item].orEmpty().mapNotNull(::item)).distinctBy { it.key() }.associateBy { it.key() }
        }
        val inside = nesting(kinds, facts.mapValues { (_, e) -> (e.items("P179") + e.items("P8345") + e.items("P361")).toSet() }, direct.mapValues { it.value.keys })

        // An edition that can't be read costs its overviews only: those here stay, and the next import tries again.
        editions.toList().forEach { edition ->
            try {
                wikipedia.prefetch(edition, kinds.keys.mapNotNull { facts.getValue(it).sitelinks["${edition}wiki"] })
            } catch (e: IllegalStateException) {
                editions -= edition
                notes += "overviews from the $edition Wikipedia not read: ${e.message?.take(80)}"
            } catch (e: java.io.IOException) {
                editions -= edition
                notes += "overviews from the $edition Wikipedia not read: ${e.message?.take(80)}"
            }
        }

        // From the inside out, so what's in each is known, and that it's worth having, before what contains it.
        val ids = hashMapOf<String, String>()
        val allTitles = hashMapOf<String, Set<String>>()
        val done = hashSetOf<String>()
        fun visit(item: String) {
            if (!done.add(item)) return
            val inner = inside.getValue(item)
            inner.forEach(::visit)
            val old = collectionByItem[item]
            // One inside it that this run didn't look at stays inside it.
            val unseen = old?.contains.orEmpty().filter { i ->
                i.source == WIKIDATA && i.id != null && existing[i.id]?.externalIds?.get(WIKIDATA).let { it != null && it !in kinds }
            }
            val within = inner.flatMapTo(hashSetOf()) { allTitles[it].orEmpty() }
            unseen.forEach { within += titlesOf(it.id!!) }
            val titles = direct.getValue(item).filterKeys { it !in within }.values
            allTitles[item] = within + titles.map { it.key() }
            val fresh = unseen + inner.mapNotNull { ids[it] }.map { CollectionItem(id = it, source = WIKIDATA) } + titles
            // A title someone put in an order stays, even if Wikidata has changed its mind.
            val ordered = old?.contains.orEmpty().filter { it.source == WIKIDATA && it.key() in inOrders && it.key() !in allTitles.getValue(item) }
            save(item, facts.getValue(item), kinds, old, fresh + ordered)?.let { ids[item] = it }
        }
        kinds.keys.sorted().forEach(::visit)
        return CollectionReport(written, deleted, notes)
    }

    /** [wanted] and everything they're series or franchises within, however far up. */
    private fun facts(wanted: Set<String>): Map<String, WdEntity> {
        val found = sortedMapOf<String, WdEntity>()
        var next = wanted
        while (next.isNotEmpty()) {
            val entities = wikidata.summaries(next, items = listOf("P31", "P179", "P8345", "P361"), strings = listOf("P11805"))
            entities.values.forEach { found[it.id] = it }
            next = entities.values.flatMap { it.items("P179") + it.items("P8345") }.toSet() - found.keys - next
        }
        return found
    }

    /** Everything with a TMDB id that Wikidata says is in each of [collections]. */
    private fun members(collections: Collection<String>): Map<String, List<WikidataTitle>> {
        val rows = collections.sorted().chunked(60).flatMap { batch ->
            wikidata.rows(
                """
                SELECT ?in ?item ?movie ?show ?links ?title ?part (MIN(?date) AS ?day) WHERE {
                  VALUES ?in { ${batch.joinToString(" ") { "wd:$it" }} }
                  ?item wdt:P179|wdt:P8345 ?in ; wikibase:sitelinks ?links .
                  OPTIONAL { ?item wdt:P4947 ?movie } OPTIONAL { ?item wdt:P4983 ?show }
                  FILTER(BOUND(?movie) || BOUND(?show))
                  OPTIONAL { ?item wdt:P577|wdt:P580 ?date }
                  OPTIONAL { ?item rdfs:label ?en FILTER(LANG(?en) = "en") }
                  OPTIONAL { ?item rdfs:label ?mul FILTER(LANG(?mul) = "mul") }
                  BIND(COALESCE(?en, ?mul) AS ?title)
                  BIND(EXISTS { VALUES ?class { ${PART_OF_SERIES_CLASSES.joinToString(" ") { "wd:$it" }} } ?item wdt:P31 ?class } AS ?part)
                } GROUP BY ?in ?item ?movie ?show ?links ?title ?part
                """.trimIndent(),
            )
        }
        return rows.groupBy({ it.getValue("in").substringAfterLast('/') }) { r ->
            val movie = r["movie"]
            WikidataTitle(
                r.getValue("item").substringAfterLast('/'), if (movie != null) TitleType.MOVIE else TitleType.SERIES,
                r["title"]?.let(::plainText), r["day"]?.take(10)?.takeIf { Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$").matches(it) },
                movie ?: r.getValue("show"), r["links"]?.toIntOrNull() ?: 0, part = r["part"] == "true",
            )
        }.mapValues { (_, list) -> list.sortedWith(compareBy({ it.item }, { it.tmdb.length }, { it.tmdb })).distinctBy { it.item } }
    }

    private fun titleItem(t: KnownTitle) = CollectionItem(id = t.id, source = WIKIDATA)

    /** [t] as an item of a collection: the title here, or by name if enough Wikipedias know it and it's out. */
    private fun item(t: WikidataTitle): CollectionItem? {
        (byItem[t.item] ?: byOutsideId[Triple(t.type, "tmdb", t.tmdb)])?.let { return titleItem(it) }
        val released = t.released ?: return null
        if (t.title == null || t.part || t.editions < MIN_EDITIONS || released > today || !EXTERNAL_IDS.getValue(Kind.MOVIE).getValue("tmdb").matches(t.tmdb)) return null
        return CollectionItem(
            type = t.type, title = mapOf("en" to t.title),
            // Wikidata writes a date known only to the year as its first of January.
            released = if (released.endsWith("-01-01")) released.take(4) else released,
            externalIds = mapOf("tmdb" to t.tmdb, WIKIDATA to t.item), source = WIKIDATA,
        )
    }

    /** The keys of every title in the collection [id], and in those inside it. */
    private fun titlesOf(id: String): Set<String> {
        val c = existing[id] ?: return emptySet()
        return (collectionsInside(c, existing) + id).flatMap { existing.getValue(it).contains }.map { it.key() }.toSet()
    }

    /** Merges and writes one collection; its id, or null when there's nothing worth writing. */
    private fun save(item: String, e: WdEntity, kinds: Map<String, CollectionKind>, old: TitleCollection?, contains: List<CollectionItem>): String? {
        if (old != null && old.id in locked) return old.id.also { notes += "$item: $it is locked (governance/locks.json), left as it is" }
        val id = old?.id ?: newId(Kind.COLLECTION)
        val what = "$item (${e.label()})"
        val merged = mergedContains(old, contains)
        // One title isn't a collection, unless a contributor made it one.
        if (merged.size < 2 && merged.none { it.source == null }) {
            if (old == null) return null
            // Nothing is deleted that a collection this run doesn't rewrite, or a contributor, put inside another.
            if (existing.values.any { c -> c.contains.any { it.id == id && (it.source == null || c.id in locked || c.externalIds[WIKIDATA] !in kinds) } }) return id
            val path = root.resolve("data").resolve(pathFor(old.id))
            path.deleteIfExists()
            deleted += "data/${pathFor(old.id)}"
            notes += "$what: fewer than two titles left, deleted"
            return null
        }
        val p = Recorder(today).also { it.record(WIKIDATA, item) }
        val name = LABEL_LANGUAGES.mapNotNull { (code, tag) -> e.labels[code]?.let { tag to it.trim() } }.toMap()
            .ifEmpty { e.label()?.let { mapOf("en" to it) }.orEmpty() }.let { if ("en" in it) it else e.labels["mul"]?.let { m -> it + ("en" to m) } ?: it }
        if (name.isEmpty() && old?.name.isNullOrEmpty()) return null.also { notes += "$what: no name on Wikidata, left out" }
        name.keys.forEach { p.wd("name.$it") }
        p.wd("kind")
        val overview = buildMap {
            WIKIPEDIA_EDITIONS.filterKeys { it in editions }.forEach { (edition, tag) ->
                val article = e.sitelinks["${edition}wiki"] ?: return@forEach
                wikipedia.summary(edition, article)?.let {
                    put(tag, it)
                    p.record("wikipedia:$edition", article)
                    p.wp(edition, "overview.$tag")
                }
            }
        }
        val tmdb = e.strings("P11805").firstOrNull { EXTERNAL_IDS.getValue(Kind.COLLECTION).getValue("tmdb").matches(it) }
            ?.takeIf { t -> (tmdbOwners.getOrPut(t) { id } == id).also { if (!it) notes += "$what: its TMDB collection $t already belongs to ${tmdbOwners[t]}; left out" } }
        p.wd("external_ids.$WIKIDATA")
        if (tmdb != null) p.wd("external_ids.tmdb")
        val fresh = TitleCollection(id, kinds.getValue(item), name, overview, contains = emptyList(), externalIds = buildMap { put(WIKIDATA, item); tmdb?.let { put("tmdb", it) } }, sources = p.records, provenance = p.provenance)
        val json = merger.merge(old?.let(::encode), encode(fresh), isSeries = false, what = what)
        val result = DataJson.decodeFromJsonElement(TitleCollection.serializer(), json).copy(contains = merged)

        val path = root.resolve("data").resolve(pathFor(id))
        val text = canonical(TitleCollection.serializer(), result)
        if (!path.exists() || path.readText() != text) {
            path.parent.createDirectories()
            path.writeText(text)
            written += "data/${pathFor(id)}"
        }
        return id
    }

    private fun encode(c: TitleCollection): JsonObject = DataJson.encodeToJsonElement(TitleCollection.serializer(), c).jsonObject

    /** What contributors put in, then what Wikidata says now, without what's excluded; by release date, collections first. */
    private fun mergedContains(old: TitleCollection?, fresh: List<CollectionItem>): List<CollectionItem> {
        val excluded = old?.excluded.orEmpty().toSet()
        fun outsideItem(i: CollectionItem) = i.externalIds[WIKIDATA] ?: byId[i.id]?.externalIds?.get(WIKIDATA)
        // A title listed by name that has since been added is named by its id.
        val kept = old?.contains.orEmpty().filter { it.source != WIKIDATA }.map { i ->
            i.type?.let { type -> i.externalIds.firstNotNullOfOrNull { (s, v) -> byOutsideId[Triple(type, s, v)] } }?.let { CollectionItem(id = it.id, source = i.source) } ?: i
        }
        return (kept + fresh.filter { it.key() !in excluded && outsideItem(it) !in excluded }).distinctBy { it.key() }
            .sortedWith(compareBy({ byId[it.id]?.released ?: it.released ?: if (it.type == null && it.id !in byId) "" else "9999" }, { it.key() }))
    }
}
