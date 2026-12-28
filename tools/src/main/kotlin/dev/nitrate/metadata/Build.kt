package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream
import kotlinx.serialization.Serializable

// Builds the SQLite database the Jellyfin plugin downloads. The schema is described in
// docs/database.md; bump SCHEMA_VERSION on any change the plugin has to know about.
//
// The build is deterministic: the same data gives the same bytes (rows go in sorted, nothing
// time- or machine-dependent is stored), so a release is only needed when the hash changes.

const val SCHEMA_VERSION = 13
/** Core's files ([Tier.CORE]): the ones the plugin downloads. */
const val DATABASE_FILE = "nitrate-metadata.sqlite"
const val ARCHIVE_FILE = "$DATABASE_FILE.gz"
const val MANIFEST_FILE = "nitrate-metadata.json"

const val LICENSE_ID = "CC-BY-SA-4.0"
const val CREDIT = "Nitrate Metadata DB contributors, CC BY-SA 4.0, https://github.com/trumblejoe/nitrate-metadata-db"
const val TDM_RESERVATION =
    "Text and data mining rights, including training of AI models, are reserved under Article 4(3) of " +
        "Directive (EU) 2019/790. This data may be mined or used for training only under the terms of CC BY-SA 4.0."

/** Sits next to the database in each release; the plugin reads it to decide whether to download. */
@Serializable
data class Manifest(
    val schemaVersion: Int,
    val file: String,
    val size: Long,
    val sha256: String,
    val databaseSize: Long,
    val databaseSha256: String,
    /** A hash of the rows (see [contentSha256]): the same for a fresh download and a patched copy. */
    val contentSha256: String,
    val sourceCommit: String?,
    /** Which database this is: `core` or `full` ([Tier]). */
    val tier: String,
    val counts: Counts,
    // No defaults: the canonical JSON leaves defaults out, and these must always be written.
    val license: String,
    val credit: String,
    val tdmReservation: String,
    /** The sources the data includes, each with the credit it needs. */
    val sources: List<ManifestSource> = emptyList(),
    /** The update file from the previous release, when there is one ([writePatch]). */
    val patch: ManifestPatch? = null,
)

@Serializable
data class ManifestSource(val id: String, val name: String, val license: String, val url: String, val attribution: String)

/** The ids (from data/sources.json) of every source some entry or tag uses. */
fun usedSources(db: Database): Set<String> = buildSet {
    fun add(records: List<EntrySource>, tags: List<TagRef>) {
        records.forEach { add(sourceBase(it.source)) }
        tags.forEach { t -> t.source?.let { add(sourceBase(it)) } }
    }
    db.series.values.forEach { s ->
        add(s.sources, s.tags)
        s.episodes.forEach { add(it.sources, it.tags) }
    }
    db.movies.values.forEach { add(it.sources, it.tags) }
    db.people.values.forEach { add(it.sources, emptyList()) }
    db.collections.values.forEach { c ->
        add(c.sources, emptyList())
        c.contains.forEach { i -> i.source?.let { add(sourceBase(it)) } }
    }
}

@Serializable
data class Counts(val series: Int, val episodes: Int, val movies: Int, val people: Int, val collections: Int)

/**
 * What goes into [tier]'s database: everything for full; for core, only the entries in data/
 * (Tiers.kt). Core's text is cut down to [CORE_LANGUAGES] as it's written ([SqliteWriter]).
 */
fun forTier(db: Database, tier: Tier): Database = if (tier == Tier.FULL) db else Database(
    db.genres, db.tags, db.sources,
    db.series.filterKeys { it !in db.full }, db.movies.filterKeys { it !in db.full }, db.people.filterKeys { it !in db.full },
    // A title only full has is one core doesn't have yet: listed by name, so it still shows as missing.
    db.collections.mapValues { (_, c) -> c.copy(contains = c.contains.map { if (it.id in db.full) unlisted(it, db) else it }) },
    Governance(db.governance.trust, db.governance.locks.filter { it.entry !in db.full }),
)

/** The date a title came out first: a movie's earliest release, a series' first episode. */
internal fun released(m: Movie): String? = m.releaseDates.minOfOrNull { it.date }

/** [item], a title of [db], as one the database doesn't have. */
private fun unlisted(item: CollectionItem, db: Database): CollectionItem {
    val movie = db.movies[item.id]
    val series = db.series[item.id]
    return CollectionItem(
        type = if (movie != null) TitleType.MOVIE else TitleType.SERIES,
        title = movie?.title ?: series!!.title,
        released = movie?.let(::released) ?: series?.firstAired,
        externalIds = movie?.externalIds ?: series!!.externalIds,
        source = item.source,
    )
}

/**
 * Writes [tier]'s database, its archive and its manifest ([Tier.databaseFile]…) into [out].
 * [allLanguages] keeps text in every language in core too: for the plugin's test database, whose
 * tests check how the plugin chooses between languages.
 */
fun build(db: Database, out: Path, sourceCommit: String?, tier: Tier = Tier.CORE, allLanguages: Boolean = false): Manifest {
    out.createDirectories()
    @Suppress("NAME_SHADOWING") val db = forTier(db, tier)
    val database = out.resolve(tier.databaseFile)
    database.deleteIfExists()
    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
        connection.autoCommit = false
        SqliteWriter(connection, if (tier == Tier.CORE && !allLanguages) ::inCore else { _ -> true }).write(db)
        connection.commit()
        connection.autoCommit = true
        connection.createStatement().use { it.execute("VACUUM") }
    }
    val content = contentSha256(database)

    val archive = out.resolve(tier.archiveFile)
    // No file name or time in the gzip header, so the archive is as reproducible as the database.
    archive.outputStream().use { file -> GZIPOutputStream(file).use { gz -> database.inputStream().use { it.copyTo(gz) } } }

    val manifest = Manifest(
        schemaVersion = SCHEMA_VERSION,
        file = tier.archiveFile,
        size = archive.fileSize(),
        sha256 = sha256(archive),
        databaseSize = database.fileSize(),
        databaseSha256 = sha256(database),
        contentSha256 = content,
        sourceCommit = sourceCommit,
        tier = tier.word,
        counts = Counts(db.series.size, db.series.values.sumOf { it.episodes.size }, db.movies.size, db.people.size, db.collections.size),
        license = LICENSE_ID,
        credit = CREDIT,
        tdmReservation = TDM_RESERVATION,
        sources = usedSources(db).let { used ->
            db.sources.filter { it.id in used }.sortedBy { it.id }.map { ManifestSource(it.id, it.name, it.license, it.url, it.attribution) }
        },
    )
    Files.writeString(out.resolve(tier.manifestFile), canonical(Manifest.serializer(), manifest))
    return manifest
}

fun sha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    path.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private val SCHEMA = """
    CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;

    CREATE TABLE genres (id TEXT PRIMARY KEY) WITHOUT ROWID;
    -- category is theme, mood, setting, time_period, style or content_note.
    CREATE TABLE tags (id TEXT PRIMARY KEY, category TEXT NOT NULL) WITHOUT ROWID;
    -- Tag names and descriptions: field is name or description.
    CREATE TABLE tag_texts (
        tag TEXT NOT NULL, field TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (tag, field, lang)
    ) WITHOUT ROWID;
    CREATE TABLE series (
        id TEXT PRIMARY KEY, original_language TEXT NOT NULL, type TEXT, status TEXT,
        first_aired TEXT, last_aired TEXT, year INTEGER, runtime_minutes INTEGER, homepage TEXT
    ) WITHOUT ROWID;
    CREATE TABLE movies (
        id TEXT PRIMARY KEY, original_language TEXT NOT NULL, year INTEGER, runtime_minutes INTEGER, homepage TEXT
    ) WITHOUT ROWID;
    -- Titles that belong together. kind is franchise, series or list. Names and overviews are in
    -- texts (fields name and overview), the Wikidata item and TMDB collection in external_ids.
    CREATE TABLE collections (id TEXT PRIMARY KEY, kind TEXT NOT NULL) WITHOUT ROWID;
    -- What each collection holds, in release order. type is movie, series or collection. A title the
    -- database doesn't have has no item_id, but a title, a date (a day, month or year) and outside ids.
    CREATE TABLE collection_items (
        collection_id TEXT NOT NULL, position INTEGER NOT NULL, item_id TEXT, type TEXT NOT NULL,
        title TEXT, released TEXT, wikidata TEXT, tmdb TEXT, imdb TEXT, tvdb TEXT,
        PRIMARY KEY (collection_id, position)
    ) WITHOUT ROWID;
    CREATE INDEX collection_items_by_item ON collection_items (item_id) WHERE item_id IS NOT NULL;
    -- Orders other than release order (story). item is a title's id, or the Wikidata item of one the
    -- database doesn't have, from this collection or one inside it.
    CREATE TABLE collection_orders (
        collection_id TEXT NOT NULL, ordering TEXT NOT NULL, position INTEGER NOT NULL, item TEXT NOT NULL,
        PRIMARY KEY (collection_id, ordering, position)
    ) WITHOUT ROWID;
    CREATE TABLE collection_order_names (
        collection_id TEXT NOT NULL, ordering TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (collection_id, ordering, lang)
    ) WITHOUT ROWID;
    -- gender is female, male or non_binary.
    CREATE TABLE people (
        id TEXT PRIMARY KEY, birth_date TEXT, death_date TEXT, birth_place TEXT, gender TEXT
    ) WITHOUT ROWID;
    -- Trailers on series and movies: site is youtube, key the site's id for the video.
    CREATE TABLE trailers (
        entity_id TEXT NOT NULL, position INTEGER NOT NULL, site TEXT NOT NULL, key TEXT NOT NULL,
        PRIMARY KEY (entity_id, position)
    ) WITHOUT ROWID;
    -- Pictures on Wikimedia Commons, linked and never copied: kind is poster or logo (series and
    -- movies) or photo (people), file the Commons file name without "File:", license as Commons
    -- names it (CC0, Public domain, CC BY 4.0, CC BY-SA 3.0...), and author whom to credit, if anyone.
    CREATE TABLE images (
        entity_id TEXT NOT NULL, position INTEGER NOT NULL, kind TEXT NOT NULL, file TEXT NOT NULL,
        license TEXT NOT NULL, author TEXT, width INTEGER, height INTEGER,
        PRIMARY KEY (entity_id, position)
    ) WITHOUT ROWID;
    -- kind, for specials only: special, film, webisode, recap, extended, behind_the_scenes or deleted_scenes.
    -- cut_of, for specials only: the episode this is another cut of (an extended version).
    CREATE TABLE episodes (
        id TEXT PRIMARY KEY, series_id TEXT NOT NULL, aired TEXT, runtime_minutes INTEGER, kind TEXT, cut_of TEXT
    ) WITHOUT ROWID;
    CREATE INDEX episodes_by_cut ON episodes (cut_of) WHERE cut_of IS NOT NULL;
    -- Specials that combine others (a webisode series as one video): its parts, in order.
    CREATE TABLE episode_parts (
        episode_id TEXT NOT NULL, position INTEGER NOT NULL, part_id TEXT NOT NULL,
        PRIMARY KEY (episode_id, position)
    ) WITHOUT ROWID;
    CREATE INDEX episodes_by_air_date ON episodes (series_id, aired);

    -- Localized text for any entry: field is title, overview, premise, tagline, name or biography.
    CREATE TABLE texts (
        entity_id TEXT NOT NULL, field TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (entity_id, field, lang)
    ) WITHOUT ROWID;
    -- Other titles of series and movies, and other names of people.
    CREATE TABLE aliases (
        entity_id TEXT NOT NULL, position INTEGER NOT NULL, lang TEXT NOT NULL, title TEXT NOT NULL,
        PRIMARY KEY (entity_id, position)
    ) WITHOUT ROWID;

    -- Ordered lists of plain values: kind is country, genre, network or studio (production companies).
    CREATE TABLE entity_values (
        entity_id TEXT NOT NULL, kind TEXT NOT NULL, position INTEGER NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (entity_id, kind, position)
    ) WITHOUT ROWID;
    -- Tags on series, episodes and movies. source is where the tag came from (null means a contributor),
    -- ai_generated is 1 when an AI suggested it from that source.
    CREATE TABLE entity_tags (
        entity_id TEXT NOT NULL, position INTEGER NOT NULL, tag TEXT NOT NULL, source TEXT, ai_generated INTEGER NOT NULL,
        PRIMARY KEY (entity_id, position)
    ) WITHOUT ROWID;
    CREATE INDEX entity_tags_by_tag ON entity_tags (tag);
    -- The sources data came from (data/sources.json), each entry's records in them, and where each value came from.
    CREATE TABLE sources (
        id TEXT PRIMARY KEY, name TEXT NOT NULL, license TEXT NOT NULL, url TEXT NOT NULL, attribution TEXT NOT NULL
    ) WITHOUT ROWID;
    CREATE TABLE entity_sources (
        entity_id TEXT NOT NULL, source TEXT NOT NULL, source_id TEXT NOT NULL, retrieved TEXT NOT NULL,
        PRIMARY KEY (entity_id, source, source_id)
    ) WITHOUT ROWID;
    CREATE TABLE provenance (
        entity_id TEXT NOT NULL, field TEXT NOT NULL, source TEXT NOT NULL, ai_generated INTEGER NOT NULL,
        PRIMARY KEY (entity_id, field)
    ) WITHOUT ROWID;
    CREATE TABLE locks (entity_id TEXT PRIMARY KEY, locked TEXT NOT NULL, reason TEXT NOT NULL) WITHOUT ROWID;
    CREATE TABLE content_ratings (
        entity_id TEXT NOT NULL, country TEXT NOT NULL, rating TEXT NOT NULL,
        PRIMARY KEY (entity_id, country)
    ) WITHOUT ROWID;
    CREATE TABLE external_ids (
        entity_id TEXT NOT NULL, source TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (entity_id, source)
    ) WITHOUT ROWID;
    CREATE INDEX external_ids_by_value ON external_ids (source, value);

    CREATE TABLE credits (
        entity_id TEXT NOT NULL, position INTEGER NOT NULL, person_id TEXT NOT NULL,
        role TEXT NOT NULL, character TEXT,
        PRIMARY KEY (entity_id, position)
    ) WITHOUT ROWID;
    CREATE INDEX credits_by_person ON credits (person_id);

    CREATE TABLE release_dates (
        movie_id TEXT NOT NULL, position INTEGER NOT NULL, country TEXT NOT NULL,
        date TEXT NOT NULL, type TEXT NOT NULL,
        PRIMARY KEY (movie_id, position)
    ) WITHOUT ROWID;

    -- type is aired, dvd, absolute, digital, tv, alternate, regional or fan. is_default marks the
    -- ordering Jellyfin's episode order of that type uses (never a fan cut).
    CREATE TABLE orderings (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, type TEXT NOT NULL, is_default INTEGER NOT NULL,
        version TEXT, replaces TEXT, released TEXT,
        PRIMARY KEY (series_id, ordering)
    ) WITHOUT ROWID;
    -- Who made each ordering: a name, or a person.
    CREATE TABLE ordering_makers (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, position INTEGER NOT NULL, name TEXT, person_id TEXT,
        PRIMARY KEY (series_id, ordering, position)
    ) WITHOUT ROWID;
    -- What each ordering is: field is name or description.
    CREATE TABLE ordering_texts (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, field TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (series_id, ordering, field, lang)
    ) WITHOUT ROWID;
    CREATE TABLE seasons (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, number INTEGER NOT NULL,
        PRIMARY KEY (series_id, ordering, number)
    ) WITHOUT ROWID;
    -- Season names and overviews: field is name or overview.
    CREATE TABLE season_texts (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, number INTEGER NOT NULL,
        field TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (series_id, ordering, number, field, lang)
    ) WITHOUT ROWID;
    -- type, in the aired ordering only: series_premiere, season_premiere, mid_season_finale,
    -- season_finale or series_finale, worked out from where the episode falls (EpisodeTypes.kt).
    CREATE TABLE episode_numbers (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, season INTEGER NOT NULL,
        number INTEGER NOT NULL, episode_id TEXT NOT NULL, type TEXT,
        PRIMARY KEY (series_id, ordering, season, number)
    ) WITHOUT ROWID;
    CREATE INDEX episode_numbers_by_episode ON episode_numbers (episode_id, ordering);
    CREATE TABLE special_placements (
        series_id TEXT NOT NULL, ordering TEXT NOT NULL, episode_id TEXT NOT NULL,
        airs_before_season INTEGER, airs_before_episode INTEGER, airs_after_season INTEGER,
        PRIMARY KEY (series_id, ordering, episode_id)
    ) WITHOUT ROWID;

    -- Home-video releases of series and movies, from contributors. format is uhd_bluray, bluray,
    -- bluray_3d, hd_dvd or dvd. regions and hdr are comma-separated lists (A,B or free, and
    -- dolby_vision,hdr10). runtime_minutes is the running time on these discs (a movie's cut, or a
    -- series' episodes in all). ordering is the series ordering the discs follow. rank orders an entry's
    -- editions best first (1 is the best there is) by resolution, then HDR, then audio, then format.
    CREATE TABLE editions (
        entity_id TEXT NOT NULL, edition TEXT NOT NULL, format TEXT NOT NULL, country TEXT, regions TEXT,
        released TEXT, resolution TEXT, hdr TEXT, audio_format TEXT, audio_channels TEXT, discs INTEGER,
        runtime_minutes INTEGER, ordering TEXT, rank INTEGER NOT NULL,
        PRIMARY KEY (entity_id, edition)
    ) WITHOUT ROWID;
    -- Which cut each edition holds: field is cut_name or cut_description.
    CREATE TABLE edition_texts (
        entity_id TEXT NOT NULL, edition TEXT NOT NULL, field TEXT NOT NULL, lang TEXT NOT NULL, value TEXT NOT NULL,
        PRIMARY KEY (entity_id, edition, field, lang)
    ) WITHOUT ROWID;

    -- Title search over series, movies and people: titles, aliases and names in every language.
    CREATE VIRTUAL TABLE search USING fts5 (
        entity_id UNINDEXED, lang UNINDEXED, text,
        tokenize = 'unicode61 remove_diacritics 2'
    );
""".trimIndent()

/**
 * Writes a database. [keep] says which languages' text goes in (core: [inCore]); the title search
 * keeps titles, aliases and names in every language, so a file named in its original language
 * still finds its entry.
 */
private class SqliteWriter(private val connection: Connection, private val keep: (String) -> Boolean) {
    private val statements = hashMapOf<String, PreparedStatement>()

    private fun insert(table: String, vararg values: Any?) {
        val statement = statements.getOrPut(table) {
            connection.prepareStatement("INSERT INTO $table VALUES (${values.joinToString(",") { "?" }})")
        }
        values.forEachIndexed { i, v -> statement.setObject(i + 1, v) }
        statement.executeUpdate()
    }

    fun write(db: Database) {
        connection.createStatement().use { statement ->
            SCHEMA.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { statement.execute(it) }
        }
        insert("meta", "credit", CREDIT)
        insert("meta", "license", LICENSE_ID)
        insert("meta", "schema_version", SCHEMA_VERSION.toString())
        insert("meta", "tdm_reservation", TDM_RESERVATION)

        db.genres.sortedBy { it.id }.forEach { genre ->
            insert("genres", genre.id)
            names(genre.id, "name", genre.name, null)
        }
        db.sources.sortedBy { it.id }.forEach { s -> insert("sources", s.id, s.name, s.license, s.url, s.attribution) }
        db.tags.sortedBy { it.id }.forEach { tag ->
            insert("tags", tag.id, tag.category.serialName())
            kept(tag.name).forEach { (lang, text) -> insert("tag_texts", tag.id, "name", lang, text) }
            kept(tag.description).forEach { (lang, text) -> insert("tag_texts", tag.id, "description", lang, text) }
        }
        db.series.values.sortedBy { it.id }.forEach(::series)
        db.movies.values.sortedBy { it.id }.forEach(::movie)
        collections(db)
        db.governance.locks.sortedBy { it.entry }.forEach { insert("locks", it.entry, it.locked, it.reason) }
        db.people.values.sortedBy { it.id }.forEach(::person)
        statements.values.forEach { it.close() }
    }

    private fun series(s: Series) {
        insert("series", s.id, s.originalLanguage, s.type?.let { SeriesType.serializer().descriptor.getElementName(it.ordinal) }, s.status?.name?.lowercase(), s.firstAired, s.lastAired, s.firstAired?.take(4)?.toInt(), s.runtimeMinutes, s.homepage)
        names(s.id, "title", s.title, s.originalLanguage)
        texts(s.id, "overview", s.overview)
        texts(s.id, "premise", s.premise)
        searchable(s.id, s.title, s.aliases)
        aliases(s.id, s.aliases)
        values(s.id, "country", s.countries)
        values(s.id, "genre", s.genres)
        values(s.id, "network", s.networks)
        values(s.id, "studio", s.studios)
        trailers(s.id, s.trailers)
        images(s.id, s.images)
        editions(s.id, s.editions)
        tags(s.id, s.tags)
        provenance(s.id, s.sources, s.provenance)
        common(s.id, s.contentRatings, s.externalIds, s.credits)

        s.episodes.sortedBy { it.id }.forEach { e ->
            insert("episodes", e.id, s.id, e.aired, e.runtimeMinutes, e.kind?.let { SpecialKind.serializer().descriptor.getElementName(it.ordinal) }, e.cutOf)
            e.parts.forEachIndexed { i, part -> insert("episode_parts", e.id, i, part) }
            names(e.id, "title", e.title, s.originalLanguage)
            texts(e.id, "overview", e.overview)
            tags(e.id, e.tags)
            provenance(e.id, e.sources, e.provenance)
            common(e.id, emptyMap(), e.externalIds, e.credits)
        }
        val aired = s.episodes.associate { it.id to it.aired }
        s.orderings.toSortedMap().forEach { (name, ordering) ->
            val types = if (ordering.type == OrderingType.AIRED) episodeTypes(ordering.seasons, aired, s.status == SeriesStatus.ENDED) else emptyMap()
            val ofType = s.orderings.values.count { it.type == ordering.type }
            val isDefault = ordering.type != OrderingType.FAN && (ordering.default || ofType == 1)
            insert("orderings", s.id, name, ordering.type.serialName(), if (isDefault) 1 else 0, ordering.version, ordering.replaces, ordering.released)
            ordering.madeBy.forEachIndexed { i, m -> insert("ordering_makers", s.id, name, i, m.name, m.person) }
            kept(ordering.name).forEach { (lang, text) -> insert("ordering_texts", s.id, name, "name", lang, text) }
            kept(ordering.description).forEach { (lang, text) -> insert("ordering_texts", s.id, name, "description", lang, text) }
            ordering.seasons.sortedBy { it.number }.forEach { season ->
                insert("seasons", s.id, name, season.number)
                kept(season.name).forEach { (lang, text) -> insert("season_texts", s.id, name, season.number, "name", lang, text) }
                kept(season.overview).forEach { (lang, text) -> insert("season_texts", s.id, name, season.number, "overview", lang, text) }
                season.episodes.forEachIndexed { i, id -> insert("episode_numbers", s.id, name, season.number, i + 1, id, types[id]?.wire) }
            }
            ordering.specials.toSortedMap().forEach { (id, p) ->
                insert("special_placements", s.id, name, id, p.airsBeforeSeason, p.airsBeforeEpisode, p.airsAfterSeason)
            }
        }
    }

    private fun movie(m: Movie) {
        // The year is the earliest release anywhere, which is what file names usually carry.
        val year = released(m)?.take(4)?.toInt()
        insert("movies", m.id, m.originalLanguage, year, m.runtimeMinutes, m.homepage)
        names(m.id, "title", m.title, m.originalLanguage)
        texts(m.id, "overview", m.overview)
        texts(m.id, "premise", m.premise)
        texts(m.id, "tagline", m.tagline)
        searchable(m.id, m.title, m.aliases)
        aliases(m.id, m.aliases)
        values(m.id, "country", m.countries)
        values(m.id, "genre", m.genres)
        values(m.id, "studio", m.studios)
        trailers(m.id, m.trailers)
        images(m.id, m.images)
        editions(m.id, m.editions)
        tags(m.id, m.tags)
        provenance(m.id, m.sources, m.provenance)
        m.releaseDates.forEachIndexed { i, r -> insert("release_dates", m.id, i, r.country, r.date, r.type.name.lowercase()) }
        common(m.id, m.contentRatings, m.externalIds, m.credits)
    }

    private fun collections(db: Database) {
        // A title listed by its outside ids that has since been added is that entry.
        val known = hashMapOf<Triple<TitleType, String, String>, String>()
        db.movies.values.forEach { m -> m.externalIds.forEach { (s, v) -> known[Triple(TitleType.MOVIE, s, v)] = m.id } }
        db.series.values.forEach { t -> t.externalIds.forEach { (s, v) -> known[Triple(TitleType.SERIES, s, v)] = t.id } }
        fun idOf(i: CollectionItem) = i.id ?: i.type?.let { type -> i.externalIds.toSortedMap().firstNotNullOfOrNull { (s, v) -> known[Triple(type, s, v)] } }
        fun date(i: CollectionItem, id: String?, seen: Set<String> = emptySet()): String? = when {
            id == null -> i.released
            id in db.movies -> released(db.movies.getValue(id))
            id in db.series -> db.series.getValue(id).firstAired
            id in seen -> null
            else -> db.collections[id]?.contains.orEmpty().mapNotNull { date(it, idOf(it), seen + id) }.minOrNull()
        }
        db.collections.values.sortedBy { it.id }.forEach { c ->
            insert("collections", c.id, wire(CollectionKind.serializer().descriptor, c.kind.ordinal))
            names(c.id, "name", c.name, null)
            texts(c.id, "overview", c.overview)
            c.externalIds.toSortedMap().forEach { (source, value) -> insert("external_ids", c.id, source, value) }
            provenance(c.id, c.sources, c.provenance)
            val items = c.contains.map { it to idOf(it) }.distinctBy { (i, id) -> id ?: i.key() }
                .sortedWith(compareBy({ (i, id) -> date(i, id) ?: "9999" }, { (i, id) -> id ?: i.key() }))
            items.forEachIndexed { position, (i, id) ->
                if (id != null) {
                    val type = when { isId(id, Kind.MOVIE) -> "movie"; isId(id, Kind.SERIES) -> "series"; else -> "collection" }
                    insert("collection_items", c.id, position, id, type, null, null, null, null, null, null)
                } else {
                    val title = i.title["en"] ?: i.title.toSortedMap().values.first()
                    val ids = i.externalIds
                    insert("collection_items", c.id, position, null, wire(TitleType.serializer().descriptor, i.type!!.ordinal), title, i.released, ids["wikidata"], ids["tmdb"], ids["imdb"], ids["tvdb"])
                }
            }
            c.orders.toSortedMap().forEach { (key, order) ->
                order.items.forEachIndexed { i, item ->
                    val now = known[Triple(TitleType.MOVIE, "wikidata", item)] ?: known[Triple(TitleType.SERIES, "wikidata", item)] ?: item
                    insert("collection_orders", c.id, key, i, now)
                }
                kept(order.name).forEach { (lang, text) -> insert("collection_order_names", c.id, key, lang, text) }
            }
        }
    }

    private fun person(p: Person) {
        insert("people", p.id, p.birthDate, p.deathDate, p.birthPlace, p.gender?.let { Gender.serializer().descriptor.getElementName(it.ordinal) })
        names(p.id, "name", p.name, null)
        texts(p.id, "biography", p.biography)
        images(p.id, p.images)
        val otherNames = p.otherNames.map { Alias(it.lang, it.name) }
        searchable(p.id, p.name, otherNames)
        aliases(p.id, otherNames)
        provenance(p.id, p.sources, p.provenance)
        common(p.id, emptyMap(), p.externalIds, emptyList())
    }

    private fun common(id: String, ratings: Map<String, String>, externalIds: Map<String, String>, credits: List<Credit>) {
        ratings.toSortedMap().forEach { (country, rating) -> insert("content_ratings", id, country, rating) }
        externalIds.toSortedMap().forEach { (source, value) -> insert("external_ids", id, source, value) }
        credits.forEachIndexed { i, c -> insert("credits", id, i, c.person, c.role.name.lowercase(), c.character) }
    }

    /** Titles and names kept in a language this database otherwise leaves out ([names]): "<id> <field>.<lang>". */
    private val fallbacks = hashSetOf<String>()

    private fun written(id: String, field: String) = "$id $field" in fallbacks

    /** [text] in the languages this database keeps, in order. */
    private fun kept(text: Map<String, String>) = text.filterKeys(keep).toSortedMap()

    private fun texts(id: String, field: String, text: Map<String, String>) {
        kept(text).forEach { (lang, value) -> insert("texts", id, field, lang, value) }
    }

    /**
     * A title or name: in the languages kept, and when none of them has one, in [original] (else the
     * first language there is), so nothing is left without a name.
     */
    private fun names(id: String, field: String, text: Map<String, String>, original: String?) {
        val kept = kept(text).ifEmpty {
            val lang = original?.takeIf { it in text } ?: text.keys.minOrNull()
            lang?.also { fallbacks += "$id $field.$it" }?.let { sortedMapOf(it to text.getValue(it)) } ?: sortedMapOf()
        }
        kept.forEach { (lang, value) -> insert("texts", id, field, lang, value) }
    }

    private fun aliases(id: String, aliases: List<Alias>) {
        aliases.filter { keep(it.lang) }.forEachIndexed { i, a -> insert("aliases", id, i, a.lang, a.title) }
    }

    private fun trailers(id: String, trailers: List<Trailer>) {
        trailers.forEachIndexed { i, t -> insert("trailers", id, i, VideoSite.serializer().descriptor.getElementName(t.site.ordinal), t.key) }
    }

    private fun images(id: String, images: List<Image>) {
        images.forEachIndexed { i, img ->
            insert("images", id, i, ImageKind.serializer().descriptor.getElementName(img.kind.ordinal), img.file, img.license, img.author, img.width, img.height)
        }
    }

    private fun editions(id: String, editions: Map<String, Edition>) {
        val ranks = rankEditions(editions)
        editions.toSortedMap().forEach { (key, e) ->
            insert(
                "editions", id, key, wire(DiscFormat.serializer().descriptor, e.format.ordinal), e.country,
                e.regions.joinToString(",").ifEmpty { null }, e.released,
                e.resolution?.let { wire(Resolution.serializer().descriptor, it.ordinal) },
                e.hdr.sorted().joinToString(",") { wire(HdrFormat.serializer().descriptor, it.ordinal) }.ifEmpty { null },
                e.audio?.let { wire(AudioFormat.serializer().descriptor, it.format.ordinal) }, e.audio?.channels, e.discs, e.runtimeMinutes, e.ordering, ranks.getValue(key),
            )
            kept(e.cutName).forEach { (lang, text) -> insert("edition_texts", id, key, "cut_name", lang, text) }
            kept(e.cutDescription).forEach { (lang, text) -> insert("edition_texts", id, key, "cut_description", lang, text) }
        }
    }

    private fun wire(descriptor: kotlinx.serialization.descriptors.SerialDescriptor, ordinal: Int) = descriptor.getElementName(ordinal)

    private fun values(id: String, kind: String, values: List<String>) {
        values.forEachIndexed { i, v -> insert("entity_values", id, kind, i, v) }
    }

    private fun provenance(id: String, sources: List<EntrySource>, provenance: Map<String, Provenance>) {
        sources.sortedWith(compareBy({ it.source }, { it.id })).forEach { insert("entity_sources", id, it.source, it.id, it.retrieved) }
        provenance.toSortedMap().filterKeys { field -> textLanguage(field)?.let(keep) ?: true }
            .forEach { (field, p) -> insert("provenance", id, field, p.source, if (p.aiGenerated) 1 else 0) }
        // A title or name kept in another language because none was in a kept one ([names]) keeps its provenance too.
        provenance.filterKeys { field -> textLanguage(field)?.let { !keep(it) } == true && field.substringBefore('.') in setOf("title", "name") }
            .filterKeys { field -> written(id, field) }
            .toSortedMap().forEach { (field, p) -> insert("provenance", id, field, p.source, if (p.aiGenerated) 1 else 0) }
    }

    private fun tags(id: String, tags: List<TagRef>) {
        tags.forEachIndexed { i, t -> insert("entity_tags", id, i, t.tag, t.source, if (t.aiGenerated) 1 else 0) }
    }

    private fun searchable(id: String, titles: Map<String, String>, aliases: List<Alias>) {
        titles.toSortedMap().forEach { (lang, text) -> insert("search", id, lang, text) }
        aliases.forEach { insert("search", id, it.lang, it.title) }
    }
}

/**
 * Each edition's place, best first (1 is the best there is): by resolution, then the best HDR
 * format, then the best audio, then the format; ties by key. Unknowns count as worst.
 */
internal fun rankEditions(editions: Map<String, Edition>): Map<String, Int> {
    val worst = Int.MAX_VALUE
    val order = compareBy<Map.Entry<String, Edition>>(
        { it.value.resolution?.ordinal ?: worst },
        { it.value.hdr.minOfOrNull { h -> h.ordinal } ?: worst },
        { it.value.audio?.format?.ordinal ?: worst },
        { it.value.format.ordinal },
        { it.key },
    )
    return editions.entries.sortedWith(order).mapIndexed { i, e -> e.key to i + 1 }.toMap()
}

/** The text fields whose provenance is kept per language (`overview.fr`). */
private val TEXT_FIELDS = setOf("title", "overview", "premise", "tagline", "name", "biography")

/** The language of a text's provenance field (`overview.fr` gives `fr`), or null for any other field. */
internal fun textLanguage(field: String): String? =
    field.substringBefore('.').takeIf { it in TEXT_FIELDS && '.' in field }?.let { field.substringAfter('.') }
