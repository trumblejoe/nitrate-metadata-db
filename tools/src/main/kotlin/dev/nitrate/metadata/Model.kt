package dev.nitrate.metadata

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// The data files, as documented in docs/data-format.md. Field names are snake_case in JSON (see Json.kt).
// Every map is written with its keys sorted, so a file has exactly one canonical form.

/** Text per language, keyed by language tag (`en`, `pt-BR`, `zh-Hant`). */
typealias Localized = @Serializable(SortedMapSerializer::class) Map<String, String>

/** A map from a string key, written with its keys sorted. */
typealias SortedMap<V> = @Serializable(SortedMapSerializer::class) Map<String, V>

@Serializable
data class Series(
    val id: String,
    val title: Localized,
    val originalLanguage: String,
    val aliases: List<Alias> = emptyList(),
    /** About the series: an encyclopedia's account (who made it, who stars, what it's based on, what it's about). */
    val overview: Localized = emptyMap(),
    /** The story's setup, the way a details page introduces it: who, where, what's at stake. No cast, no production. */
    val premise: Localized = emptyMap(),
    val type: SeriesType? = null,
    val status: SeriesStatus? = null,
    val firstAired: String? = null,
    val lastAired: String? = null,
    val countries: List<String> = emptyList(),
    val networks: List<String> = emptyList(),
    /** Production companies. */
    val studios: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val tags: List<TagRef> = emptyList(),
    val runtimeMinutes: Int? = null,
    /** The official website: an http(s) address, the only kind of link entries may hold. */
    val homepage: String? = null,
    val trailers: List<Trailer> = emptyList(),
    /** Freely licensed pictures on Wikimedia Commons (poster, logo): linked, never copied. */
    val images: List<Image> = emptyList(),
    /** Rating per country (ISO 3166-1 alpha-2), e.g. `US` → `TV-MA`. */
    val contentRatings: SortedMap<String> = emptyMap(),
    val externalIds: SortedMap<String> = emptyMap(),
    val credits: List<Credit> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    /** Keyed by a short name chosen for the series ([ORDERING_KEY]); one of type `aired` is required once there are episodes. */
    val orderings: SortedMap<Ordering> = emptyMap(),
    /** Home-video releases (Blu-ray, DVD), keyed like orderings ([ORDERING_KEY]). Contributors' only: imports never add them. */
    val editions: SortedMap<Edition> = emptyMap(),
    val sources: List<EntrySource> = emptyList(),
    val provenance: SortedMap<Provenance> = emptyMap(),
)

/** What kind of show it is. */
@Serializable
enum class SeriesType {
    @SerialName("scripted") SCRIPTED,
    @SerialName("miniseries") MINISERIES,
    @SerialName("reality") REALITY,
    @SerialName("documentary") DOCUMENTARY,
    @SerialName("talk_show") TALK_SHOW,
    @SerialName("news") NEWS,
    @SerialName("game_show") GAME_SHOW,
}

@Serializable
enum class SeriesStatus {
    @SerialName("continuing") CONTINUING,
    @SerialName("ended") ENDED,
    @SerialName("upcoming") UPCOMING,
}

@Serializable
data class Episode(
    val id: String,
    val title: Localized = emptyMap(),
    val overview: Localized = emptyMap(),
    val aired: String? = null,
    val runtimeMinutes: Int? = null,
    /** Specials only (season 0): what kind of special it is, so apps can tell story from bonus material. */
    val kind: SpecialKind? = null,
    /**
     * Specials only: the specials this one combines, in order (a webisode series as one video, its
     * installments listed apart too), so a file of either kind finds its match.
     */
    val parts: List<String> = emptyList(),
    /**
     * Specials only: the episode this is another cut of (an extended or uncut version), so apps can
     * offer it from that episode. The episode may be a regular one or another special.
     */
    val cutOf: String? = null,
    val tags: List<TagRef> = emptyList(),
    val externalIds: SortedMap<String> = emptyMap(),
    val credits: List<Credit> = emptyList(),
    val sources: List<EntrySource> = emptyList(),
    val provenance: SortedMap<Provenance> = emptyMap(),
)

/** What kind of special an episode in season 0 is. */
@Serializable
enum class SpecialKind(val bonus: Boolean) {
    /** A special episode of the story: a holiday special, a pilot miniseries, a reunion. */
    @SerialName("special") SPECIAL(false),
    /** A feature-length film of the series. */
    @SerialName("film") FILM(false),
    /** A short made for the web or between seasons (webisodes, minisodes, shorts). */
    @SerialName("webisode") WEBISODE(false),
    /** A recap or clip show. */
    @SerialName("recap") RECAP(true),
    /** A longer cut of an episode. */
    @SerialName("extended") EXTENDED(false),
    /** A making-of, documentary or featurette about the series. */
    @SerialName("behind_the_scenes") BEHIND_THE_SCENES(true),
    @SerialName("deleted_scenes") DELETED_SCENES(true),
}

/**
 * One way of numbering the episodes: they are numbered by their position in each season's list.
 * An ordering can also be a different cut of the show, with episodes of its own (a streaming
 * re-edit of the broadcast episodes, a fan edit), sharing the rest with other orderings.
 * Orderings are keyed by a short name chosen for the series (`aired`, `netflix`, `fan-condensed`).
 */
@Serializable
data class Ordering(
    val type: OrderingType,
    /** What this ordering is, e.g. "Netflix version (re-cut)". */
    val name: Localized = emptyMap(),
    /** More about it: where it comes from, what differs. */
    val description: Localized = emptyMap(),
    /** Who made it: a broadcaster, a streaming service, a fan editor. */
    val madeBy: List<Maker> = emptyList(),
    /** Its version, for a cut released more than once ("2.0"). */
    val version: String? = null,
    /** The key of the earlier ordering this one replaces (a fan cut's previous version). */
    val replaces: String? = null,
    /** When it was released: 2017-12-20, 2017-12 or 2017. */
    val released: String? = null,
    /**
     * Whether this is the one Jellyfin uses for its type, when the series has several of a type
     * (several streaming versions, say). Never for fan cuts, which are chosen per series.
     */
    val default: Boolean = false,
    val seasons: List<Season>,
    /** Where season 0's specials fall among the regular episodes, keyed by episode id. */
    val specials: SortedMap<SpecialPlacement> = emptyMap(),
)

/** What kind of ordering it is; all but `fan` are the names Jellyfin's episode-order setting uses. */
@Serializable
enum class OrderingType {
    /** The order episodes were first released in. Every series with episodes has one. */
    @SerialName("aired") AIRED,
    @SerialName("dvd") DVD,
    @SerialName("absolute") ABSOLUTE,
    /** A streaming service's version. */
    @SerialName("digital") DIGITAL,
    /** A broadcaster's version. */
    @SerialName("tv") TV,
    @SerialName("alternate") ALTERNATE,
    @SerialName("regional") REGIONAL,
    /** A fan edit: made by fans, never the default for a type. */
    @SerialName("fan") FAN,
}

/** Who made an ordering: a company or group by name, or a person in `data/people`. */
@Serializable
data class Maker(
    val name: String? = null,
    val person: String? = null,
)

@Serializable
data class Season(
    val number: Int,
    val name: Localized = emptyMap(),
    val overview: Localized = emptyMap(),
    /** Episode ids: the first is episode 1. */
    val episodes: List<String>,
)

/** Mirrors Jellyfin's AirsBeforeSeasonNumber, AirsBeforeEpisodeNumber and AirsAfterSeasonNumber. */
@Serializable
data class SpecialPlacement(
    val airsBeforeSeason: Int? = null,
    val airsBeforeEpisode: Int? = null,
    val airsAfterSeason: Int? = null,
)

@Serializable
data class Movie(
    val id: String,
    val title: Localized,
    val originalLanguage: String,
    val aliases: List<Alias> = emptyList(),
    /** About the movie: an encyclopedia's account (who made it, who stars, what it's based on, what it's about). */
    val overview: Localized = emptyMap(),
    /** The story's setup, the way a details page introduces it: who, where, what's at stake. No cast, no production. */
    val premise: Localized = emptyMap(),
    val tagline: Localized = emptyMap(),
    val releaseDates: List<ReleaseDate> = emptyList(),
    val runtimeMinutes: Int? = null,
    val countries: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val tags: List<TagRef> = emptyList(),
    val homepage: String? = null,
    val trailers: List<Trailer> = emptyList(),
    /** Freely licensed pictures on Wikimedia Commons (poster, logo): linked, never copied. */
    val images: List<Image> = emptyList(),
    val contentRatings: SortedMap<String> = emptyMap(),
    val externalIds: SortedMap<String> = emptyMap(),
    val credits: List<Credit> = emptyList(),
    /** Home-video releases (Blu-ray, DVD), keyed like orderings ([ORDERING_KEY]). Contributors' only: imports never add them. */
    val editions: SortedMap<Edition> = emptyMap(),
    val sources: List<EntrySource> = emptyList(),
    val provenance: SortedMap<Provenance> = emptyMap(),
)

/**
 * One home-video release of a show or movie: what is on the discs, so people can find the best
 * version there is. Facts only (no reviews, prices, cover art or barcodes), filled in by contributors.
 */
@Serializable
data class Edition(
    val format: DiscFormat,
    /** Where it was released (ISO 3166-1 alpha-2). */
    val country: String? = null,
    /** Disc regions it plays in: A, B, C for Blu-ray, 1 to 8 for DVD, or `free` alone. */
    val regions: List<String> = emptyList(),
    /** When it came out: 2017-12-20, 2017-12 or 2017. */
    val released: String? = null,
    val resolution: Resolution? = null,
    val hdr: List<HdrFormat> = emptyList(),
    /** Its best audio track. */
    val audio: EditionAudio? = null,
    val discs: Int? = null,
    /** How long the feature is on these discs (a movie's cut; a series' episodes in all), when it differs from the entry's own. */
    val runtimeMinutes: Int? = null,
    /** Which cut it holds ("Director's Cut", "Extended Edition"); not set for the cut first released. */
    val cutName: Localized = emptyMap(),
    /** What differs in that cut. */
    val cutDescription: Localized = emptyMap(),
    /** Series only: the key of the ordering its discs follow (`dvd`, `aired`). */
    val ordering: String? = null,
)

@Serializable
enum class DiscFormat {
    @SerialName("uhd_bluray") UHD_BLURAY,
    @SerialName("bluray") BLURAY,
    @SerialName("bluray_3d") BLURAY_3D,
    @SerialName("hd_dvd") HD_DVD,
    @SerialName("dvd") DVD,
}

/** Best first. */
@Serializable
enum class Resolution(val lines: Int) {
    @SerialName("2160p") P2160(2160),
    @SerialName("1080p") P1080(1080),
    @SerialName("1080i") I1080(1080),
    @SerialName("720p") P720(720),
    @SerialName("576p") P576(576),
    @SerialName("576i") I576(576),
    @SerialName("480p") P480(480),
    @SerialName("480i") I480(480),
}

/** Best first. */
@Serializable
enum class HdrFormat {
    @SerialName("dolby_vision") DOLBY_VISION,
    @SerialName("hdr10_plus") HDR10_PLUS,
    @SerialName("hdr10") HDR10,
    @SerialName("hlg") HLG,
}

@Serializable
data class EditionAudio(
    val format: AudioFormat,
    /** Speaker layout: 2.0, 5.1, 7.1, or with height speakers 7.1.4. */
    val channels: String? = null,
)

/** Best first. */
@Serializable
enum class AudioFormat {
    @SerialName("dolby_atmos") DOLBY_ATMOS,
    @SerialName("dts_x") DTS_X,
    @SerialName("dolby_truehd") DOLBY_TRUEHD,
    @SerialName("dts_hd_ma") DTS_HD_MA,
    @SerialName("lpcm") LPCM,
    @SerialName("dolby_digital_plus") DOLBY_DIGITAL_PLUS,
    @SerialName("dts") DTS,
    @SerialName("dolby_digital") DOLBY_DIGITAL,
    @SerialName("mpeg") MPEG,
}

/** A trailer: a video on a site, by the site's own id for it (never a link). */
@Serializable
data class Trailer(
    val site: VideoSite,
    val key: String,
)

@Serializable
enum class VideoSite {
    @SerialName("youtube") YOUTUBE,
}

/**
 * A picture on Wikimedia Commons, by its file name there (without `File:`). The database links to
 * it and never holds the picture; [license] and [author] are what its Commons page states, so
 * whoever shows it can credit it as the license asks.
 */
@Serializable
data class Image(
    val kind: ImageKind,
    val file: String,
    /** As Commons names it, from [ALLOWED_IMAGE_LICENSES]: `CC BY-SA 4.0`, `CC0`, `Public domain`. */
    val license: String,
    /** Whom to credit, in plain text; left out when Commons names nobody (public domain). */
    val author: String? = null,
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
enum class ImageKind {
    @SerialName("poster") POSTER,
    @SerialName("logo") LOGO,
    @SerialName("photo") PHOTO,
}

@Serializable
data class ReleaseDate(
    val country: String,
    val date: String,
    val type: ReleaseType,
)

@Serializable
enum class ReleaseType {
    @SerialName("premiere") PREMIERE,
    @SerialName("theatrical") THEATRICAL,
    @SerialName("digital") DIGITAL,
    @SerialName("physical") PHYSICAL,
    @SerialName("tv") TV,
}

@Serializable
data class Person(
    val id: String,
    /** The name as written in each language or script. */
    val name: Localized,
    /** Other names the person is known by: birth names, stage names, other spellings. */
    val otherNames: List<OtherName> = emptyList(),
    val gender: Gender? = null,
    val birthDate: String? = null,
    val deathDate: String? = null,
    val birthPlace: String? = null,
    val biography: Localized = emptyMap(),
    /** Freely licensed photos on Wikimedia Commons: linked, never copied. */
    val images: List<Image> = emptyList(),
    val externalIds: SortedMap<String> = emptyMap(),
    val sources: List<EntrySource> = emptyList(),
    val provenance: SortedMap<Provenance> = emptyMap(),
)

@Serializable
data class OtherName(
    val lang: String,
    val name: String,
)

/** As the person identifies; trans women are women and trans men men. Left out when unknown or anything else. */
@Serializable
enum class Gender {
    @SerialName("female") FEMALE,
    @SerialName("male") MALE,
    @SerialName("non_binary") NON_BINARY,
}

@Serializable
data class Alias(
    val lang: String,
    val title: String,
)

/** Cast are listed in billing order. */
@Serializable
data class Credit(
    val person: String,
    val role: Role,
    /** For actors and guest stars. */
    val character: String? = null,
)

/** The video roles Jellyfin knows (PersonKind). */
@Serializable
enum class Role {
    @SerialName("actor") ACTOR,
    @SerialName("guest_star") GUEST_STAR,
    @SerialName("director") DIRECTOR,
    @SerialName("writer") WRITER,
    @SerialName("producer") PRODUCER,
    @SerialName("creator") CREATOR,
    @SerialName("composer") COMPOSER,
    @SerialName("editor") EDITOR,
}

@Serializable
data class Genre(
    val id: String,
    val name: Localized,
)

/**
 * A source data may come from, listed in `data/sources.json`: only openly licensed ones whose
 * license lets their data into a CC BY-SA database.
 */
@Serializable
data class Source(
    /** How entries name it, e.g. `wikidata`. With [languageEditions], entries add the edition: `wikipedia:en`. */
    val id: String,
    val name: String,
    /** SPDX id of the license, e.g. `CC0-1.0` or `CC-BY-SA-4.0`. */
    val license: String,
    val url: String,
    /** Where the terms were read, and when they were last checked. */
    val termsUrl: String,
    val termsChecked: String,
    /** The credit to give when its data is used. */
    val attribution: String,
    /** Whether it has editions per language (Wikipedia), named after a colon. */
    val languageEditions: Boolean = false,
)

/** An entry's record in a source: which source, its id there (an item, an article title), and when it was read. */
@Serializable
data class EntrySource(
    val source: String,
    val id: String,
    val retrieved: String,
)

/**
 * Where one value came from, keyed by the field (`first_aired`, `genres`) or, for text and maps,
 * the field and key (`overview.en`, `external_ids.imdb`). A value without one was added by a contributor.
 */
@Serializable
data class Provenance(
    /** A source the entry lists in its `sources`. */
    val source: String,
    /** Written, condensed or translated by an AI from [source]; only for overviews, premises, taglines and biographies. */
    val aiGenerated: Boolean = false,
)

/** A tag from `data/tags.json`: what a show or movie is about, its mood, setting or content notes. */
@Serializable
data class Tag(
    val id: String,
    val category: TagCategory,
    val name: Localized,
    /** When to use it, so contributors (and the AI suggesting tags) apply it the same way. */
    val description: Localized = emptyMap(),
)

@Serializable
enum class TagCategory {
    /** What it's about: heist, time travel, found family. */
    @SerialName("theme") THEME,
    /** How it feels: tense, cozy, bleak. */
    @SerialName("mood") MOOD,
    /** Where it takes place: space, a small town, a hospital. */
    @SerialName("setting") SETTING,
    /** When it takes place: the 1980s, the future. */
    @SerialName("time_period") TIME_PERIOD,
    /** How it's made: anthology, mockumentary, black and white. */
    @SerialName("style") STYLE,
    /** Things viewers may want to know beforehand: flashing lights, graphic violence. */
    @SerialName("content_note") CONTENT_NOTE,
}

/** A tag on an entry, and where it came from. */
@Serializable
data class TagRef(
    val tag: String,
    /**
     * The source the tag is based on, e.g. `tvmaze`, `wikidata` or `wikipedia:en`.
     * Left out when a contributor added it from their own knowledge of the work.
     */
    val source: String? = null,
    /** Suggested by an AI from [source], rather than chosen by a person. */
    val aiGenerated: Boolean = false,
)

/** An ordering's key: lower case words joined by hyphens, e.g. `netflix` or `fan-condensed-v2`. */
val ORDERING_KEY = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

class SortedMapSerializer<K : Comparable<K>, V>(
    keySerializer: KSerializer<K>,
    valueSerializer: KSerializer<V>,
) : KSerializer<Map<K, V>> {
    private val delegate = MapSerializer(keySerializer, valueSerializer)
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Map<K, V>) = delegate.serialize(encoder, value.toSortedMap())
    override fun deserialize(decoder: Decoder): Map<K, V> = delegate.deserialize(decoder)
}

/**
 * Titles that belong together: a franchise, a film series, or a list. A record of its own, naming
 * what's in it; films and series say nothing about collections, so one can be in several without
 * its own file changing. `data/collections/`.
 */
@Serializable
data class TitleCollection(
    val id: String,
    val kind: CollectionKind,
    val name: Localized,
    val overview: Localized = emptyMap(),
    /**
     * Films, series and other collections. A title of a collection inside this one is left to that
     * one ("The Skywalker Saga" inside "Star Wars"). In no order that means anything: release order
     * is worked out from the titles' dates, and any other is in [orders].
     */
    val contains: List<CollectionItem>,
    /** What imports must not put back: ids, or Wikidata items (of titles not in the database). */
    val excluded: List<String> = emptyList(),
    /** Orders other than release order, by key: `story`, or a name such as `machete`. */
    val orders: SortedMap<CollectionOrder> = emptyMap(),
    /** `wikidata`, and `tmdb` (the TMDB collection, for media servers' box sets). */
    val externalIds: SortedMap<String> = emptyMap(),
    val sources: List<EntrySource> = emptyList(),
    val provenance: SortedMap<Provenance> = emptyMap(),
)

@Serializable
enum class CollectionKind {
    /** Everything made of one story or world, films and series together (Star Wars). */
    @SerialName("franchise") FRANCHISE,
    /** Films (or series) that follow one another (The Dark Knight trilogy). */
    @SerialName("series") SERIES,
    /** Titles put together for another reason: a studio's films, or a critics' poll. */
    @SerialName("list") LIST,
}

/**
 * One thing in a collection: an [id] (a film, series or other collection here), or a title the
 * database doesn't have yet, by [type], [title] and an outside id.
 */
@Serializable
data class CollectionItem(
    val id: String? = null,
    val type: TitleType? = null,
    val title: Localized = emptyMap(),
    /** A day, month or year. */
    val released: String? = null,
    val externalIds: SortedMap<String> = emptyMap(),
    /** Where it came from; left out for what contributors add, which imports never take out. */
    val source: String? = null,
)

@Serializable
enum class TitleType {
    @SerialName("movie") MOVIE,
    @SerialName("series") SERIES,
}

@Serializable
data class CollectionOrder(
    val name: Localized = emptyMap(),
    /** Ids of titles in the collection or the ones inside it, or the Wikidata items of titles not in the database. */
    val items: List<String>,
)
