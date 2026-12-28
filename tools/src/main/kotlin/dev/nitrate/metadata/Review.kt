package dev.nitrate.metadata

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

// Reviewing a change to the repository: what it changed, field by field, and whether anything in
// it looks wrong, whether on purpose or by mistake. The Review workflow runs it on every pull
// request, and the Audit workflow on every change to main, where it's also logged (audit/).
//
// Who may do what is read from the *base* of the change (its governance/), so a change can't
// unlock an entry or trust its own author on the way in.

enum class Severity { BLOCK, WARN, INFO }

@Serializable
data class Finding(val severity: Severity, val file: String, val message: String)

/** What a change did to one file. */
@Serializable
data class FileChange(
    val file: String,
    /** added, modified, deleted */
    val status: String,
    val entry: String? = null,
    /** What a person knows the entry by: "The Lighthouse Keepers (2019)", or a person's name. */
    val name: String? = null,
    val added: Int = 0,
    val removed: Int = 0,
    val changed: Int = 0,
    /** Some of the changed fields, e.g. `overview.en`, `episodes.ep-1234abcd.aired`. */
    val fields: List<String> = emptyList(),
)

/** One change reviewed: a line in the audit log. */
@Serializable
data class ReviewReport(
    val time: String,
    val base: String,
    val head: String,
    val actor: String,
    /** owner, trusted, import (the Import workflow), or contributor */
    val role: String,
    val event: String? = null,
    val files: List<FileChange>,
    val findings: List<Finding>,
) {
    val blocked get() = findings.any { it.severity == Severity.BLOCK }
}

/** The account the Import workflow commits as. */
const val IMPORT_BOT = "github-actions[bot]"

private val IMPORT_SOURCES = listOf(WIKIDATA, "wikipedia")
private val INFRASTRUCTURE = listOf(".github/", "tools/", "plugin/", "LICENSE", "LICENSES/", "CLAUDE.md", "build.gradle.kts", "settings.gradle.kts", "gradle/", "gradlew")

/** Runs git in [root]; null if it fails (a file that doesn't exist at that revision). */
private fun git(root: Path, vararg args: String): String? {
    val process = ProcessBuilder(listOf("git", *args)).directory(root.toFile()).redirectErrorStream(false).start()
    val out = process.inputStream.readBytes().decodeToString()
    process.errorStream.readBytes()
    process.waitFor(60, TimeUnit.SECONDS)
    return out.takeIf { process.exitValue() == 0 }
}

/**
 * Reviews the change from [base] to [head] (git revisions; [head] null for the working tree) made
 * by [actor], a GitHub login.
 */
/**
 * What review needs to check AI-written text against its source ([ungrounded]): the words that are
 * ordinary English, and the whole text of a Wikipedia article, for text condensed from more of the
 * article than the entry keeps. Without it, AI-written text isn't checked.
 */
class AiTextCheck(ordinary: () -> Set<String>, val article: (edition: String, title: String) -> String?) {
    val ordinary by lazy(ordinary)
}

fun review(root: Path, base: String, head: String?, actor: String, event: String? = null, ai: AiTextCheck? = null): ReviewReport {
    val names = git(root, "diff", "--name-status", "--no-renames", "-z", base, *listOfNotNull(head).toTypedArray())
        ?: error("git diff $base ${head ?: ""} failed: is $base a revision here?")
    val untracked = if (head == null) git(root, "ls-files", "--others", "--exclude-standard", "-z").orEmpty().split('\u0000').filter { it.isNotEmpty() }.map { "A" to it } else emptyList()
    val changes = names.split('\u0000').filter { it.isNotEmpty() }.chunked(2).map { it[0] to it[1] } + untracked

    fun at(revision: String?, file: String): String? =
        if (revision == null) root.resolve(file).toFile().takeIf { it.isFile }?.readText() else git(root, "show", "$revision:$file")

    val baseGovernance = governanceAt(at(base, "$GOVERNANCE_DIR/$TRUST_FILE"), at(base, "$GOVERNANCE_DIR/$LOCKS_FILE"))
    val role = when {
        baseGovernance.isOwner(actor) -> "owner"
        baseGovernance.mayOverride(actor) -> "trusted"
        actor == IMPORT_BOT -> "import"
        else -> "contributor"
    }
    val findings = mutableListOf<Finding>()
    val files = mutableListOf<FileChange>()
    var dataFiles = 0

    // An entry moved between data/ and full/ (Tiers.kt) is deleted from one and added to the other:
    // reviewed once, as a move, against its old file.
    fun entryPath(file: String) = ENTRY_FOLDERS.firstOrNull { file.startsWith("$it/") }?.let { file.substringAfter('/') }
        ?.takeIf { it.endsWith(".json") && Kind.entries.any { k -> k.folder != null && it.startsWith("${k.folder}/") } }
    val deletedEntries = changes.filter { it.first.startsWith("D") }.mapNotNull { (_, f) -> entryPath(f)?.let { it to f } }.toMap()
    val movedFrom = changes.filter { it.first.startsWith("A") }.mapNotNull { (_, f) -> entryPath(f)?.let { deletedEntries[it] }?.let { f to it } }.toMap()
    val movedAway = movedFrom.values.toSet()

    for ((status, file) in changes) {
        if (file in movedAway) continue
        val statusName = when {
            file in movedFrom -> "moved"
            else -> when (status.first()) { 'A' -> "added"; 'D' -> "deleted"; else -> "modified" }
        }
        when {
            file.startsWith("$GOVERNANCE_DIR/") -> {
                files += FileChange(file, statusName)
                if (role != "owner") findings += Finding(Severity.BLOCK, file, "only the owner may change $GOVERNANCE_DIR/ (locks and trusted people); changed by $actor")
                else findings += Finding(Severity.INFO, file, "governance changed by the owner")
            }
            file.startsWith("audit/") -> {
                files += FileChange(file, statusName)
                // The audit log is written only by the Audit workflow; anyone else changing it is tampering.
                if (actor != IMPORT_BOT) findings += Finding(if (role == "owner") Severity.WARN else Severity.BLOCK, file, "the audit log is written only by the Audit workflow; changed by $actor")
            }
            INFRASTRUCTURE.any { file.startsWith(it) } -> {
                files += FileChange(file, statusName)
                when (role) {
                    "owner" -> Unit
                    "trusted" -> findings += Finding(Severity.WARN, file, "workflows, tools or plugin changed by trusted $actor: check it")
                    else -> findings += Finding(Severity.BLOCK, file, "workflows, tools, plugin and licenses are changed only by the owner (or trusted people, with a warning); changed by $actor")
                }
            }
            entryPath(file) != null || (file.startsWith("data/") && file.endsWith(".json")) -> {
                dataFiles++
                val old = at(base, movedFrom[file] ?: file)?.let { runCatching { DataJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                val new = at(head, file)?.let { runCatching { DataJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                files += reviewEntry(file, statusName, old, new, role, actor, baseGovernance, findings, ai)
            }
            else -> files += FileChange(file, statusName)
        }
    }
    if (dataFiles > 50 && role == "contributor") findings += Finding(Severity.WARN, "data/", "$dataFiles entries changed at once by $actor")
    return ReviewReport(Instant.now().toString(), base, head ?: "working tree", actor, role, event, files, findings.sortedBy { it.severity })
}

private fun governanceAt(trust: String?, locks: String?): Governance = Governance(
    trust?.let { runCatching { DataJson.decodeFromString(Trust.serializer(), it) }.getOrNull() },
    locks?.let { runCatching { DataJson.decodeFromString(ListSerializer(Lock.serializer()), it) }.getOrNull() }.orEmpty(),
)

/** An entry's values by field (`title.en`, `episodes.<id>.aired`), each with the source its provenance names (null: a contributor's). */
internal fun values(entry: JsonObject?): Map<String, Pair<JsonElement, String?>> {
    if (entry == null) return emptyMap()
    val result = linkedMapOf<String, Pair<JsonElement, String?>>()
    fun add(prefix: String, obj: JsonObject) {
        val provenance = obj["provenance"].orEmptyObject()
        fun source(key: String) = provenance[key]?.jsonObject?.get("source")?.string()
        obj.forEach { (field, value) ->
            when {
                field in setOf("provenance", "sources", "id") -> Unit
                field == "episodes" && value is JsonArray -> value.forEach { ep ->
                    val o = ep as? JsonObject ?: return@forEach
                    add("${prefix}episodes.${o["id"]?.string()}.", o)
                }
                field == "contains" && value is JsonArray -> value.forEach { i ->
                    val item = i as? JsonObject ?: return@forEach
                    val ids = item["external_ids"].orEmptyObject()
                    val key = item["id"]?.string() ?: ids["wikidata"]?.string() ?: ids.entries.firstOrNull()?.let { "${it.key} ${it.value.string()}" }
                    result["${prefix}contains.$key"] = JsonObject(item - "source") to item["source"]?.string()
                }
                value is JsonObject && field in setOf("title", "overview", "premise", "tagline", "biography", "name", "content_ratings", "external_ids", "orderings", "orders") ->
                    value.forEach { (k, v) -> result["$prefix$field.$k"] = v to source("$field.$k") }
                else -> result["$prefix$field"] = value to source(field)
            }
        }
    }
    add("", entry)
    return result
}

private fun strings(json: JsonElement): List<String> = when (json) {
    is JsonPrimitive -> if (json.isString) listOf(json.content) else emptyList()
    is JsonArray -> json.flatMap(::strings)
    is JsonObject -> json.values.flatMap(::strings)
}

private fun isImportSource(source: String?) = source != null && IMPORT_SOURCES.any { sourceMatches(source, it) }

private fun reviewEntry(
    file: String,
    status: String,
    old: JsonObject?,
    new: JsonObject?,
    role: String,
    actor: String,
    governance: Governance,
    findings: MutableList<Finding>,
    ai: AiTextCheck? = null,
): FileChange {
    val entry = (new ?: old)?.get("id")?.string()
    val before = values(old)
    val after = values(new)
    val added = after.keys - before.keys
    val removed = before.keys - after.keys
    val changed = after.keys.filter { it in before && (before.getValue(it).first != after.getValue(it).first || before.getValue(it).second != after.getValue(it).second) }
    val mayOverride = role == "owner" || role == "trusted"
    val human = role != "import"

    if (entry != null && entry in governance.lockedIds && (added.isNotEmpty() || removed.isNotEmpty() || changed.isNotEmpty() || status == "deleted")) {
        if (mayOverride) findings += Finding(Severity.INFO, file, "locked entry $entry changed by $role $actor")
        else findings += Finding(Severity.BLOCK, file, "$entry is locked (complete and accurate): only the owner or trusted people may change it; changed by $actor")
    }
    if (status == "deleted" && old != null) {
        findings += Finding(if (mayOverride) Severity.INFO else Severity.WARN, file, "entry $entry deleted by $actor")
    }
    if (old != null && new != null && before.size >= 10 && removed.size * 5 > before.size) {
        findings += Finding(if (mayOverride) Severity.INFO else Severity.WARN, file, "${removed.size} of ${before.size} values removed from $entry")
    }
    val removedEpisodes = removed.mapNotNull { Regex("^episodes\\.([^.]+)\\.").find(it)?.groupValues?.get(1) }.toSet() -
        after.keys.mapNotNull { Regex("^episodes\\.([^.]+)\\.").find(it)?.groupValues?.get(1) }.toSet()
    if (removedEpisodes.size > 5) findings += Finding(if (mayOverride) Severity.INFO else Severity.WARN, file, "${removedEpisodes.size} episodes removed from $entry")

    for (key in added + changed) {
        val (value, source) = after.getValue(key)
        val (oldValue, oldSource) = before[key] ?: (null to null)
        // Text that could carry code (the validator rejects it too; this names who added it).
        val isHomepage = key == "homepage"
        strings(value).firstNotNullOfOrNull { unsafeText(it, linksAllowed = isHomepage) }?.let { findings += Finding(Severity.BLOCK, file, "$key: $it (added by $actor)") }
        // A website or trailer sends people somewhere else: a person's change gets a look.
        if (human && !mayOverride && (isHomepage || key.startsWith("trailers"))) {
            findings += Finding(Severity.WARN, file, "$key: set to $value by $actor; check where it leads")
        }
        // AI-written text names the source it was written from, rightly: it's checked against that source instead.
        val aiWritten = new?.get("provenance").orEmptyObject()[key].orEmptyObject()["ai_generated"]?.string() == "true"
        if (human && isImportSource(source) && !(aiWritten && ai != null)) {
            when {
                // Said to come from Wikidata/Wikipedia, but put there by a person: the credit would be false.
                source != oldSource -> findings += Finding(if (mayOverride) Severity.WARN else Severity.BLOCK, file, "$key: credited to $source by $actor; only imports credit sources (remove the provenance entry for your own values)")
                value != oldValue -> findings += Finding(if (mayOverride) Severity.WARN else Severity.BLOCK, file, "$key: changed by $actor but still credited to $source; remove its provenance entry so it's credited to the contributor")
            }
        }
        if (ai != null && new != null) aiTextFinding(key, new, ai, actor)?.let { findings += Finding(Severity.WARN, file, it) }
        if (oldValue != null && key.contains("external_ids.") && value != oldValue) {
            findings += Finding(if (mayOverride) Severity.INFO else Severity.WARN, file, "$key: changed from $oldValue to $value (matching ids decide which show a library gets)")
        }
    }
    for (key in removed) {
        // An import puts back what Wikidata says is in a collection, unless the record says not to.
        val item = key.removePrefix("contains.")
        if (human && item != key && status != "deleted" && isImportSource(before.getValue(key).second) && item !in new?.get("excluded").orEmptyArray().mapNotNull { it.string() }) {
            findings += Finding(Severity.WARN, file, "$key: taken out by $actor, but the next import would put it back; add it to excluded")
        }
        if (key.contains("external_ids.")) findings += Finding(if (mayOverride) Severity.INFO else Severity.WARN, file, "$key: removed by $actor")
        if (key.startsWith("orderings.") && !key.contains("episodes.")) findings += Finding(Severity.WARN, file, "$key: ordering removed; libraries may have it chosen")
    }
    val fields = (changed + added + removed).take(40)
    return FileChange(file, status, entry, displayName(new ?: old), added.size, removed.size, changed.size, fields)
}

/** A title or name to show for an entry, in English if it has one, with the year it came out. */
internal fun displayName(entry: JsonObject?): String? {
    if (entry == null) return null
    val names = (entry["title"] ?: entry["name"]) as? JsonObject ?: return null
    val name = (names["en"] ?: names[entry["original_language"]?.string()] ?: names.values.firstOrNull())?.string() ?: return null
    val released = entry["release_dates"].orEmptyArray().mapNotNull { (it as? JsonObject)?.get("date")?.string() }.minOrNull()
    val year = (entry["first_aired"]?.string() ?: released)?.take(4)
    return if (year == null) name else "$name ($year)"
}

/**
 * For AI-written text ([key] such as `premise.en`): what in it its source doesn't have, checked against
 * the text the entry keeps (the premise it was translated from, else the source edition's overview),
 * then, if something is missing, against the whole Wikipedia article. Null when it's all there.
 */
private fun aiTextFinding(key: String, entry: JsonObject, ai: AiTextCheck, actor: String): String? {
    val (field, lang) = key.split('.').takeIf { it.size == 2 && it[0] in AI_TEXT_FIELDS } ?: return null
    val provenance = entry["provenance"].orEmptyObject()[key].orEmptyObject()
    if (provenance["ai_generated"]?.string() != "true") return null
    val source = provenance["source"]?.string()?.takeIf { it.startsWith("wikipedia:") } ?: return null
    val edition = source.removePrefix("wikipedia:")
    val tag = WIKIPEDIA_EDITIONS[edition] ?: edition
    val text = entry[field].orEmptyObject()[lang]?.string() ?: return null
    fun stored(name: String) = entry[name].orEmptyObject()[tag]?.string()
    val sameLanguage = tag == lang
    val kept = listOfNotNull(if (sameLanguage) null else stored("premise"), stored("overview"), if (field != "premise") stored("premise") else null).joinToString("\n")
    val extra = (strings(entry["title"] ?: JsonObject(emptyMap())) + strings(entry["name"] ?: JsonObject(emptyMap())) + strings(entry["aliases"] ?: JsonArray(emptyList()))).joinToString("\n")
    var missing = ungrounded(text, kept, sameLanguage, ai.ordinary, extra)
    if (missing.isEmpty) return null
    val title = entry["sources"].orEmptyArray().mapNotNull { it as? JsonObject }
        .firstOrNull { it["source"]?.string() == source && it["id"]?.string()?.startsWith("List of ") == false }?.get("id")?.string()
    val article = title?.let { ai.article(edition, it) }
    if (article != null) missing = ungrounded(text, "$kept\n$article", sameLanguage, ai.ordinary, extra)
    if (missing.isEmpty) return null
    return "$key: AI-written from $source, but $missing ${if (article == null) "isn't in the text kept (the article couldn't be read)" else "isn't in its source"}; check it wasn't written from memory (added by $actor)"
}

/** How many names a line of the report lists before "and N more". */
private const val NAMES_SHOWN = 12

private fun listed(names: List<String>, shown: Int = NAMES_SHOWN): String =
    names.take(shown).joinToString() + if (names.size > shown) " and ${names.size - shown} more" else ""

/**
 * The report as Markdown, for a pull request, a run's summary or an alert (which GitHub emails):
 * what changed by name first, then the findings, the same one about several entries on one line.
 */
fun ReviewReport.markdown(): String = buildString {
    append("## Review of ${files.size} changed file(s) by $actor ($role)\n\n")
    val blocks = findings.count { it.severity == Severity.BLOCK }
    val warns = findings.count { it.severity == Severity.WARN }
    append(
        when {
            blocks > 0 -> "**Blocked:** $blocks problem(s) must be fixed"
            warns > 0 -> "**Needs a look:** $warns warning(s)"
            else -> "Nothing unusual found."
        },
    )
    append("\n\n")
    val entries = files.filter { it.entry != null }
    listOf("series" to "Series", "movies" to "Movies", "people" to "People", "collections" to "Collections").forEach { (folder, heading) ->
        val names = entries.filter { it.file.substringAfter('/').startsWith("$folder/") }.map { escapeMarkdown(it.name ?: it.entry!!) }.sorted()
        if (names.isNotEmpty()) append("**$heading (${names.size}):** ${listed(names)}\n\n")
    }
    if (findings.isNotEmpty()) {
        val byFile = entries.associateBy { it.file }
        append("| | What | Finding |\n| --- | --- | --- |\n")
        findings.groupBy { f -> f.severity to (byFile[f.file]?.entry?.let { f.message.replace(it, "the entry") } ?: f.message) }.forEach { (key, same) ->
            val (severity, message) = key
            val mark = when (severity) { Severity.BLOCK -> "⛔"; Severity.WARN -> "⚠️"; Severity.INFO -> "ℹ️" }
            val what = same.map { f -> byFile[f.file]?.name?.let(::escapeMarkdown) ?: "`${f.file}`" }.distinct()
            append("| $mark | ${listed(what)} | ${escapeMarkdown(message)} |\n")
        }
        append("\n")
    }
    if (entries.isNotEmpty()) {
        append("<details><summary>${entries.size} entr${if (entries.size == 1) "y" else "ies"} changed</summary>\n\n")
        append("| Name | Entry | Status | Added | Changed | Removed | Fields |\n| --- | --- | --- | --- | --- | --- | --- |\n")
        entries.take(300).forEach { c ->
            append("| ${escapeMarkdown(c.name.orEmpty())} | `${c.entry}` | ${c.status} | ${c.added} | ${c.changed} | ${c.removed} | ${escapeMarkdown(c.fields.take(8).joinToString())}${if (c.fields.size > 8) "…" else ""} |\n")
        }
        append("\n</details>\n")
    }
}

/** Text from the data, made safe to put in a Markdown table (it's shown on GitHub). */
private fun escapeMarkdown(text: String): String =
    text.replace("\\", "\\\\").replace("|", "\\|").replace("<", "&lt;").replace(">", "&gt;").replace("`", "\\`").replace("[", "\\[").replace("*", "\\*")
        .replace("@", "@\u200B").replace("\n", " ").take(500)
