package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

private const val USAGE = """Nitrate Metadata DB tools

  nmdb validate [repo]       check everything under data/
  nmdb format [repo]         rewrite every data file in its canonical form
  nmdb build [repo] [out]    validate, then build the SQLite database, its .gz and manifest
                             into out (default build/release)
  nmdb new-id tv|mv|pp|ep    print a new id, and where its file goes

From the repository: ./gradlew :tools:run --args="validate"
"""

fun main(args: Array<String>) {
    val root = Path(args.getOrNull(1) ?: ".")
    when (args.firstOrNull()) {
        "validate" -> exitProcess(runValidate(root))
        "format" -> exitProcess(runFormat(root))
        "build" -> exitProcess(runBuild(root, args.getOrNull(2)?.let { Path(it) } ?: root.resolve("build/release")))
        "new-id" -> exitProcess(runNewId(args.getOrNull(1)))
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
        "${db.movies.size} movies, ${db.people.size} people, ${db.genres.size} genres, ${db.tags.size} tags"
    return if (result.problems.isEmpty()) {
        println("OK: $counts")
        0
    } else {
        println("${result.problems.size} problem(s) in $counts")
        1
    }
}

private fun runBuild(root: Path, out: Path): Int {
    val result = validate(root)
    if (result.problems.isNotEmpty()) {
        result.problems.forEach(::println)
        println("Not building: ${result.problems.size} problem(s). Run validate for details.")
        return 1
    }
    val commit = System.getenv("GITHUB_SHA")?.takeIf { it.isNotBlank() }
    val manifest = build(result.database, out, commit)
    println("Built $out/$DATABASE_FILE (${manifest.databaseSize} bytes, sha256 ${manifest.databaseSha256})")
    println("      $out/$ARCHIVE_FILE (${manifest.size} bytes) and $out/$MANIFEST_FILE")
    with(manifest.counts) { println("$series series ($episodes episodes), $movies movies, $people people") }
    return 0
}

private fun escapeAnnotation(message: String) =
    message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")

private fun runFormat(root: Path): Int {
    val data = root.resolve("data")
    if (!data.exists()) {
        println("No data folder in $root")
        return 1
    }
    var changed = 0
    var failed = 0
    data.walk().filter { it.isRegularFile() && it.toString().endsWith(".json") }.sortedBy { it.toString() }.forEach { path ->
        val relative = data.relativize(path).toString().replace('\\', '/')
        val serializer: KSerializer<*> = when {
            relative == "genres.json" -> ListSerializer(Genre.serializer())
            relative == "tags.json" -> ListSerializer(Tag.serializer())
            relative.startsWith("series/") -> Series.serializer()
            relative.startsWith("movies/") -> Movie.serializer()
            relative.startsWith("people/") -> Person.serializer()
            else -> return@forEach
        }
        val text = path.readText()
        val formatted = try {
            reformat(serializer, text)
        } catch (e: IllegalArgumentException) { // SerializationException is one.
            println("data/$relative: can't read: ${e.message?.lineSequence()?.first()}")
            failed++
            return@forEach
        }
        if (formatted != text) {
            path.writeText(formatted)
            println("formatted data/$relative")
            changed++
        }
    }
    println("$changed file(s) formatted" + if (failed > 0) ", $failed couldn't be read" else "")
    return if (failed > 0) 1 else 0
}

private fun <T> reformat(serializer: KSerializer<T>, text: String) =
    canonical(serializer, DataJson.decodeFromString(serializer, text))

private fun runNewId(prefix: String?): Int {
    val kind = prefix?.let { Kind.ofPrefix(it) }
    if (kind == null) {
        println("new-id needs a kind: tv (series), mv (movie), pp (person) or ep (episode)")
        return 2
    }
    val id = newId(kind)
    println(id)
    if (kind.folder != null) println("file: data/${pathFor(id)}")
    return 0
}

