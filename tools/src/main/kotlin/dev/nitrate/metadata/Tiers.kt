package dev.nitrate.metadata

import java.nio.file.Path
import kotlin.io.path.exists

// Two databases, or tiers, are built from this repository (docs/database.md, "Core and full"):
// - core, from data/: the titles most libraries have, with text in English and Japanese only.
//   This is what the plugin downloads.
// - full, from data/ and full/ together: every title, in every language. Built only by hand
//   (the Release full workflow) until the plugin can use it.
// Both folders hold entries in the same format and at the same paths (pathFor). An entry is in
// one of them, never both; a core entry's people are in data/ too, so core stands on its own.

/** One of the two databases, the folder its own entries live in, and the stem of its release files. */
enum class Tier(val word: String, val folder: String, val fileStem: String) {
    CORE("core", "data", "nitrate-metadata"),
    FULL("full", "full", "nitrate-metadata-full"),
    ;

    val databaseFile get() = "$fileStem.sqlite"
    val archiveFile get() = "$databaseFile.gz"
    val manifestFile get() = "$fileStem.json"
    val patchFile get() = "$fileStem.patch.json.gz"

    companion object {
        fun of(word: String?): Tier? = entries.firstOrNull { it.word == word }
    }
}

/** The folders holding entries, core's first. */
val ENTRY_FOLDERS: List<String> = Tier.entries.map { it.folder }

/** The entry folders under [root] that exist, core's first. */
fun entryFolders(root: Path): List<Path> = ENTRY_FOLDERS.map { root.resolve(it) }.filter { it.exists() }

/** The languages core keeps text in: English, and Japanese for anime. Every other language is in full only. */
val CORE_LANGUAGES: Set<String> = setOf("en", "ja")

/** Whether core keeps text tagged [tag] (`en`, `en-GB`, `ja`, `ja-Latn`). */
fun inCore(tag: String): Boolean = tag.substringBefore('-') in CORE_LANGUAGES

/** Where [id]'s file is under [root]: in whichever folder has it, else null. */
fun fileOf(root: Path, id: String): Path? =
    ENTRY_FOLDERS.map { root.resolve(it).resolve(pathFor(id)) }.firstOrNull { it.exists() }

/** [id]'s file under [root]: where it is, else where a new core entry would go. */
fun entryFile(root: Path, id: String): Path = fileOf(root, id) ?: root.resolve(Tier.CORE.folder).resolve(pathFor(id))
