package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

private val USAGE = """Nitrate Metadata DB tools

  nmdb validate [repo]       check everything under data/
  nmdb format [repo]         rewrite every data file in its canonical form
  nmdb build [repo] [out] [--full] [--all-languages]
                             validate, then build the SQLite database, its .gz and manifest
                             into out (default build/release): core (data/, English and Japanese
                             text), or with --full the full database (data/ and full/, every language);
                             --all-languages keeps every language in core (the plugin's test database)
  nmdb fill-tvmaze [--only=tv-...,tv-...]
                             add TVmaze's episodes to series that have none or lack some, and its summaries
                             to episodes that have none, without importing them again
  nmdb fill-ratings           add the content ratings Wikidata records (16 countries) to series and
                             movies that have none, without importing them again
  nmdb fill-images            add the posters, logos and photos Wikidata names on Wikimedia Commons
                             to entries that have none, without importing them again
  nmdb fill-premises [--wikipedia=en,es]
                             add Wikipedia's premise sections to entries that have none,
                             without importing them again
  nmdb patch <previous> <out> [--full]
                             the update file from the previous release's database to the
                             one build wrote into out, named in its manifest
  nmdb new-id tv|mv|pp|co|ep print a new id, and where its file goes
  nmdb import series|movie <Wikidata item>...
                             import or update entries from Wikidata and Wikipedia, with the
                             people they credit (run from the repository)
  nmdb import list <file>    the same for a file of lines like "series Q29647346"
                             --skip-existing leaves out items already here (to resume)
                             --full puts new series and movies in full/ rather than data/ (core)
                             --wikipedia=en,es,fr takes summaries from only these editions
                             (faster; default: all ${WIKIPEDIA_EDITIONS.size})
  nmdb import collections [--all] [Q…]
                             make or update the collections (franchises and film series) the titles
                             here belong to, from Wikidata: every one with --all, else the ones named
                             (imports of titles do this for their own as they go)
  nmdb wikipedia-download    one pass over Wikimedia's download of English Wikipedia (27 GB,
                             fetched a piece at a time, nothing big kept), saving the articles
                             with episode tables into .cache/; imports then read them from there
                             instead of asking Wikipedia's API. Stops and resumes safely.
  nmdb lock <tv-…|mv-…> --reason="…" [--by=<GitHub login>]
                             mark a series, movie or collection complete and accurate: only the owner and
                             trusted people may change it after that, and imports skip it
  nmdb unlock <id>           take a lock off
  nmdb trust <GitHub login> [--note="…"] / nmdb untrust <GitHub login>
                             who besides the owner may change locked entries (governance/)
  nmdb review <base> [head] --actor=<GitHub login> [--event=…] [--summary=<file>] [--audit=<dir>]
               [--blocked=<file>] [--verdict=<file>]
                             what a change (git revisions; no head: the working tree) did, field
                             by field, and anything wrong with it: locked entries, governance,
                             false credits, code in text, mass deletions, changed ids. Exits 2
                             when something must be fixed. --audit appends it to the audit log
  nmdb compare <tv-…|mv-…|pp-…|Q…> [--all] [--offline] [--json]
                             an entry field by field: our value and its source, what Wikidata
                             and Wikipedia say now (fetched, nothing written; --offline skips
                             that), where they differ, and what's missing
  nmdb coverage [--limit=50] [--csv=<file>] [--json=<file>]
                             how complete every series and movie is, least complete first
  nmdb suggest-series [--limit=1000]
                             rank the best-known TV series not imported yet (by number of
                             Wikipedia editions, from Wikidata) and write them into
                             imports/, one list per kind (scripted-focus.txt, ...)
  nmdb discover series|movie [--days=60] [--new=200] [--min-wikipedias=2] [--backfill=50] [--full]
                             queue what isn't here yet: what came out in the last days, then
                             the best-known titles of any year down to core's bar
                             (imports/discovered-<kind>.txt); with --full, only titles below
                             that bar, for full/ (imports/full/discovered-<kind>.txt)
  nmdb discover franchises [--limit=50] [--min-wikipedias=5]
                             queue titles the collections here name but the database doesn't
                             have, best known first (imports/discovered-franchises.txt)
  nmdb queue franchise --titles="Star Trek; Q462" [--limit=500] [--min-wikipedias=1]
                             queue every film and series of a franchise that isn't here yet
                             (imports/franchises.txt)
  nmdb discover airing       queue the series here that are still running to be imported again
                             (imports/airing.txt, with update), unless the last refresh is queued
  nmdb discover refresh [--series=100] [--movies=200]
                             queue today's slice of the entries here (in id order, rotating by date)
                             to be imported again (imports/refresh.txt, with update), unless the last
                             slice is queued
  nmdb move core|full <tv-…|mv-…|pp-…>... [--ids=<file>]
                             move entries between data/ (core) and full/ (the full database only);
                             people follow the titles crediting them. --ids reads ids from a file
  nmdb remove-source <source> [repo]
                             take out everything that came from a source (wikidata,
                             wikipedia, wikipedia:en, ...), keeping what contributors added

From the repository: ./gradlew :tools:run --args="validate"
"""

fun main(all: Array<String>) {
    // Options anywhere (--full); the rest are positional.
    val tier = if ("--full" in all) Tier.FULL else Tier.CORE
    val allLanguages = "--all-languages" in all
    val args = (if (all.firstOrNull() in setOf("build", "patch", "validate", "format")) all.filter { it != "--full" && it != "--all-languages" } else all.toList()).toTypedArray()
    val root = Path(args.getOrNull(1) ?: ".")
    when (args.firstOrNull()) {
        "validate" -> exitProcess(runValidate(root))
        "format" -> exitProcess(runFormat(root))
        "fill-premises" -> exitProcess(runFillPremises(args.drop(1)))
        "fill-images" -> exitProcess(runFillImages())
        "fill-ratings" -> exitProcess(runFillRatings())
        "fill-tvmaze" -> exitProcess(runFillTvMaze(args.drop(1)))
        "patch" -> exitProcess(runPatch(args.getOrNull(1), args.getOrNull(2), tier))
        "build" -> exitProcess(runBuild(root, args.getOrNull(2)?.let { Path(it) } ?: root.resolve("build/release"), tier, allLanguages))
        "new-id" -> exitProcess(runNewId(args.getOrNull(1)))
        "import" -> exitProcess(runImport(args.drop(1)))
        "wikipedia-download" -> exitProcess(runWikipediaDownload(args.drop(1)))
        "lock" -> exitProcess(governance { lockEntry(Path("."), arg(args.toList(), 1), option(args.toList(), "by") ?: validate(Path(".")).database.governance.trust?.owner ?: "", option(args.toList(), "reason") ?: error("lock needs --reason=\"why it's complete\"")) })
        "unlock" -> exitProcess(governance { unlockEntry(Path("."), arg(args.toList(), 1)) })
        "trust" -> exitProcess(governance { setTrusted(Path("."), arg(args.toList(), 1), true, option(args.toList(), "note")) })
        "untrust" -> exitProcess(governance { setTrusted(Path("."), arg(args.toList(), 1), false) })
        "review" -> exitProcess(runReview(args.toList().drop(1)))
        "compare" -> exitProcess(runCompare(args.toList().drop(1)))
        "coverage" -> exitProcess(runCoverage(args.toList().drop(1)))
        "suggest-series" -> exitProcess(runSuggest(args.drop(1)))
        "queue" -> exitProcess(runQueue(args.drop(1)))
        "discover" -> exitProcess(runDiscover(args.drop(1)))
        "move" -> exitProcess(runMove(all.drop(1)))
        "remove-source" -> exitProcess(runRemoveSource(args.getOrNull(1), Path(args.getOrNull(2) ?: ".")))
        else -> {
            print(USAGE)
            exitProcess(if (args.isEmpty()) 0 else 2)
        }
    }
}

private fun runValidate(root: Path): Int {
    val result = validate(root)
    val github = System.getenv("GITHUB_ACTIONS") == "true"
    result.problems.forEach { problem ->
        println(problem)
        if (github) println("::error file=${problem.file}::${escapeAnnotation(problem.message)}")
    }
    val db = result.database
    val counts = "${db.series.size} series (${db.series.values.sumOf { it.episodes.size }} episodes), " +
        "${db.movies.size} movies, ${db.people.size} people, ${db.collections.size} collections, ${db.genres.size} genres, ${db.tags.size} tags"
    return if (result.problems.isEmpty()) {
        println("OK: $counts")
        0
    } else {
        println("${result.problems.size} problem(s) in $counts")
        1
    }
}

private fun runBuild(root: Path, out: Path, tier: Tier, allLanguages: Boolean = false): Int {
    val result = validate(root)
    if (result.problems.isNotEmpty()) {
        result.problems.forEach(::println)
        println("Not building: ${result.problems.size} problem(s). Run validate for details.")
        return 1
    }
    val commit = System.getenv("GITHUB_SHA")?.takeIf { it.isNotBlank() }
    val manifest = build(result.database, out, commit, tier, allLanguages)
    println("Built ${tier.word}: $out/${tier.databaseFile} (${manifest.databaseSize} bytes, sha256 ${manifest.databaseSha256})")
    println("      $out/${tier.archiveFile} (${manifest.size} bytes) and $out/${tier.manifestFile}")
    with(manifest.counts) { println("$series series ($episodes episodes), $movies movies, $people people, $collections collections") }
    return 0
}

private fun escapeAnnotation(message: String) =
    message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")

private fun runFormat(root: Path): Int {
    if (!root.resolve("data").exists()) {
        println("No data folder in $root")
        return 1
    }
    var changed = 0
    var failed = 0
    entryFolders(root).flatMap { data -> data.walk().filter { it.isRegularFile() && it.toString().endsWith(".json") }.sortedBy { it.toString() }.map { data to it } }.forEach { (data, path) ->
        val folder = data.fileName.toString()
        val relative = data.relativize(path).toString().replace('\\', '/')
        val serializer: KSerializer<*> = when {
            folder == "data" && relative == "genres.json" -> ListSerializer(Genre.serializer())
            folder == "data" && relative == "tags.json" -> ListSerializer(Tag.serializer())
            folder == "data" && relative == "sources.json" -> ListSerializer(Source.serializer())
            relative.startsWith("series/") -> Series.serializer()
            relative.startsWith("movies/") -> Movie.serializer()
            relative.startsWith("people/") -> Person.serializer()
            relative.startsWith("collections/") -> TitleCollection.serializer()
            else -> return@forEach
        }
        val text = path.readText()
        val formatted = try {
            reformat(serializer, text)
        } catch (e: IllegalArgumentException) { // SerializationException is one.
            println("$folder/$relative: can't read: ${e.message?.lineSequence()?.first()}")
            failed++
            return@forEach
        }
        if (formatted != text) {
            path.writeText(formatted)
            println("formatted $folder/$relative")
            changed++
        }
    }
    println("$changed file(s) formatted" + if (failed > 0) ", $failed couldn't be read" else "")
    return if (failed > 0) 1 else 0
}

internal fun <T> reformat(serializer: KSerializer<T>, text: String) =
    canonical(serializer, DataJson.decodeFromString(serializer, text))

private fun runWikipediaDownload(args: List<String>): Int {
    val workers = args.firstOrNull { it.startsWith("--workers=") }?.substringAfter('=')?.toIntOrNull()
        ?: (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 6)
    val server = DumpServer()
    val files = server.latest("enwiki")
    EpisodeListStore(defaultEpisodeListStore(Path("."))).use { store ->
        if (store.completeDate == files.date) {
            println("Already have the ${files.date} dump; nothing to do.")
            return 0
        }
        passOverDump(store, files, fetch = { from, to -> server.range(files.data, from, to) }, index = { server.stream(files.index) }, workers = workers)
    }
    return 0
}

private fun arg(args: List<String>, n: Int): String = args.filterNot { it.startsWith("--") }.getOrNull(n) ?: error("missing an argument; see nmdb help")

private fun option(args: List<String>, name: String): String? = args.firstOrNull { it.startsWith("--$name=") }?.substringAfter('=')

/** Runs a governance change, printing what it did or why it couldn't. */
private fun governance(change: () -> String): Int = try {
    println(change())
    0
} catch (e: IllegalArgumentException) {
    println(e.message)
    1
} catch (e: IllegalStateException) {
    println(e.message)
    1
}

private fun runReview(args: List<String>): Int {
    val revisions = args.filterNot { it.startsWith("--") }
    val base = revisions.getOrNull(0) ?: run { println("review needs a base revision"); return 2 }
    val actor = option(args, "actor")?.takeIf { isGitHubLogin(it) } ?: run { println("review needs --actor=<GitHub login>"); return 2 }
    val wikipedia by lazy { Wikipedia(Http()) }
    val ai = AiTextCheck({ ordinaryWords(Path(".")) }, { edition, title -> wikipedia.article(edition, title) })
    val report = review(Path("."), base, revisions.getOrNull(1), actor, option(args, "event"), ai)
    val markdown = report.markdown()
    println(markdown)
    option(args, "summary")?.let { Path(it).toFile().appendText(markdown + "\n") }
    // Files with blocked changes, one per line, for the Audit workflow to put back.
    option(args, "blocked")?.let { file -> Path(file).toFile().appendText(report.findings.filter { it.severity == Severity.BLOCK }.map { it.file }.distinct().joinToString("") { "$it\n" }) }
    option(args, "verdict")?.let { file ->
        val verdict = when {
            report.blocked -> "blocked"
            report.findings.any { it.severity == Severity.WARN } -> "warn"
            else -> "clean"
        }
        Path(file).toFile().appendText("$verdict\n")
    }
    option(args, "audit")?.let { dir ->
        val folder = Path(dir).also { it.toFile().mkdirs() }
        val line = compactJson(DataJson.encodeToString(ReviewReport.serializer(), report))
        folder.resolve("${report.time.take(7)}.jsonl").toFile().appendText(line + "\n")
    }
    return if (report.blocked) 2 else 0
}

private fun compactJson(text: String) = kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), DataJson.parseToJsonElement(text))

private fun runCompare(args: List<String>): Int {
    val id = args.firstOrNull { !it.startsWith("--") } ?: run { println("compare needs an id (tv-…, mv-…, pp-…) or a Wikidata item (Q…)"); return 2 }
    val comparison = try {
        compareEntry(Path("."), id, fetch = "--offline" !in args)
    } catch (e: IllegalArgumentException) {
        println(e.message)
        return 1
    }
    if ("--json" in args) println(DataJson.encodeToString(Comparison.serializer(), comparison)) else print(comparisonText(comparison, "--all" in args))
    return 0
}

private fun runCoverage(args: List<String>): Int {
    val report = coverageReport(validate(Path(".")).database)
    option(args, "csv")?.let { Path(it).writeText(coverageCsv(report)) }
    option(args, "json")?.let { Path(it).writeText(DataJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(EntryCoverage.serializer()), report)) }
    print(coverageMarkdown(report, option(args, "limit")?.toIntOrNull() ?: 50))
    return 0
}

/**
 * `queue series|movie --titles="A; B; Q123"` or `--genre=fantasy` or
 * `--country=Q30` (a Wikidata item) `[--limit=100] [--min-wikipedias=5]`,
 * with `--list=imports/<file>.txt` to choose the list: adds what isn't in the database or on a list
 * yet and queues it for the Import workflow.
 */
private fun runQueue(args: List<String>): Int {
    if (args.firstOrNull() == "franchise") return runQueueFranchise(args.drop(1))
    val kind = QueueKind.entries.firstOrNull { it.word == args.firstOrNull() } ?: run {
        println("queue series|movie --titles=\"A; B; Q123\" | --genre=fantasy | --country=Q30 | --anime [--limit=100] [--min-wikipedias=5] [--list=imports/x.txt]")
        return 2
    }
    fun opt(name: String) = args.firstOrNull { it.startsWith("--$name=") }?.substringAfter('=')
    val root = Path(".")
    val known = whereKnown(root).toMutableMap()
    val http = Http()
    val wikidata = Wikidata(http, listOf("en"))
    val titles = opt("titles")?.split(';', '\n')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val genre = opt("genre")
    val (items, list, header) = when {
        titles != null -> {
            val found = titles.mapNotNull { title ->
                val item = findByTitle(http, wikidata, kind, title)
                when {
                    item == null -> { println("not found as a ${kind.word} on Wikidata: $title"); null }
                    item.item in known -> { println("$title (${item.item}, ${item.name}): ${known[item.item]}"); null }
                    else -> { known[item.item] = "asked for twice"; item }
                }
            }
            Triple(found, opt("list") ?: "imports/requested.txt", "Shows and films asked for by name.")
        }
        genre != null -> {
            val word = safeGenre(genre) ?: run { println("a genre is a word or two, like fantasy or science fiction"); return 2 }
            val limit = opt("limit")?.toIntOrNull()?.coerceIn(1, 2000) ?: 100
            val min = opt("min-wikipedias")?.toIntOrNull()?.coerceIn(1, 300) ?: 5
            val slug = word.replace(Regex("[^a-z]+"), "-").trim('-')
            Triple(suggestByGenre(wikidata, kind, word, limit, min, known.keys), opt("list") ?: "imports/$slug-${kind.word}.txt",
                "${word.replaceFirstChar { it.uppercase() }} ${if (kind == QueueKind.SERIES) "series" else "films"} on Wikidata, best known first (on at least $min Wikipedias).")
        }
        opt("country") != null -> {
            val country = safeCountry(opt("country")!!) ?: run { println("a country is a Wikidata item, like Q30 for the United States"); return 2 }
            val limit = opt("limit")?.toIntOrNull()?.coerceIn(1, 2000) ?: 100
            val min = opt("min-wikipedias")?.toIntOrNull()?.coerceIn(1, 300) ?: 5
            Triple(suggestByCountry(wikidata, kind, country, limit, min, known.keys), opt("list") ?: "imports/country-${country.lowercase()}-${kind.word}.txt",
                "${if (kind == QueueKind.SERIES) "Series" else "Films"} from one country ($country on Wikidata), best known first (on at least $min Wikipedias).")
        }
        "--anime" in args -> {
            val limit = opt("limit")?.toIntOrNull()?.coerceIn(1, 5000) ?: 2000
            val min = opt("min-wikipedias")?.toIntOrNull()?.coerceIn(1, 300) ?: 1
            Triple(suggestAnime(wikidata, kind, limit, min, known.keys), opt("list") ?: "imports/anime-${kind.word}.txt",
                "Anime ${if (kind == QueueKind.SERIES) "series" else "films"} on Wikidata with an English Wikipedia article, best known first.")
        }
        else -> { println("queue needs --titles, --genre, --country or --anime"); return 2 }
    }
    if (!Regex("^imports/[A-Za-z0-9._-]+\\.txt$").matches(list) || list == "imports/queue.txt") { println("not an import list: $list"); return 2 }
    addToList(root.resolve(list), root.resolve("imports/queue.txt"), items, header).forEach { println("queued: ${it.item} ${it.name} (${it.editions} Wikipedias)") }
    println("${items.size} added to $list")
    return 0
}

/**
 * `queue franchise --titles="Star Trek; Q22092344" [--limit=500] [--min-wikipedias=1]
 * [--list=imports/franchises.txt]`: queues the films and series of each franchise that aren't here yet.
 */
private fun runQueueFranchise(args: List<String>): Int {
    val names = option(args, "titles")?.split(';', '\n')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    val list = option(args, "list") ?: "imports/franchises.txt"
    if (names.isEmpty()) { println("queue franchise needs --titles=\"Star Trek; Harry Potter\" (names or Wikidata items)"); return 2 }
    if (!Regex("^imports/[A-Za-z0-9._-]+\\.txt$").matches(list) || list == "imports/queue.txt") { println("not an import list: $list"); return 2 }
    val limit = option(args, "limit")?.toIntOrNull()?.coerceIn(1, 2000) ?: 500
    val min = option(args, "min-wikipedias")?.toIntOrNull()?.coerceIn(1, 300) ?: 1
    val root = Path(".")
    val db = validate(root).database
    val collections = db.collections
    val known = whereKnown(root, db).keys.toMutableSet()
    val http = Http()
    val wikidata = Wikidata(http, listOf("en"))
    val items = names.flatMap { name ->
        val franchise = findFranchise(http, wikidata, collections.values, name)
        if (franchise == null) { println("not found as a franchise or film series on Wikidata: $name"); return@flatMap emptyList() }
        suggestByFranchise(wikidata, franchise, collections, limit, min, known).also { found ->
            known += found.map { it.item }
            println("${franchise.name} (${franchise.item}): ${found.size} not here yet")
        }
    }
    addToList(root.resolve(list), root.resolve("imports/queue.txt"), items, "Films and series of franchises asked for by name.")
        .forEach { println("queued: ${it.kind.word} ${it.item} ${it.name} (${it.editions} Wikipedias)") }
    println("${items.size} added to $list")
    return 0
}

/**
 * `discover series|movie [--days=60] [--new=200] [--min-wikipedias=2] [--backfill=50]` or
 * `discover airing`: what the Discover workflow queues each day (Discover.kt).
 */
private fun runDiscover(args: List<String>): Int {
    // --full may come anywhere; the kind or command comes first.
    @Suppress("NAME_SHADOWING") val args = args.filter { it != "--full" } + args.filter { it == "--full" }
    fun opt(name: String, default: Int, range: IntRange) = (args.firstOrNull { it.startsWith("--$name=") }?.substringAfter('=')?.toIntOrNull() ?: default).coerceIn(range)
    val root = Path(".")
    val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
    val queue = root.resolve("imports/queue.txt")
    if (args.firstOrNull() == "airing") {
        val airing = airingSeries(validate(root).database, today)
        val queued = queueAiring(root.resolve("imports/airing.txt"), queue, airing)
        println(if (queued) "${airing.size} running series queued to be imported again" else "airing: nothing queued (the last refresh is still queued, or nothing is running)")
        return 0
    }
    if (args.firstOrNull() == "refresh") {
        val stale = refreshSlice(validate(root).database, today, opt("series", 100, 0..2000), opt("movies", 200, 0..5000))
        val queued = queueRefresh(root.resolve("imports/refresh.txt"), queue, stale)
        println(if (queued) "${stale.size} older entries queued to be imported again" else "refresh: nothing queued (the last slice is still queued)")
        return 0
    }
    if (args.firstOrNull() == "franchises") {
        val list = "imports/discovered-franchises.txt"
        val db = validate(root).database
        val missing = missingFromCollections(db.collections.values, whereKnown(root, db).keys)
        val items = discoverMissing(Wikidata(Http(), listOf("en")), missing, opt("limit", 50, 0..2000), opt("min-wikipedias", 5, 1..300))
        addToList(root.resolve(list), queue, items, "Titles the collections here name but the database doesn't have, found by the Discover workflow, best known first.")
            .forEach { println("queued: ${it.kind.word} ${it.item} ${it.name} (${it.editions} Wikipedias)") }
        println("${items.size} missing franchise entries added to $list")
        return 0
    }
    val kind = QueueKind.entries.firstOrNull { it.word == args.firstOrNull() } ?: run {
        println("discover series|movie [--days=60] [--new=200] [--min-wikipedias=2] [--backfill=50] | discover airing | discover refresh [--series=100] [--movies=200]")
        return 2
    }
    val tier = if ("--full" in args) Tier.FULL else Tier.CORE
    val known = whereKnown(root).keys
    val wikidata = Wikidata(Http(), listOf("en"))
    // New titles are core's; full takes only the older ones below core's bar.
    val recent = if (tier == Tier.FULL) emptyList() else
        discoverRecent(wikidata, kind, today, opt("days", 60, 1..730), opt("min-wikipedias", 2, 1..300), opt("new", 200, 0..2000), known)
    val backfill = discoverBackfill(wikidata, kind, opt("backfill", 50, 0..2000), known + recent.map { it.item }, backfillSteps(tier))
    val noun = if (kind == QueueKind.SERIES) "Series" else "Films"
    val list = if (tier == Tier.FULL) "imports/${Tier.FULL.word}/discovered-${kind.word}.txt" else "imports/discovered-${kind.word}.txt"
    root.resolve(list).parent.createDirectories()
    addToList(root.resolve(list), queue, recent + backfill,
        if (tier == Tier.FULL) "$noun found by the Discover workflow for full/: the best known of any year below core's bar ($CORE_MIN_WIKIPEDIAS Wikipedias)."
        else "$noun found by the Discover workflow: new ones first, then the best known of any year not here yet.")
        .forEach { println("queued (${it.note}): ${it.item} ${it.name} (${it.editions} Wikipedias)") }
    println("${recent.size} new and ${backfill.size} older ${kind.word} entries added to $list")
    return 0
}

private fun runSuggest(args: List<String>): Int {
    val limit = args.firstOrNull { it.startsWith("--limit=") }?.substringAfter('=')?.toIntOrNull() ?: 1000
    val root = Path(".")
    val counts = writeSuggestions(root.resolve("imports"), suggestSeries(root, limit))
    SeriesGroup.entries.forEach { println("imports/${it.file}: ${counts[it]} series (${it.description})") }
    return 0
}

private fun runImport(all: List<String>): Int {
    val root = Path(".")
    val editionsArg = all.firstOrNull { it.startsWith("--wikipedia=") }?.substringAfter('=')?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val unknown = editionsArg.orEmpty().filter { it !in WIKIPEDIA_EDITIONS }
    if (unknown.isNotEmpty()) {
        println("unknown Wikipedia edition(s): ${unknown.joinToString()} (known: ${WIKIPEDIA_EDITIONS.keys.joinToString()})")
        return 2
    }
    val args = all.filter { !it.startsWith("--") }
    if (args.firstOrNull() == "collections") {
        val items = args.drop(1)
        if (("--all" in all) == items.isNotEmpty() || items.any { !Regex("^Q[1-9][0-9]*$").matches(it) }) {
            println("import collections needs --all, or the Wikidata items of series and franchises (Q462)")
            return 2
        }
        val importer = Importer(root, editions = editionsArg ?: WIKIPEDIA_EDITIONS.keys)
        importer.collections(all = "--all" in all, only = items)
        return finishImport(importer, root)
    }
    var requests: List<Pair<String, String>> = when (args.firstOrNull()) {
        "series", "movie" -> args.drop(1).map { args[0] to it }
        "list" -> {
            val file = args.getOrNull(1)?.let { Path(it) }
            if (file == null || !file.exists()) {
                println("import list needs a file of lines like \"series Q29647346\" or \"movie Q11621\"")
                return 2
            }
            file.readText().lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.map { line ->
                val parts = line.split(Regex("\\s+"))
                parts[0] to parts.getOrElse(1) { "" }
            }
        }
        else -> emptyList()
    }
    val bad = requests.filter { (kind, item) -> kind !in setOf("series", "movie") || !Regex("^Q[1-9][0-9]*$").matches(item) }
    if (requests.isEmpty() || bad.isNotEmpty()) {
        bad.forEach { println("not a request: ${it.first} ${it.second}") }
        println("import needs: series|movie followed by Wikidata items (Q29647346), or list <file>")
        return 2
    }
    val storePath = defaultEpisodeListStore(root)
    val store = if (storePath.exists()) EpisodeListStore(storePath).let { if (it.completeDate != null) it else { it.close(); null } } else null
    if (store != null) println("Episode lists from the Wikipedia download of ${store.completeDate} (nmdb wikipedia-download to refresh)")
    if ("--skip-existing" in all) {
        val have = validate(root).database.let { db -> (db.series.values.map { it.externalIds } + db.movies.values.map { it.externalIds }).mapNotNull { it[WIKIDATA] }.toSet() }
        val before = requests.size
        requests = requests.filter { it.second !in have }
        println("${before - requests.size} already imported, ${requests.size} to go")
    }
    val tier = if ("--full" in all) Tier.FULL else Tier.CORE
    val importer = Importer(root, editions = editionsArg ?: WIKIPEDIA_EDITIONS.keys, episodeLists = store, tier = tier)
    requests.forEach { (kind, item) -> if (kind == "series") importer.series(item) else importer.movie(item) }
    store?.close()
    importer.people()
    importer.placePeople()
    importer.collections()
    return finishImport(importer, root)
}

/** Says what an import wrote and what a person should look at, then checks everything. */
private fun finishImport(importer: Importer, root: Path): Int {
    val report = importer.report()
    println()
    println("${report.written.size} file(s) written.")
    if (report.notes.isNotEmpty()) {
        println("${report.notes.size} note(s) for a person to look at:")
        report.notes.forEach { println("  - $it") }
    }
    println("Checking the result:")
    return runValidate(root)
}

private fun runFillTvMaze(args: List<String>): Int {
    val only = args.firstOrNull { it.startsWith("--only=") }?.substringAfter('=')?.split(',')?.map { it.trim() }?.toSet().orEmpty()
    val r = fillTvMaze(Path("."), only = only)
    println("From TVmaze: ${r.episodesAdded} episodes (${r.seriesBuilt} series had none), ${r.summariesAdded} summaries for episodes of ${r.seriesSummarised} series.")
    println("Checking the result:")
    return runValidate(Path("."))
}

private fun runFillRatings(): Int {
    val report = fillRatings(Path("."))
    println("Content ratings from Wikidata added to ${report.filled} entries (${report.ratings} ratings).")
    println("Checking the result:")
    return runValidate(Path("."))
}

private fun runFillImages(): Int {
    val report = fillImages(Path("."))
    println("Pictures from Wikimedia Commons added to ${report.filled} entries (${report.pictures} pictures).")
    println("Checking the result:")
    return runValidate(Path("."))
}

private fun runFillPremises(args: List<String>): Int {
    val editions = args.firstOrNull { it.startsWith("--wikipedia=") }?.substringAfter('=')?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: PREMISE_HEADINGS.keys.toList()
    val unknown = editions.filter { it !in PREMISE_HEADINGS }
    if (unknown.isNotEmpty()) {
        println("no premise headings for Wikipedia edition(s): ${unknown.joinToString()} (known: ${PREMISE_HEADINGS.keys.joinToString()})")
        return 2
    }
    val report = fillPremises(Path("."), editions)
    println("Premises added to ${report.filled} entries (${report.checked} articles checked).")
    println("Checking the result:")
    return runValidate(Path("."))
}

private fun runPatch(previous: String?, out: String?, tier: Tier): Int {
    if (previous == null || out == null || !Path(previous).exists()) {
        println("patch needs the previous release's database and the folder build wrote: patch previous/nitrate-metadata.sqlite build/release")
        return 2
    }
    return when (val outcome = writePatch(Path(previous), Path(out), tier)) {
        is PatchOutcome.Written -> { println("Wrote ${outcome.patch.file} (${outcome.patch.size} bytes), from ${outcome.patch.from}"); 0 }
        is PatchOutcome.Skipped -> { println("No update file: ${outcome.reason}. Servers download the whole database."); 0 }
    }
}

private fun runMove(args: List<String>): Int {
    val tier = Tier.of(args.firstOrNull()) ?: run { println("move needs core or full, then ids: move full mv-0198e6md"); return 2 }
    val fromFile = args.firstOrNull { it.startsWith("--ids=") }?.substringAfter('=')?.let { Path(it) }
    val ids = args.drop(1).filter { !it.startsWith("--") } +
        fromFile?.readText()?.lines()?.map { it.substringBefore('#').trim() }?.filter { it.isNotEmpty() }.orEmpty()
    val bad = ids.filter { id -> Kind.ofPrefix(id.substringBefore('-')).let { it?.folder == null || it == Kind.COLLECTION } || !isId(id, Kind.ofPrefix(id.substringBefore('-'))!!) }
    if (ids.isEmpty() || bad.isNotEmpty()) {
        bad.forEach { println("not a series, movie or person id: $it") }
        println("move needs core or full, then series, movie or person ids")
        return 2
    }
    val report = moveEntries(Path("."), tier, ids)
    report.missing.forEach { println("no file for $it") }
    println("${report.moved.size} entr${if (report.moved.size == 1) "y" else "ies"} moved (people included)")
    println("Checking the result:")
    return runValidate(Path("."))
}

private fun runRemoveSource(source: String?, root: Path): Int {
    if (source.isNullOrBlank()) {
        println("remove-source needs a source, such as wikidata, wikipedia or wikipedia:en")
        return 2
    }
    val report = removeSource(root, source)
    report.deletedFiles.forEach { println("deleted $it") }
    report.changedFiles.forEach { println("changed $it") }
    println("Removed ${report.removedValues} value(s) from $source: ${report.changedFiles.size} file(s) changed, ${report.deletedFiles.size} deleted.")
    println("Checking what's left:")
    return runValidate(root)
}

private fun runNewId(prefix: String?): Int {
    val kind = prefix?.let { Kind.ofPrefix(it) }
    if (kind == null) {
        println("new-id needs a kind: tv (series), mv (movie), pp (person), co (collection) or ep (episode)")
        return 2
    }
    val id = newId(kind)
    println(id)
    if (kind.folder != null) println("file: data/${pathFor(id)}")
    return 0
}

