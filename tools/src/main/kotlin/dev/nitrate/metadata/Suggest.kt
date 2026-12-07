package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.writeText

// Choosing what to import next: TV series on Wikidata, ranked by how many Wikipedia editions have
// an article on them (a fair sign of how widely known a show is), sorted by kind from their
// Wikidata genres, and leaving out what's already in data/. Everything comes from Wikidata, so a
// list can be checked and regenerated.

/** How a series is sorted for importing, from its genres. */
enum class SeriesGroup(val file: String, val description: String) {
    FOCUS("scripted-focus.txt", "scripted drama, science fiction, action and adventure (and crime, thriller, fantasy, mystery, horror, war, western)"),
    SCRIPTED("scripted-other.txt", "other scripted series: comedy, animation, children's, soaps"),
    REALITY("reality-major.txt", "reality and competition series"),
    OTHER("unscripted-other.txt", "game, talk, news, documentary, variety and sports shows"),
    UNKNOWN("unclassified.txt", "series with no genre on Wikidata"),
}

private val FOCUS_WORDS = listOf(
    "drama", "science fiction", "sci-fi", "action", "adventure", "crime", "thriller", "fantasy", "mystery", "superhero",
    "war", "western", "horror", "spy", "espionage", "police", "detective", "legal", "medical", "political", "historical",
    "period", "dystopian", "space opera", "cyberpunk", "supernatural", "post-apocalyptic", "heist", "procedural", "suspense",
)
private val SCRIPTED_WORDS = listOf("comedy", "sitcom", "animated", "animation", "anime", "cartoon", "children", "soap opera", "telenovela", "musical", "romance", "teen", "family", "satire", "parody")
private val KIDS_AND_SITCOM_WORDS = listOf("children", "preschool", "educational", "sitcom", "kids")
private val REALITY_WORDS = listOf("reality", "competition", "dating")
private val OTHER_WORDS = listOf("game show", "quiz", "talk show", "chat show", "news", "documentary", "docuseries", "variety", "sports", "award", "talent show", "cooking", "makeover", "stand-up", "late-night", "magazine")

private fun Collection<String>.mentions(words: List<String>) = any { label -> words.any { word -> Regex("(^|[^a-z])${Regex.escape(word)}").containsMatchIn(label) } }

/** The group for a series with these (lower-case, English) genre labels. Reality and other unscripted shows win over the words they share with scripted ones ("reality drama"). */
internal fun seriesGroup(genres: Collection<String>): SeriesGroup = when {
    genres.isEmpty() -> SeriesGroup.UNKNOWN
    genres.mentions(REALITY_WORDS) -> SeriesGroup.REALITY
    genres.mentions(OTHER_WORDS) && !genres.mentions(FOCUS_WORDS + SCRIPTED_WORDS) -> SeriesGroup.OTHER
    // Children's shows and sitcoms often also say "adventure" or "fantasy": they aren't the focus.
    genres.mentions(KIDS_AND_SITCOM_WORDS) -> SeriesGroup.SCRIPTED
    genres.mentions(FOCUS_WORDS) -> SeriesGroup.FOCUS
    genres.mentions(SCRIPTED_WORDS) -> SeriesGroup.SCRIPTED
    else -> SeriesGroup.UNKNOWN
}

private val DOCUMENTARY_WORDS = listOf("documentary", "docuseries", "nature program", "nature documentary", "true crime")
private val TALK_WORDS = listOf("talk show", "chat show", "late-night")
private val GAME_WORDS = listOf("game show", "quiz", "panel game")
private val NEWS_WORDS = listOf("news")

/** Miniseries on Wikidata (instance of). */
internal val MINISERIES_CLASSES = setOf("Q1259759")

/**
 * What kind of show a series is, from its Wikidata classes ([instanceOf]) and its (lower-case,
 * English) genre labels; null when they don't say. Unscripted kinds win over the words they share
 * with scripted ones (a "reality drama" is reality).
 */
internal fun seriesType(instanceOf: Collection<String>, genres: Collection<String>): SeriesType? = when {
    genres.mentions(REALITY_WORDS) -> SeriesType.REALITY
    genres.mentions(GAME_WORDS) -> SeriesType.GAME_SHOW
    genres.mentions(TALK_WORDS) -> SeriesType.TALK_SHOW
    genres.mentions(NEWS_WORDS) && !genres.mentions(FOCUS_WORDS + SCRIPTED_WORDS) -> SeriesType.NEWS
    genres.mentions(DOCUMENTARY_WORDS) -> SeriesType.DOCUMENTARY
    instanceOf.any { it in MINISERIES_CLASSES } -> SeriesType.MINISERIES
    genres.mentions(FOCUS_WORDS + SCRIPTED_WORDS) -> SeriesType.SCRIPTED
    else -> null
}

/** TV series on Wikidata (instance of): series, miniseries, animated and anime series. */
internal val SERIES_CLASSES = listOf("Q5398426", "Q1259759", "Q581714", "Q63952888", "Q117467246", "Q526877")

/** A series worth importing: its item, name, genres and number of Wikipedia editions. */
class Candidate(val item: String, val name: String, val genres: List<String>, val editions: Int, val group: SeriesGroup)

/**
 * The [limit] best-known TV series with an English Wikipedia article, by number of Wikipedia
 * editions, that aren't in data/ yet.
 */
fun suggestSeries(root: Path, limit: Int, http: Http = Http()): List<Candidate> {
    val have = validate(root).database.series.values.mapNotNull { it.externalIds[WIKIDATA] }.toSet()
    val wikidata = Wikidata(http, listOf("en"))
    // Series, miniseries, animated and anime series, by number of sitelinks (counted exactly below:
    // Wikipedia editions only, from each item).
    val sparql = """
        SELECT DISTINCT ?item ?links WHERE {
          VALUES ?class { ${SERIES_CLASSES.joinToString(" ") { "wd:$it" }} }
          ?item wdt:P31 ?class ; wikibase:sitelinks ?links .
          FILTER(?links >= 15)
          ?en schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> .
        } ORDER BY DESC(?links) LIMIT ${limit * 2 + have.size}
    """.trimIndent()
    val ranked = wikidata.query(sparql).filter { it !in have }
    val entities = wikidata.entities(ranked)
    wikidata.entities(entities.values.flatMap { it.items("P136") })
    return ranked.mapNotNull { item ->
        val e = entities[item] ?: return@mapNotNull null
        val genres = e.items("P136").mapNotNull { wikidata.entity(it)?.labels?.get("en")?.lowercase() }.distinct()
        Candidate(item, e.label() ?: item, genres, e.sitelinks.keys.count { it.endsWith("wiki") && it != "commonswiki" && it != "specieswiki" }, seriesGroup(genres))
    }.sortedByDescending { it.editions }.take(limit)
}

/** Writes one import list per group into [dir], best known first, each line explaining itself. */
fun writeSuggestions(dir: Path, candidates: List<Candidate>): Map<SeriesGroup, Int> {
    val counts = mutableMapOf<SeriesGroup, Int>()
    SeriesGroup.entries.forEach { group ->
        val inGroup = candidates.filter { it.group == group }
        counts[group] = inGroup.size
        val lines = inGroup.joinToString("") { c ->
            "series ${c.item.padEnd(11)} # ${c.name.replace('\n', ' ')} (${c.editions} Wikipedias; ${c.genres.joinToString().ifEmpty { "no genre" }})\n"
        }
        dir.resolve(group.file).writeText(
            "# ${group.description.replaceFirstChar { it.uppercase() }}, best known first.\n" +
                "# Made by `nmdb suggest-series` from Wikidata; remove lines you don't want, then `nmdb import list` this file.\n" + lines,
        )
    }
    return counts
}
