package dev.nitrate.metadata

import java.text.Normalizer
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import java.nio.file.Path

// Checks AI-written text against its source: every name and number in it must be in the text it was
// condensed or translated from. Something that isn't may have come from the AI's memory, which the
// rules forbid (docs/design.md). Names are checked only when the text is in its source's language: a
// translation rightly changes them ("Pologne" is "Poland"). Review uses it on every change.

/** Names and numbers in AI-written text that its source doesn't have. */
internal data class Ungrounded(val names: List<String>, val numbers: List<String>) {
    val isEmpty get() = names.isEmpty() && numbers.isEmpty()
    override fun toString() = (names + numbers).joinToString(", ")
}

private val COMMON_WORDS = """
    a an the and or but if when while as at by for from in into of on onto to with without after before during
    he she it they we you i his her its their our your him them this that these those there here then one two three
    however meanwhile later soon eventually years year one day act part book chapter season episode series film movie
    mr mrs ms dr sir lady lord king queen prince princess captain doctor professor agent detective officer sergeant general
    january february march april may june july august september october november december
    monday tuesday wednesday thursday friday saturday sunday christmas easter earth sun moon god
""".trim().split(Regex("\\s+")).toSet()

internal fun fold(text: String): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")

private val NUMBER = Regex("""\d{1,3}(?:[ ,.  ]\d{3})+(?!\d)|\d+""")
private val WORD = Regex("""[\p{L}][\p{L}\p{N}'’-]*""")
private val ROMAN = Regex("""\b[IVXLC]{1,6}(?=e\b|er\b|ème\b|º|\b)""")

private fun numbers(text: String): Set<String> = NUMBER.findAll(text).map { it.value.replace(Regex("[ ,.  ]"), "") }.toSet()

/** Roman numerals as numbers: "XIXe siècle" is the 19th century. */
private fun romanNumbers(text: String): Set<String> = ROMAN.findAll(text).map { m ->
    val values = m.value.map { mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100).getValue(it) }
    values.indices.sumOf { i -> if (i + 1 < values.size && values[i + 1] > values[i]) -values[i] else values[i] }.toString()
}.toSet()

/** Capitalised words other than a sentence's first: the text's names. */
private fun names(text: String): List<String> = text.split(Regex("""(?<=[.!?:;"“”])\s+|\n+""")).flatMap { sentence ->
    WORD.findAll(sentence).map { it.value }.drop(1).filter { it.first().isUpperCase() && it.length > 2 && fold(it) !in COMMON_WORDS }.toList()
}

private fun similarity(a: String, b: String): Double {
    // Ratcliff/Obershelp-like ratio via longest common subsequence: enough to match "Ouzbékistan" and "Uzbekistan".
    val dp = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in a.indices) for (j in b.indices) dp[i + 1][j + 1] = if (a[i] == b[j]) dp[i][j] + 1 else maxOf(dp[i][j + 1], dp[i + 1][j])
    return 2.0 * dp[a.length][b.length] / (a.length + b.length)
}

/**
 * What in [text] its [source] doesn't have. [ordinary] holds words that appear in lower case in the
 * database's English text, so that a capitalised ordinary word ("War", "Academy") isn't taken for a name.
 * [extra] is more text the entry itself gives (its titles), where names may also be found.
 */
internal fun ungrounded(text: String, source: String, sameLanguage: Boolean, ordinary: Set<String>, extra: String = ""): Ungrounded {
    val all = "$source\n$extra"
    // Numbers sources write in words come out as digits: ages and counts ("dix-sept ans"), round
    // thousands ("dix mille") and decades (the 1970s). Other numbers must be there, as digits.
    val decades = Regex("""\b((?:19|20)\d0)s\b""").findAll(text).map { it.groupValues[1] }.toSet()
    val missingNumbers = (numbers(text) - numbers(all) - romanNumbers(source))
        .filterNot { n -> (n.length < 9 && n.toLong().let { it <= 100 || (it % 1000 == 0L && it <= 1_000_000) }) || n in decades }
        .sorted()
    if (!sameLanguage) return Ungrounded(emptyList(), missingNumbers)
    val folded = fold(all)
    val sourceWords = WORD.findAll(folded).map { it.value }.toSet()
    fun grounded(word: String): Boolean {
        if ('-' in word) return word.split('-').filter { it.length > 2 }.all(::grounded)
        val f = fold(word).trimEnd('s').trimEnd('\'', '’')
        if (f.isEmpty() || fold(word) in ordinary || f in ordinary || f in folded) return true
        return sourceWords.any { kotlin.math.abs(it.length - f.length) <= 4 && similarity(f, it) >= 0.75 }
    }
    return Ungrounded(names(text).filterNot(::grounded).distinct().sorted(), missingNumbers)
}

/** Words that appear in lower case at least three times in the database's English overviews and premises. */
internal fun ordinaryWords(root: Path): Set<String> {
    val counts = hashMapOf<String, Int>()
    val lower = Regex("""(?<![\p{L}'’])[a-z][a-z'’-]+""")
    listOf("series", "movies").map { root.resolve("data").resolve(it) }.filter { it.exists() }.forEach { kind ->
        kind.listDirectoryEntries().forEach { dir ->
            dir.listDirectoryEntries("*.json").forEach { file ->
                val entry = DataJson.parseToJsonElement(file.readText()).orEmptyObject()
                listOf("overview", "premise").mapNotNull { entry[it].orEmptyObject()["en"]?.string() }.forEach { text ->
                    lower.findAll(text).forEach { counts.merge(it.value, 1, Int::plus) }
                }
            }
        }
    }
    return counts.filterValues { it >= 3 }.keys
}
