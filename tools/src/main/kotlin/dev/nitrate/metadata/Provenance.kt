package dev.nitrate.metadata

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Where values came from: the keys `provenance` uses, and matching source names.

/** Fields whose values are maps (text per language, ids per source, orderings): provenance names each key. */
private val MAP_FIELDS = setOf("title", "overview", "premise", "tagline", "biography", "name", "content_ratings", "external_ids", "orderings", "editions")

/** Fields provenance doesn't cover: identity, the records themselves, episodes (they have their own) and tags (they carry their source). */
private val NOT_TRACKED = setOf("id", "sources", "provenance", "episodes", "tags")

/** Fields an AI may write, condense or translate from a source. */
internal val AI_TEXT_FIELDS = setOf("overview", "premise", "tagline", "biography")

/** Machine translation models the Import workflow runs (`.github/scripts/translate-premises.py`), named in `ai_model`. */
internal val AI_MODELS = setOf("opus-mt")

/** The provenance keys [value] has values for: `first_aired`, `genres`, `overview.en`, `external_ids.imdb`. */
internal fun <T> provenanceKeys(serializer: KSerializer<T>, value: T): Set<String> =
    provenanceKeys(DataJson.encodeToJsonElement(serializer, value).jsonObject)

internal fun provenanceKeys(json: JsonObject): Set<String> = buildSet {
    json.forEach { (field, value) ->
        when {
            field in NOT_TRACKED -> Unit
            field in MAP_FIELDS && value is JsonObject -> value.keys.forEach { add("$field.$it") }
            else -> add(field)
        }
    }
}

/**
 * Whether [source] (as an entry names it, e.g. `wikipedia:en`) is [wanted]: the same, or an
 * edition of it when [wanted] names no edition (`wikipedia` matches every Wikipedia).
 */
internal fun sourceMatches(source: String, wanted: String): Boolean =
    source == wanted || (':' !in wanted && source.startsWith("$wanted:"))

/** The source list's id for an entry's source name: `wikipedia:en` → `wikipedia`. */
internal fun sourceBase(source: String): String = source.substringBefore(':')
