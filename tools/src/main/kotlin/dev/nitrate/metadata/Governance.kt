package dev.nitrate.metadata

import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

// Who may change what. Two files under governance/, which only the owner may change (the review
// check blocks anyone else, and the Audit workflow puts such changes back):
//  - trusted.json: the owner's GitHub login, and the people the owner trusts to change locked
//    entries;
//  - locks.json: series and movies considered complete and accurate. Only the owner and trusted
//    people may change a locked entry; imports leave them alone. The review check (`nmdb review`)
//    enforces both on every pull request and every change to main, and the audit log records them.

/** Someone the owner trusts to change locked entries. */
@Serializable
data class TrustedPerson(
    /** Their GitHub login. */
    val github: String,
    val added: String,
    val note: String? = null,
)

/** governance/trusted.json. */
@Serializable
data class Trust(
    /** The repository owner's GitHub login: may always change everything. */
    val owner: String,
    val trusted: List<TrustedPerson> = emptyList(),
)

/** A locked series, movie or collection. */
@Serializable
data class Lock(
    val entry: String,
    val locked: String,
    /** The GitHub login of whoever locked it. */
    val by: String,
    val reason: String,
)

class Governance(val trust: Trust?, val locks: List<Lock>) {
    val lockedIds: Set<String> = locks.mapTo(hashSetOf()) { it.entry }

    /** Whether [login] (a GitHub login) may change locked entries and governance/. */
    fun mayOverride(login: String?): Boolean {
        if (login == null || trust == null) return false
        return login.equals(trust.owner, ignoreCase = true) || trust.trusted.any { it.github.equals(login, ignoreCase = true) }
    }

    fun isOwner(login: String?) = login != null && trust != null && login.equals(trust.owner, ignoreCase = true)

    companion object {
        val NONE = Governance(null, emptyList())
    }
}

const val GOVERNANCE_DIR = "governance"
const val TRUST_FILE = "trusted.json"
const val LOCKS_FILE = "locks.json"

/** A GitHub login: letters, digits and single hyphens, up to 39 characters; or an app, like `github-actions[bot]`. */
private val GITHUB_LOGIN = Regex("^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}(\\[bot])?$")

internal fun isGitHubLogin(login: String) = GITHUB_LOGIN.matches(login)

/** Reads governance/ under [root], adding what's wrong to [problems]. Entries named in locks must be among [entries]. */
internal fun loadGovernance(root: Path, entries: Set<String>?, problems: MutableList<Problem>): Governance {
    val dir = root.resolve(GOVERNANCE_DIR)
    if (!dir.exists()) return Governance.NONE
    fun fail(file: String, message: String) {
        problems += Problem("$GOVERNANCE_DIR/$file", message)
    }
    fun date(file: String, at: String, value: String) {
        if (runCatching { LocalDate.parse(value) }.isFailure) fail(file, "$at: not a date like 2026-12-06")
    }
    fun <T> read(file: String, serializer: kotlinx.serialization.KSerializer<T>): T? {
        val path = dir.resolve(file)
        if (!path.exists()) return null
        val text = path.readText()
        val value = runCatching { DataJson.decodeFromString(serializer, text) }.getOrElse {
            fail(file, "can't read: ${it.message?.lineSequence()?.first()}")
            return null
        }
        unsafeStrings(DataJson.parseToJsonElement(text)).forEach { (at, why) -> fail(file, "$at: $why") }
        if (canonical(serializer, value) != text) fail(file, "not in canonical form: run ./gradlew :tools:run --args=format")
        return value
    }

    val trust = read(TRUST_FILE, Trust.serializer())?.also { t ->
        if (!isGitHubLogin(t.owner)) fail(TRUST_FILE, "owner: not a GitHub login")
        val seen = hashSetOf<String>()
        t.trusted.forEach { p ->
            if (!isGitHubLogin(p.github)) fail(TRUST_FILE, "trusted ${p.github}: not a GitHub login")
            if (!seen.add(p.github.lowercase())) fail(TRUST_FILE, "trusted ${p.github}: listed twice")
            date(TRUST_FILE, "trusted ${p.github}: added", p.added)
        }
    }
    val locks = read(LOCKS_FILE, ListSerializer(Lock.serializer())).orEmpty().also { list ->
        val seen = hashSetOf<String>()
        list.forEach { l ->
            val at = "lock ${l.entry}"
            if (!isId(l.entry, Kind.SERIES) && !isId(l.entry, Kind.MOVIE) && !isId(l.entry, Kind.COLLECTION)) fail(LOCKS_FILE, "$at: only series, movies and collections are locked")
            else if (entries != null && l.entry !in entries) fail(LOCKS_FILE, "$at: no such entry in data/")
            if (!seen.add(l.entry)) fail(LOCKS_FILE, "$at: listed twice")
            if (!isGitHubLogin(l.by)) fail(LOCKS_FILE, "$at: by: not a GitHub login")
            date(LOCKS_FILE, "$at: locked", l.locked)
            if (l.reason.isBlank()) fail(LOCKS_FILE, "$at: reason: empty")
        }
        if (list.isNotEmpty() && trust == null) fail(LOCKS_FILE, "locks need $TRUST_FILE, which names the owner")
    }
    return Governance(trust, locks)
}

/** Locks [entry] (nmdb lock), recording [by] and [reason]. */
fun lockEntry(root: Path, entry: String, by: String, reason: String): String {
    val problems = mutableListOf<Problem>()
    val db = validate(root).database
    require(entry in db.series || entry in db.movies || entry in db.collections) { "no series, movie or collection $entry in data/" }
    val gov = loadGovernance(root, null, problems)
    require(problems.isEmpty()) { problems.joinToString("\n") }
    require(isGitHubLogin(by)) { "not a GitHub login: $by" }
    require(gov.trust != null) { "$GOVERNANCE_DIR/$TRUST_FILE is missing: it names the owner" }
    if (entry in gov.lockedIds) return "$entry is already locked"
    writeLocks(root, (gov.locks + Lock(entry, LocalDate.now().toString(), by, reason.trim())).sortedBy { it.entry })
    return "Locked $entry"
}

fun unlockEntry(root: Path, entry: String): String {
    val problems = mutableListOf<Problem>()
    val gov = loadGovernance(root, null, problems)
    require(problems.isEmpty()) { problems.joinToString("\n") }
    if (entry !in gov.lockedIds) return "$entry isn't locked"
    writeLocks(root, gov.locks.filter { it.entry != entry })
    return "Unlocked $entry"
}

/** Adds or removes a trusted person (nmdb trust / untrust). */
fun setTrusted(root: Path, login: String, trusted: Boolean, note: String? = null): String {
    val problems = mutableListOf<Problem>()
    val gov = loadGovernance(root, null, problems)
    require(problems.isEmpty()) { problems.joinToString("\n") }
    require(isGitHubLogin(login)) { "not a GitHub login: $login" }
    val trust = gov.trust ?: error("$GOVERNANCE_DIR/$TRUST_FILE is missing: it names the owner")
    val others = trust.trusted.filterNot { it.github.equals(login, ignoreCase = true) }
    val updated = if (trusted) others + TrustedPerson(login, LocalDate.now().toString(), note?.trim()?.ifEmpty { null }) else others
    writeGovernance(root, TRUST_FILE, Trust.serializer(), trust.copy(trusted = updated.sortedBy { it.github.lowercase() }))
    return if (trusted) "Trusted $login" else "No longer trusted: $login"
}

private fun writeLocks(root: Path, locks: List<Lock>) = writeGovernance(root, LOCKS_FILE, ListSerializer(Lock.serializer()), locks)

private fun <T> writeGovernance(root: Path, file: String, serializer: kotlinx.serialization.KSerializer<T>, value: T) {
    val dir = root.resolve(GOVERNANCE_DIR).also { it.createDirectories() }
    dir.resolve(file).writeText(canonical(serializer, value))
}
