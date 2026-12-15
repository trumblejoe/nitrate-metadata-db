package dev.nitrate.metadata

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

// Moving entries between core (data/) and full (full/), `nmdb move core|full <id>...` (Tiers.kt).
// Files move as they are. People follow the titles: everyone a core entry credits is in data/,
// and someone only full entries credit is in full/. People no entry credits stay where they are.

data class MoveReport(val moved: List<String>, val missing: List<String>)

/** Moves the series, movies and people [ids] into [tier]'s folder, then puts people where they belong ([placePeople]). */
fun moveEntries(root: Path, tier: Tier, ids: Collection<String>): MoveReport {
    val moved = mutableListOf<String>()
    val missing = mutableListOf<String>()
    ids.distinct().forEach { id ->
        val from = fileOf(root, id) ?: return@forEach run { missing += id }
        val to = root.resolve(tier.folder).resolve(pathFor(id))
        if (from == to) return@forEach
        to.parent.createDirectories()
        Files.move(from, to)
        moved += id
    }
    return MoveReport(moved + placePeople(root), missing)
}

/** Moves people to where the titles crediting them are (see the top of this file); returns who moved. */
fun placePeople(root: Path): List<String> {
    val db = validate(root).database
    val creditedBy = hashMapOf<String, MutableSet<Boolean>>() // person -> whether each crediting entry is core
    fun credit(person: String, core: Boolean) { creditedBy.getOrPut(person) { hashSetOf() } += core }
    db.series.values.forEach { s ->
        val core = s.id !in db.full
        (s.credits + s.episodes.flatMap { it.credits }).forEach { credit(it.person, core) }
        s.orderings.values.flatMap { it.madeBy }.mapNotNull { it.person }.forEach { credit(it, core) }
    }
    db.movies.values.forEach { m -> m.credits.forEach { credit(it.person, m.id !in db.full) } }
    val moved = mutableListOf<String>()
    creditedBy.forEach { (person, cores) ->
        if (person !in db.people) return@forEach
        val target = if (true in cores) Tier.CORE else Tier.FULL
        val inFull = person in db.full
        if ((target == Tier.FULL) == inFull) return@forEach
        val from = root.resolve(if (inFull) Tier.FULL.folder else Tier.CORE.folder).resolve(pathFor(person))
        val to = root.resolve(target.folder).resolve(pathFor(person))
        if (!from.exists()) return@forEach
        to.parent.createDirectories()
        Files.move(from, to)
        moved += person
    }
    return moved.sorted()
}
