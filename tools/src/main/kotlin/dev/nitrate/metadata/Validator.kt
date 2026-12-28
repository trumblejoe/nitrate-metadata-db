package dev.nitrate.metadata

import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

/** One thing wrong, in [file] (relative to the repository, e.g. `data/series/3k/tv-3k9x2m7q.json`). */
data class Problem(val file: String, val message: String) {
    override fun toString() = "$file: $message"
}

/** Everything under `data/` and `full/` that parsed. */
class Database(
    val genres: List<Genre>,
    val tags: List<Tag>,
    val sources: List<Source>,
    val series: Map<String, Series>,
    val movies: Map<String, Movie>,
    val people: Map<String, Person>,
    val collections: Map<String, TitleCollection> = emptyMap(),
    /** Locks and trusted people (governance/). */
    val governance: Governance = Governance.NONE,
    /** The ids of the series, movies and people in full/: in the full database only (Editions.kt). */
    val full: Set<String> = emptySet(),
)

class Result(val database: Database, val problems: List<Problem>)

private const val GENRES = "genres.json"
private const val TAGS = "tags.json"
private const val SOURCES = "sources.json"
private val ALLOWED_OTHER_FILES = setOf(GENRES, TAGS, SOURCES, "README.md")

/** A source's id in data/sources.json, and a language edition's code (Wikipedia's subdomain: `en`, `pt`, `zh-yue`). */
private val SOURCE_ID = Regex("^[a-z][a-z0-9-]*$")
private val EDITION = Regex("^[a-z]{2,3}(-[a-z]+)*$")

private val LANGUAGE = Regex("^[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?$")
private val COUNTRY = Regex("^[A-Z]{2}$")
private val GENRE_ID = Regex("^[a-z][a-z0-9_]*$")
private val YEAR_OR_MONTH = Regex("^[0-9]{4}(-[0-9]{2})?$")
private const val MAX_RUNTIME = 1000
internal const val MAX_URL = 500
private const val MAX_DISCS = 200
/** A whole series on disc can run for days: up to 30 days' worth. */
private const val MAX_EDITION_RUNTIME = 43_200
private val CHANNELS = Regex("^[1-9][0-9]?\\.[0-9](\\.[0-9]{1,2})?$")
internal val HOMEPAGE = Regex("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[^\\s\"<>]*)?$")
internal val YOUTUBE_ID = Regex("^[A-Za-z0-9_-]{11}$")

/** A Commons file name: no namespace, path or link, and a picture's extension. */
internal val COMMONS_FILE = Regex("""^(?!File:)[^/\#<>\[\]{}|:]{1,240}\.(?i:jpe?g|png|svg|gif|tiff?|webp)$""")

/** The licenses Commons states that a CC BY-SA 4.0 database may link to and credit: CC0, public domain, CC BY and CC BY-SA. */
internal val ALLOWED_IMAGE_LICENSES: Set<String> = buildSet {
    add("CC0"); add("Public domain")
    listOf("1.0", "2.0", "2.5", "3.0", "4.0").forEach { v -> add("CC BY $v"); add("CC BY-SA $v") }
}

/** Which external ids each kind of entry may carry, and what each looks like. */
internal val EXTERNAL_IDS: Map<Kind, Map<String, Regex>> = run {
    val number = Regex("^[1-9][0-9]*$")
    val imdbTitle = Regex("^tt[0-9]{7,}$")
    val wikidata = Regex("^Q[1-9][0-9]*$")
    mapOf(
        Kind.SERIES to mapOf("tvdb" to number, "tmdb" to number, "imdb" to imdbTitle, "wikidata" to wikidata, "anidb" to number, "tvmaze" to number),
        Kind.EPISODE to mapOf("tvdb" to number, "tmdb" to number, "imdb" to imdbTitle, "wikidata" to wikidata, "tvmaze" to number),
        Kind.MOVIE to mapOf("tmdb" to number, "imdb" to imdbTitle, "wikidata" to wikidata, "tvdb" to number, "anidb" to number),
        Kind.COLLECTION to mapOf("tmdb" to number, "wikidata" to wikidata),
        Kind.PERSON to mapOf("tmdb" to number, "imdb" to Regex("^nm[0-9]{7,}$"), "wikidata" to wikidata, "tvdb" to number),
    )
}

private val WIKIDATA_ITEM = Regex("^Q[1-9][0-9]*$")

internal fun isTitleOrCollection(id: String) = isId(id, Kind.MOVIE) || isId(id, Kind.SERIES) || isId(id, Kind.COLLECTION)

/** What tells one item of a collection from another: its id, else an outside id. */
internal fun CollectionItem.key(): String =
    id ?: externalIds["wikidata"] ?: externalIds.entries.firstOrNull()?.let { "${it.key} ${it.value}" } ?: title.values.firstOrNull() ?: "(nothing)"

/** The name a value has in the data files. */
internal fun TagCategory.serialName(): String = TagCategory.serializer().descriptor.getElementName(ordinal)

internal fun OrderingType.serialName(): String = OrderingType.serializer().descriptor.getElementName(ordinal)

/** The ids of every collection inside [c], however deep ([c]'s own too, when they go round in a circle). */
internal fun collectionsInside(c: TitleCollection, all: Map<String, TitleCollection>): Set<String> {
    val found = linkedSetOf<String>()
    val left = ArrayDeque(listOf(c))
    while (left.isNotEmpty()) {
        left.removeFirst().contains.mapNotNull { all[it.id] }.forEach { if (found.add(it.id)) left += it }
    }
    return found
}

/** Checks the whole of `data/` and `full/` under [root], the repository. */
fun validate(root: Path): Result = Validator(root).run()

private class Validator(private val root: Path) {
    private val problems = mutableListOf<Problem>()
    private val data = root.resolve("data")

    private val genres = mutableListOf<Genre>()
    private val tags = mutableListOf<Tag>()
    private val sources = mutableListOf<Source>()
    private val series = linkedMapOf<String, Series>()
    private val movies = linkedMapOf<String, Movie>()
    private val people = linkedMapOf<String, Person>()
    private val full = linkedSetOf<String>()

    /** Which file each id (episodes included) and each external id was seen in. */
    private val idFiles = hashMapOf<String, String>()
    private val externalIdFiles = hashMapOf<Triple<Kind, String, String>, String>()

    private val collections = linkedMapOf<String, TitleCollection>()

    /** Credits to check once every person is known: file, context, person id. */
    private val personRefs = mutableListOf<Triple<String, String, String>>()

    /** The folder being read: data/ (core) or full/. */
    private var folder = data

    fun run(): Result {
        if (!data.exists()) {
            problems += Problem("data", "missing: the data folder")
        } else {
            loadSources()
            loadGenres()
            loadTags()
            data.walk().filter { it.isRegularFile() }.sortedBy { it.toString() }.forEach(::load)
            folder = root.resolve(Tier.FULL.folder)
            if (folder.exists()) folder.walk().filter { it.isRegularFile() }.sortedBy { it.toString() }.forEach(::load)
            checkReferences()
            checkCollections()
        }
        val governance = loadGovernance(root, series.keys + movies.keys + collections.keys, problems)
        return Result(Database(genres, tags, sources, series, movies, people, collections, governance, full), problems)
    }

    private fun fileName(path: Path) = path.relativeTo(root).invariantSeparatorsPathString

    private fun loadGenres() {
        val path = data.resolve(GENRES)
        val file = fileName(path)
        if (!path.exists()) {
            problems += Problem(file, "missing: the list of genres")
            return
        }
        val list = decode(path, ListSerializer(Genre.serializer())) ?: return
        val check = Checker(file)
        val seen = hashSetOf<String>()
        list.forEach { genre ->
            val at = "genre ${genre.id}"
            if (!GENRE_ID.matches(genre.id)) check.fail("$at: id must be lower case letters, digits and _")
            if (!seen.add(genre.id)) check.fail("$at: listed twice")
            check.localized("$at: name", genre.name, required = true)
            if ("en" !in genre.name) check.fail("$at: name needs English (en)")
        }
        genres += list
    }

    private fun loadSources() {
        val path = data.resolve(SOURCES)
        val file = fileName(path)
        if (!path.exists()) {
            problems += Problem(file, "missing: the list of sources")
            return
        }
        val list = decode(path, ListSerializer(Source.serializer())) ?: return
        val check = Checker(file)
        val seen = hashSetOf<String>()
        list.forEach { s ->
            val at = "source ${s.id}"
            if (!SOURCE_ID.matches(s.id)) check.fail("$at: id must be lower case letters, digits and -")
            if (!seen.add(s.id)) check.fail("$at: listed twice")
            listOf("name" to s.name, "license" to s.license, "url" to s.url, "terms_url" to s.termsUrl, "attribution" to s.attribution)
                .forEach { (field, value) -> check.text("$at: $field", value) }
            check.date("$at: terms_checked", s.termsChecked)
        }
        sources += list
    }

    private fun loadTags() {
        val path = data.resolve(TAGS)
        val file = fileName(path)
        if (!path.exists()) {
            problems += Problem(file, "missing: the list of tags")
            return
        }
        val list = decode(path, ListSerializer(Tag.serializer())) ?: return
        val check = Checker(file)
        val seen = hashSetOf<String>()
        list.forEach { tag ->
            val at = "tag ${tag.id}"
            if (!GENRE_ID.matches(tag.id)) check.fail("$at: id must be lower case letters, digits and _")
            if (!seen.add(tag.id)) check.fail("$at: listed twice")
            check.localized("$at: name", tag.name, required = true)
            if ("en" !in tag.name) check.fail("$at: name needs English (en)")
            check.localized("$at: description", tag.description)
            if ("en" !in tag.description) check.fail("$at: description needs English (en), saying when to use it")
        }
        tags += list
    }

    private fun load(path: Path) {
        val relative = path.relativeTo(folder).invariantSeparatorsPathString
        val kindFolder = relative.substringBefore('/')
        val kind = Kind.entries.firstOrNull { it.folder == kindFolder && relative.contains('/') }
        val inFull = folder != data
        when {
            inFull && kind == Kind.COLLECTION -> problems += Problem(fileName(path), "collections live in data/ only (they may name titles in full/)")
            (if (inFull) relative == "README.md" else relative in ALLOWED_OTHER_FILES) -> Unit
            kind == null || !relative.endsWith(".json") -> problems += Problem(fileName(path),
                if (inFull) "unexpected file: full/ holds only series/, movies/, people/ (JSON files) and README.md"
                else "unexpected file: data/ holds only series/, movies/, people/, collections/ (JSON files), $GENRES, $TAGS, $SOURCES and README.md")
            kind == Kind.SERIES -> decode(path, Series.serializer())?.let { checkEntry(path, relative, it.id, kind) { c -> c.series(it) }; series[it.id] = it }
            kind == Kind.MOVIE -> decode(path, Movie.serializer())?.let { checkEntry(path, relative, it.id, kind) { c -> c.movie(it) }; movies[it.id] = it }
            kind == Kind.PERSON -> decode(path, Person.serializer())?.let { checkEntry(path, relative, it.id, kind) { c -> c.person(it) }; people[it.id] = it }
            kind == Kind.COLLECTION -> decode(path, TitleCollection.serializer())?.let { checkEntry(path, relative, it.id, kind) { c -> c.collection(it) }; collections[it.id] = it }
        }
    }

    private fun <T> decode(path: Path, serializer: KSerializer<T>): T? {
        val file = fileName(path)
        val text = path.readText()
        val value = try {
            DataJson.decodeFromString(serializer, text)
        } catch (e: SerializationException) {
            problems += Problem(file, "can't read: ${e.message?.lineSequence()?.first()}")
            return null
        } catch (e: IllegalArgumentException) {
            problems += Problem(file, "can't read: ${e.message?.lineSequence()?.first()}")
            return null
        }
        // Plain text only, everywhere: links only for the sources' own addresses and entries' official websites.
        val links = if (file.endsWith("/$SOURCES")) setOf("url", "terms_url") else setOf("homepage")
        unsafeStrings(DataJson.parseToJsonElement(text), links).take(20).forEach { (at, why) -> problems += Problem(file, "$at: $why") }
        if (canonical(serializer, value) != text) {
            problems += Problem(file, "not in canonical form (or has a repeated key): run ./gradlew :tools:run --args=format")
        }
        return value
    }

    private fun checkEntry(path: Path, relative: String, id: String, kind: Kind, body: (Checker) -> Unit) {
        val check = Checker(fileName(path))
        if (!isId(id, kind)) {
            check.fail("id $id: not a ${kind.name.lowercase()} id (${kind.prefix}- and 8 characters; ./gradlew :tools:run --args=\"new-id ${kind.prefix}\" makes one)")
        } else if (pathFor(id) != relative) {
            check.fail("id $id: belongs in ${folder.fileName}/${pathFor(id)}")
        }
        if (folder != data) full += id
        check.claimId(id)
        body(check)
    }

    private fun checkReferences() {
        personRefs.forEach { (file, at, id) ->
            when {
                id !in people -> problems += Problem(file, "$at: no person $id in data/people or full/people")
                // Core is built from data/ alone, so the people a core entry credits are there too.
                id in full && file.startsWith("data/") ->
                    problems += Problem(file, "$at: $id is in full/people, but the people a core entry credits are in data/people (nmdb move core $id)")
            }
        }
    }

    /** What each collection names is there, nothing contains itself through others, and orders name only what's in it. */
    private fun checkCollections() {
        collections.values.forEach { c ->
            val file = "data/${pathFor(c.id)}"
            c.contains.mapNotNull { it.id }.filter { isTitleOrCollection(it) && it !in series && it !in movies && it !in collections }
                .forEach { problems += Problem(file, "contains $it: no such entry") }
            val inside = collectionsInside(c, collections)
            if (c.id in inside) problems += Problem(file, "contains: it's inside itself, through ${inside.filter { it != c.id }.joinToString()}")
            val within = (inside + c.id).mapNotNull { collections[it] }.flatMap { it.contains }
                // A title listed by name that has since been added may still be named by its Wikidata item.
                .flatMap { listOfNotNull(it.id, it.externalIds["wikidata"], movies[it.id]?.externalIds?.get("wikidata"), series[it.id]?.externalIds?.get("wikidata")) }.toSet()
            c.orders.forEach { (key, o) ->
                o.items.filter { it !in within || isId(it, Kind.COLLECTION) }.forEach { problems += Problem(file, "orders.$key: $it isn't a title in this collection") }
            }
        }
    }

    /** Checks for one file. */
    inner class Checker(private val file: String) {
        fun fail(message: String) {
            problems += Problem(file, message)
        }

        fun claimId(id: String) {
            val earlier = idFiles.putIfAbsent(id, file)
            if (earlier != null) fail("id $id: already used in $earlier")
        }

        fun series(s: Series) {
            localized("title", s.title, required = true)
            language("original_language", s.originalLanguage)
            if (s.originalLanguage !in s.title) fail("title: needs the original language (${s.originalLanguage})")
            aliases(s.aliases, s.title)
            localized("overview", s.overview)
            localized("premise", s.premise)
            s.firstAired?.let { date("first_aired", it) }
            s.lastAired?.let { date("last_aired", it) }
            if (s.firstAired != null && s.lastAired != null && s.lastAired < s.firstAired) fail("last_aired: before first_aired")
            countries("countries", s.countries)
            names("networks", s.networks)
            names("studios", s.studios)
            s.homepage?.let { homepage("homepage", it) }
            trailers(s.trailers)
            images(s.images, setOf(ImageKind.POSTER, ImageKind.LOGO))
            genres("genres", s.genres)
            tags("tags", s.tags)
            s.runtimeMinutes?.let { runtime("runtime_minutes", it) }
            contentRatings(s.contentRatings)
            externalIds("external_ids", Kind.SERIES, s.externalIds)
            credits("credits", s.credits, onEpisode = false)
            provenance("", Series.serializer(), s, s.sources, s.provenance)

            val episodeIds = hashSetOf<String>()
            s.episodes.forEach { e ->
                val at = "episode ${e.id}"
                if (!isId(e.id, Kind.EPISODE)) fail("$at: not an episode id (ep- and 8 characters)")
                if (episodeIds.add(e.id)) claimId(e.id) else fail("$at: listed twice")
                localized("$at: title", e.title)
                localized("$at: overview", e.overview)
                e.aired?.let { date("$at: aired", it) }
                e.runtimeMinutes?.let { runtime("$at: runtime_minutes", it) }
                tags("$at: tags", e.tags)
                externalIds("$at: external_ids", Kind.EPISODE, e.externalIds)
                credits("$at: credits", e.credits, onEpisode = true)
                provenance("$at: ", Episode.serializer(), e, e.sources, e.provenance)
            }
            val aired = s.orderings.values.count { it.type == OrderingType.AIRED }
            if (s.episodes.isNotEmpty() && aired == 0) fail("orderings: needs one of type aired, the order the episodes were first released in")
            if (aired > 1) fail("orderings: only one may be of type aired")
            OrderingType.entries.filter { it != OrderingType.FAN }.forEach { type ->
                val ofType = s.orderings.filterValues { it.type == type }
                val defaults = ofType.filterValues { it.default }.keys
                when {
                    defaults.size > 1 -> fail("orderings: ${defaults.joinToString()} are all default for ${type.serialName()}; only one may be")
                    ofType.size > 1 && defaults.isEmpty() -> fail("orderings: ${ofType.keys.joinToString()} are all ${type.serialName()}; mark the one Jellyfin should use with \"default\": true")
                }
            }
            val placedSomewhere = hashSetOf<String>()
            s.orderings.forEach { (name, ordering) -> placedSomewhere += ordering(name, ordering, episodeIds, s.orderings) }
            episodeIds.filter { it !in placedSomewhere }.sorted().forEach {
                fail("episode $it: not in any ordering (every episode needs a place in at least one)")
            }
            editions(s.editions, s.orderings)
            specials(s)
        }

        /** Kinds, parts and cuts belong to specials: episodes in some ordering's season 0. */
        private fun specials(s: Series) {
            val inSeasonZero = s.orderings.values.flatMap { o -> o.seasons.filter { it.number == 0 }.flatMap { it.episodes } }.toSet()
            val byId = s.episodes.associateBy { it.id }
            s.episodes.forEach { e ->
                val at = "episode ${e.id}"
                if ((e.kind != null || e.parts.isNotEmpty() || e.cutOf != null) && e.id !in inSeasonZero) fail("$at: only specials (season 0) have a kind, parts or cut_of")
                e.cutOf?.let { of ->
                    when {
                        of == e.id -> fail("$at: cut_of: names itself")
                        of !in byId -> fail("$at: cut_of: no episode $of in this series")
                        byId.getValue(of).cutOf != null -> fail("$at: cut_of: $of is itself a cut of another episode; name that one")
                    }
                    if (e.kind != null && e.kind != SpecialKind.EXTENDED) fail("$at: cut_of: a cut's kind is extended")
                    if (e.parts.isNotEmpty()) fail("$at: cut_of: a combined special isn't a cut of one episode")
                }
                e.parts.forEach { part ->
                    when {
                        part == e.id -> fail("$at: parts: lists itself")
                        part !in byId -> fail("$at: parts: no episode $part in this series")
                        part !in inSeasonZero -> fail("$at: parts: $part isn't a special")
                        byId.getValue(part).parts.isNotEmpty() -> fail("$at: parts: $part combines others itself")
                    }
                }
                if (e.parts.size == 1) fail("$at: parts: a combined special has at least two")
                duplicates("$at: parts", e.parts)
            }
        }

        /** Checks an ordering, and returns the episodes it places. */
        private fun ordering(name: String, ordering: Ordering, episodeIds: Set<String>, all: Map<String, Ordering>): Set<String> {
            val at = "orderings.$name"
            if (!ORDERING_KEY.matches(name) || name.length > 40) fail("$at: keys are lower case words joined by hyphens, like netflix or fan-condensed-v2")
            localized("$at: name", ordering.name)
            localized("$at: description", ordering.description)
            ordering.madeBy.forEachIndexed { i, maker ->
                val mat = "$at: made_by ${i + 1}"
                when {
                    (maker.name == null) == (maker.person == null) -> fail("$mat: give either a name or a person, not both")
                    maker.name != null -> text(mat, maker.name)
                    !isId(maker.person!!, Kind.PERSON) -> fail("$mat: not a person id")
                    else -> personRefs += Triple(file, mat, maker.person)
                }
            }
            if (ordering.type == OrderingType.FAN) {
                if (ordering.madeBy.isEmpty()) fail("$at: a fan cut needs made_by, its editor")
                if (ordering.default) fail("$at: a fan cut is never the default; it is chosen per series")
                if (ordering.name.isEmpty()) fail("$at: a fan cut needs a name")
            }
            ordering.version?.let { text("$at: version", it) }
            ordering.released?.let { partialDate("$at: released", it) }
            ordering.replaces?.let { earlier ->
                when {
                    earlier == name -> fail("$at: replaces itself")
                    earlier !in all -> fail("$at: replaces $earlier, which this series doesn't have")
                    all.getValue(earlier).type != ordering.type -> fail("$at: replaces $earlier, which is a different type")
                }
            }
            val sizes = hashMapOf<Int, Int>()
            val placed = hashMapOf<String, Int>()
            ordering.seasons.forEach { season ->
                val sat = "$at season ${season.number}"
                if (season.number < 0) fail("$sat: season numbers start at 0 (specials)")
                if (sizes.put(season.number, season.episodes.size) != null) fail("$sat: listed twice")
                localized("$sat: name", season.name)
                localized("$sat: overview", season.overview)
                season.episodes.forEach { id ->
                    if (id !in episodeIds) fail("$sat: no episode $id in this series")
                    val earlier = placed.put(id, season.number)
                    if (earlier != null) fail("$sat: episode $id is already in season $earlier")
                }
            }
            if (ordering.type == OrderingType.ABSOLUTE && sizes.keys.any { it != 1 }) fail("$at: absolute numbering has a single season, 1 (specials stay out of it)")

            ordering.specials.forEach { (id, p) ->
                val pat = "$at specials $id"
                if (placed[id] != 0) fail("$pat: only season 0 episodes are placed")
                val before = p.airsBeforeSeason != null || p.airsBeforeEpisode != null
                when {
                    before && p.airsAfterSeason != null -> fail("$pat: either airs_before_* or airs_after_season, not both")
                    p.airsAfterSeason != null -> if (p.airsAfterSeason !in sizes || p.airsAfterSeason == 0) fail("$pat: airs_after_season: no season ${p.airsAfterSeason}")
                    p.airsBeforeSeason == null -> fail("$pat: airs_before_episode needs airs_before_season")
                    p.airsBeforeSeason !in sizes || p.airsBeforeSeason == 0 -> fail("$pat: airs_before_season: no season ${p.airsBeforeSeason}")
                    p.airsBeforeEpisode != null && p.airsBeforeEpisode !in 1..sizes.getValue(p.airsBeforeSeason) ->
                        fail("$pat: airs_before_episode: season ${p.airsBeforeSeason} has no episode ${p.airsBeforeEpisode}")
                    else -> Unit
                }
                if (!before && p.airsAfterSeason == null) fail("$pat: needs airs_before_season or airs_after_season")
            }
            return placed.keys
        }

        fun movie(m: Movie) {
            localized("title", m.title, required = true)
            language("original_language", m.originalLanguage)
            if (m.originalLanguage !in m.title) fail("title: needs the original language (${m.originalLanguage})")
            aliases(m.aliases, m.title)
            localized("overview", m.overview)
            localized("premise", m.premise)
            localized("tagline", m.tagline)
            val releases = hashSetOf<ReleaseDate>()
            m.releaseDates.forEach { r ->
                val at = "release_dates ${r.country} ${r.date}"
                country(at, r.country)
                date(at, r.date)
                if (!releases.add(r)) fail("$at: listed twice")
            }
            m.runtimeMinutes?.let { runtime("runtime_minutes", it) }
            countries("countries", m.countries)
            names("studios", m.studios)
            m.homepage?.let { homepage("homepage", it) }
            trailers(m.trailers)
            images(m.images, setOf(ImageKind.POSTER, ImageKind.LOGO))
            genres("genres", m.genres)
            tags("tags", m.tags)
            contentRatings(m.contentRatings)
            externalIds("external_ids", Kind.MOVIE, m.externalIds)
            credits("credits", m.credits, onEpisode = false)
            provenance("", Movie.serializer(), m, m.sources, m.provenance)
            editions(m.editions, null)
        }

        /** Editions; [orderings] is the series' (null for a movie, whose editions name none). */
        private fun editions(editions: Map<String, Edition>, orderings: Map<String, Ordering>?) {
            editions.forEach { (key, e) ->
                val at = "editions.$key"
                if (!ORDERING_KEY.matches(key) || key.length > 40) fail("$at: keys are lower case words joined by hyphens, like us-bluray or uk-4k-extended")
                e.country?.let { country("$at: country", it) }
                val allowed = when (e.format) {
                    DiscFormat.BLURAY, DiscFormat.BLURAY_3D, DiscFormat.UHD_BLURAY -> setOf("A", "B", "C")
                    DiscFormat.DVD -> (1..8).mapTo(hashSetOf()) { "$it" }
                    DiscFormat.HD_DVD -> emptySet()
                }
                e.regions.forEach { r ->
                    when {
                        r == "free" -> if (e.regions.size > 1) fail("$at: regions: free stands alone")
                        r !in allowed -> fail("$at: regions: $r isn't a ${fmt(e.format)} region (${(allowed.sorted() + "free").joinToString()})")
                    }
                }
                duplicates("$at: regions", e.regions)
                e.released?.let { partialDate("$at: released", it) }
                e.resolution?.let { r ->
                    val ok = when (e.format) {
                        DiscFormat.UHD_BLURAY -> r == Resolution.P2160
                        DiscFormat.BLURAY, DiscFormat.BLURAY_3D, DiscFormat.HD_DVD -> r.lines in 480..1080
                        DiscFormat.DVD -> r.lines <= 576
                    }
                    if (!ok) fail("$at: resolution: a ${fmt(e.format)} can't hold ${Resolution.serializer().descriptor.getElementName(r.ordinal)}")
                }
                if (e.hdr.isNotEmpty() && e.format != DiscFormat.UHD_BLURAY) fail("$at: hdr: only Ultra HD Blu-rays carry HDR")
                duplicates("$at: hdr", e.hdr.map { it.name })
                e.audio?.channels?.let { if (!CHANNELS.matches(it)) fail("$at: audio: channels: not a layout like 2.0, 5.1 or 7.1.4") }
                e.discs?.let { if (it !in 1..MAX_DISCS) fail("$at: discs: $it discs?") }
                e.runtimeMinutes?.let { if (it !in 1..MAX_EDITION_RUNTIME) fail("$at: runtime_minutes: $it minutes?") }
                localized("$at: cut_name", e.cutName)
                localized("$at: cut_description", e.cutDescription)
                if (e.cutDescription.isNotEmpty() && e.cutName.isEmpty()) fail("$at: cut_description needs a cut_name")
                when {
                    e.ordering == null -> Unit
                    orderings == null -> fail("$at: ordering: only series editions follow an ordering")
                    e.ordering !in orderings -> fail("$at: ordering: this series has no ordering ${e.ordering}")
                }
            }
        }

        private fun fmt(f: DiscFormat) = DiscFormat.serializer().descriptor.getElementName(f.ordinal)

        fun person(p: Person) {
            localized("name", p.name, required = true)
            val seenNames = hashSetOf<OtherName>()
            p.otherNames.forEach { n ->
                val at = "other_names ${n.lang}"
                language(at, n.lang)
                text(at, n.name)
                if (!seenNames.add(n)) fail("$at: \"${n.name}\" listed twice")
                if (p.name[n.lang] == n.name) fail("$at: \"${n.name}\" is already the name")
            }
            p.birthDate?.let { partialDate("birth_date", it) }
            p.deathDate?.let { partialDate("death_date", it) }
            if (p.birthDate != null && p.deathDate != null && p.deathDate < p.birthDate) fail("death_date: before birth_date")
            p.birthPlace?.let { text("birth_place", it) }
            localized("biography", p.biography)
            images(p.images, setOf(ImageKind.PHOTO))
            externalIds("external_ids", Kind.PERSON, p.externalIds)
            provenance("", Person.serializer(), p, p.sources, p.provenance)
        }

        /** A source as entries name it: an id from data/sources.json, with the edition if it has editions (`wikipedia:en`). */
        fun source(at: String, name: String) {
            val listed = sources.firstOrNull { it.id == sourceBase(name) }
            val edition = name.substringAfter(':', "")
            when {
                listed == null -> fail("$at: $name is not one we may use (only those in data/$SOURCES: ${sources.joinToString { it.id }})")
                listed.languageEditions && !EDITION.matches(edition) -> fail("$at: $name needs its language edition, e.g. ${listed.id}:en")
                !listed.languageEditions && ':' in name -> fail("$at: ${listed.id} has no editions")
            }
        }

        /** The entry's [records] in sources, and where each of its values came from. */
        private fun <T> provenance(at: String, serializer: kotlinx.serialization.KSerializer<T>, value: T, records: List<EntrySource>, provenance: Map<String, Provenance>) {
            val seen = hashSetOf<Pair<String, String>>()
            records.forEach { r ->
                val rat = "${at}sources ${r.source}"
                source(rat, r.source)
                text("$rat: id", r.id)
                date("$rat: retrieved", r.retrieved)
                if (!seen.add(r.source to r.id)) fail("$rat: ${r.id} listed twice")
            }
            val recorded = records.mapTo(hashSetOf()) { it.source }
            val keys = provenanceKeys(serializer, value)
            provenance.forEach { (key, p) ->
                val pat = "${at}provenance.$key"
                if (key !in keys) fail("$pat: no such value in this entry")
                source("$pat: source", p.source)
                if (p.source !in recorded) fail("$pat: ${p.source} isn't in the entry's sources (add which record it came from)")
                if (p.aiGenerated && key.substringBefore('.') !in AI_TEXT_FIELDS) fail("$pat: only ${AI_TEXT_FIELDS.joinToString()} may be AI-written")
            }
        }

        fun text(at: String, value: String) {
            if (value.isBlank()) fail("$at: empty")
            else if (value != value.trim()) fail("$at: starts or ends with spaces")
        }

        fun localized(at: String, value: Map<String, String>, required: Boolean = false) {
            if (required && value.isEmpty()) fail("$at: needs at least one language")
            value.forEach { (lang, text) ->
                language("$at.$lang", lang)
                text("$at.$lang", text)
            }
        }

        fun language(at: String, tag: String) {
            if (!LANGUAGE.matches(tag)) fail("$at: not a language tag like en, pt-BR or zh-Hant")
        }

        private fun country(at: String, code: String) {
            if (!COUNTRY.matches(code)) fail("$at: not a country code like US or GB")
        }

        private fun countries(at: String, codes: List<String>) {
            codes.forEach { country("$at $it", it) }
            duplicates(at, codes)
        }

        private fun names(at: String, values: List<String>) {
            values.forEach { text(at, it) }
            duplicates(at, values)
        }

        private fun genres(at: String, ids: List<String>) {
            val known = genres.mapTo(hashSetOf()) { it.id }
            ids.filter { it !in known }.forEach { fail("$at: unknown genre $it (add it to data/$GENRES first)") }
            duplicates(at, ids)
        }

        private fun tags(at: String, refs: List<TagRef>) {
            val known = tags.mapTo(hashSetOf()) { it.id }
            refs.forEach { r ->
                val rat = "$at ${r.tag}"
                if (r.tag !in known) fail("$rat: unknown tag (add it to data/$TAGS first)")
                r.source?.let { source("$rat: source", it) }
                if (r.aiGenerated && r.source == null) fail("$rat: an AI-suggested tag needs the source it was based on")
            }
            duplicates(at, refs.map { it.tag })
        }

        private fun duplicates(at: String, values: List<String>) {
            values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach { fail("$at: $it listed twice") }
        }

        /** An official website: a plain http(s) address, no user name or password in it. */
        private fun homepage(at: String, url: String) {
            if (url.length > MAX_URL || !HOMEPAGE.matches(url)) fail("$at: not a web address like https://example.com/show")
        }

        private fun trailers(trailers: List<Trailer>) {
            trailers.forEach { t ->
                if (t.site == VideoSite.YOUTUBE && !YOUTUBE_ID.matches(t.key)) fail("trailers ${t.key}: not a YouTube video id (11 letters, digits, - and _)")
            }
            duplicates("trailers", trailers.map { "${t(it.site)}:${it.key}" })
        }

        /** Pictures on Commons: a plain file name, a free license, and only the kinds [kinds] the entry may have. */
        private fun images(images: List<Image>, kinds: Set<ImageKind>) {
            images.forEach { i ->
                val at = "images ${i.file}"
                if (i.kind !in kinds) fail("$at: a ${ImageKind.serializer().descriptor.getElementName(i.kind.ordinal)} doesn't belong here")
                if (!COMMONS_FILE.matches(i.file)) fail("$at: not a Wikimedia Commons file name (no File:, slashes or links)")
                if (i.license !in ALLOWED_IMAGE_LICENSES) fail("$at: license \"${i.license}\" isn't one a CC BY-SA database may link to")
                i.author?.let { text("$at author", it) }
                if (i.width != null && i.width <= 0 || i.height != null && i.height <= 0) fail("$at: width and height are positive")
            }
            duplicates("images", images.map { it.file })
        }

        private fun t(site: VideoSite) = VideoSite.serializer().descriptor.getElementName(site.ordinal)

        fun collection(c: TitleCollection) {
            localized("name", c.name, required = true)
            localized("overview", c.overview)
            if (c.contains.isEmpty()) fail("contains: nothing in it")
            c.contains.forEach { collectionItem(c, it) }
            duplicates("contains", c.contains.map { it.key() })
            c.excluded.forEach { e ->
                if (!isTitleOrCollection(e) && !WIKIDATA_ITEM.matches(e)) fail("excluded $e: not a movie, series or collection id, nor a Wikidata item")
                if (c.contains.any { it.id == e || it.externalIds["wikidata"] == e }) fail("excluded $e: contained as well; take it out of one of them")
            }
            duplicates("excluded", c.excluded)
            c.orders.forEach { (key, o) ->
                val at = "orders.$key"
                if (!ORDERING_KEY.matches(key) || key.length > 40) fail("$at: keys are lower case words joined by hyphens, like story")
                if (key == "release") fail("$at: release order is worked out from the titles' dates")
                localized("$at: name", o.name)
                if (o.items.isEmpty()) fail("$at: no items")
                duplicates(at, o.items)
            }
            externalIds("external_ids", Kind.COLLECTION, c.externalIds)
            provenance("", TitleCollection.serializer(), c, c.sources, c.provenance)
        }

        private fun collectionItem(c: TitleCollection, item: CollectionItem) {
            val at = "contains ${item.key()}"
            item.source?.let { source("$at: source", it) }
            if (item.id != null) {
                if (!isTitleOrCollection(item.id)) fail("$at: not a movie, series or collection id")
                if (item.id == c.id) fail("$at: a collection can't contain itself")
                if (item.type != null || item.title.isNotEmpty() || item.released != null || item.externalIds.isNotEmpty()) fail("$at: an id says everything; type, title, released and external_ids are for titles not in the database")
                return
            }
            localized("$at: title", item.title, required = true)
            item.released?.let { partialDate("$at: released", it) }
            if (item.externalIds.isEmpty()) fail("$at: needs an external id, so the title can be matched")
            val allowed = EXTERNAL_IDS.getValue(if (item.type == TitleType.SERIES) Kind.SERIES else Kind.MOVIE)
            if (item.type == null) fail("$at: needs a type (movie or series)")
            else item.externalIds.forEach { (source, value) ->
                if (allowed[source]?.matches(value) != true) fail("$at: external_ids.$source: $value doesn't look like a ${item.type.name.lowercase()}'s $source id")
            }
        }

        private fun aliases(aliases: List<Alias>, titles: Map<String, String>) {
            val seen = hashSetOf<Alias>()
            aliases.forEach { a ->
                val at = "aliases ${a.lang}"
                language(at, a.lang)
                text(at, a.title)
                if (!seen.add(a)) fail("$at: \"${a.title}\" listed twice")
                if (titles[a.lang] == a.title) fail("$at: \"${a.title}\" is already the title")
            }
        }

        fun date(at: String, value: String) {
            try {
                LocalDate.parse(value)
            } catch (_: DateTimeParseException) {
                fail("$at: not a date like 2008-01-20")
            }
        }

        fun partialDate(at: String, value: String) {
            if (YEAR_OR_MONTH.matches(value)) {
                if (value.length == 7 && value.substring(5).toInt() !in 1..12) fail("$at: no month ${value.substring(5)}")
            } else {
                try {
                    LocalDate.parse(value)
                } catch (_: DateTimeParseException) {
                    fail("$at: not a date like 1956-03-07, 1956-03 or 1956")
                }
            }
        }

        private fun runtime(at: String, minutes: Int) {
            if (minutes !in 1..MAX_RUNTIME) fail("$at: $minutes minutes?")
        }

        private fun contentRatings(ratings: Map<String, String>) {
            ratings.forEach { (country, rating) ->
                country("content_ratings.$country", country)
                text("content_ratings.$country", rating)
            }
        }

        private fun externalIds(at: String, kind: Kind, ids: Map<String, String>) {
            val allowed = EXTERNAL_IDS.getValue(kind)
            ids.forEach { (source, value) ->
                val format = allowed[source]
                if (format == null) {
                    fail("$at.$source: not an id source for a ${kind.name.lowercase()} (${allowed.keys.joinToString()})")
                } else if (!format.matches(value)) {
                    fail("$at.$source: $value doesn't look like a $source id")
                } else {
                    val earlier = externalIdFiles.putIfAbsent(Triple(kind, source, value), file)
                    if (earlier != null) fail("$at.$source: $value is already used in $earlier (a duplicate entry?)")
                }
            }
        }

        private fun credits(at: String, credits: List<Credit>, onEpisode: Boolean) {
            val seen = hashSetOf<Credit>()
            credits.forEach { c ->
                val cat = "$at ${c.person}"
                if (!isId(c.person, Kind.PERSON)) fail("$cat: not a person id")
                else personRefs += Triple(file, cat, c.person)
                if (!seen.add(c)) fail("$cat: listed twice")
                val acting = c.role == Role.ACTOR || c.role == Role.GUEST_STAR
                c.character?.let { if (acting) text("$cat: character", it) else fail("$cat: only actors and guest stars play characters") }
                if (c.role == Role.GUEST_STAR && !onEpisode) fail("$cat: guest stars are credited on episodes")
            }
        }
    }
}
