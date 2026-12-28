package dev.nitrate.metadata

import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GovernanceTest {
    private fun governed(trust: String = "{\n  \"owner\": \"owner-login\",\n  \"trusted\": [\n    {\n      \"github\": \"helper\",\n      \"added\": \"2026-12-06\"\n    }\n  ]\n}\n", locks: String = "[]\n"): Path {
        val root = repo()
        root.resolve(GOVERNANCE_DIR).createDirectories()
        root.resolve(GOVERNANCE_DIR).resolve(TRUST_FILE).writeText(trust)
        root.resolve(GOVERNANCE_DIR).resolve(LOCKS_FILE).writeText(locks)
        return root
    }

    @Test
    fun `the owner and trusted people may override, others may not`() {
        val gov = validate(governed()).database.governance
        assertTrue(gov.mayOverride("owner-login"))
        assertTrue(gov.mayOverride("OWNER-LOGIN"), "GitHub logins ignore case")
        assertTrue(gov.mayOverride("helper"))
        assertFalse(gov.mayOverride("stranger"))
        assertFalse(gov.mayOverride(null))
        assertTrue(gov.isOwner("owner-login"))
        assertFalse(gov.isOwner("helper"))
    }

    @Test
    fun `lock, unlock and trust commands keep the files valid`() {
        val root = governed()
        assertEquals("Locked $SERIES", lockEntry(root, SERIES, "owner-login", "Checked against the broadcast"))
        val result = validate(root)
        assertEquals(emptyList(), result.problems)
        assertEquals(setOf(SERIES), result.database.governance.lockedIds)
        assertEquals("Trusted someone", setTrusted(root, "someone", true, "Long-time editor"))
        assertTrue(validate(root).database.governance.mayOverride("someone"))
        assertEquals("Unlocked $SERIES", unlockEntry(root, SERIES))
        assertEquals(emptyList(), validate(root).problems)
        assertTrue(validate(root).database.governance.lockedIds.isEmpty())
    }

    @Test
    fun `bad governance files are reported`() {
        fun problems(root: Path) = validate(root).problems.map { it.message }
        assertTrue(problems(governed(locks = "[\n  {\n    \"entry\": \"tv-zzzzzzzz\",\n    \"locked\": \"2026-12-06\",\n    \"by\": \"owner-login\",\n    \"reason\": \"x\"\n  }\n]\n")).any { "no such entry" in it })
        assertTrue(problems(governed(locks = "[\n  {\n    \"entry\": \"$ALICE\",\n    \"locked\": \"2026-12-06\",\n    \"by\": \"owner-login\",\n    \"reason\": \"x\"\n  }\n]\n")).any { "only series, movies and collections" in it })
        assertTrue(problems(governed(trust = "{\n  \"owner\": \"not a login!\"\n}\n")).any { "not a GitHub login" in it })
    }

    @Test
    fun `locks are in the database`() {
        val root = governed()
        lockEntry(root, SERIES, "owner-login", "Complete")
        val out = root.resolve("out")
        build(validate(root).database, out, null)
        DriverManager.getConnection("jdbc:sqlite:${out.resolve(DATABASE_FILE)}").use { c ->
            c.createStatement().executeQuery("SELECT entity_id, reason FROM locks").use { r ->
                assertTrue(r.next())
                assertEquals(SERIES, r.getString(1))
                assertEquals("Complete", r.getString(2))
            }
        }
    }
}
