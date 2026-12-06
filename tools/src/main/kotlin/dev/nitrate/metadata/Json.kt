package dev.nitrate.metadata

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * Strict for reading (unknown fields are errors, so typos don't vanish) and canonical for
 * writing: two-space indent, fields in model order, map keys sorted, defaults left out.
 */
val DataJson = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = false
    isLenient = false
    allowTrailingComma = false
    encodeDefaults = false
    explicitNulls = false
    prettyPrint = true
    prettyPrintIndent = "  "
}

fun <T> canonical(serializer: KSerializer<T>, value: T): String =
    DataJson.encodeToString(serializer, value) + "\n"
