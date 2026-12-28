package dev.nitrate.metadata

import java.security.SecureRandom

/** What an id names; its prefix starts every id, e.g. `tv-3k9x2m7q`. */
enum class Kind(val prefix: String, val folder: String?) {
    SERIES("tv", "series"),
    MOVIE("mv", "movies"),
    PERSON("pp", "people"),
    COLLECTION("co", "collections"),
    EPISODE("ep", null), // Episodes live in their series' file.
    ;

    companion object {
        fun ofPrefix(prefix: String) = entries.firstOrNull { it.prefix == prefix }
    }
}

/** Crockford base32, lower case: no i, l, o or u, so ids are easy to read and type. */
private const val ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz"
private const val ID_LENGTH = 8

private val ID = Regex("^(tv|mv|pp|co|ep)-[${ALPHABET}]{$ID_LENGTH}$")

fun isId(id: String, kind: Kind) = ID.matches(id) && id.startsWith("${kind.prefix}-")

/**
 * A new random id. Random rather than sequential, so two pull requests never take the same one;
 * with 32^8 (about 10^12) possibilities a clash is unlikely, and validation catches it anyway.
 */
fun newId(kind: Kind, random: SecureRandom = SecureRandom()): String =
    kind.prefix + "-" + (1..ID_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

/** Where an entity's file lives, relative to `data/`: `series/3k/tv-3k9x2m7q.json`. */
fun pathFor(id: String): String {
    val kind = Kind.ofPrefix(id.substringBefore('-')) ?: error("Not an id: $id")
    val folder = kind.folder ?: error("${kind.name.lowercase()} ids have no file of their own: $id")
    return "$folder/${id.substring(3, 5)}/$id.json"
}
