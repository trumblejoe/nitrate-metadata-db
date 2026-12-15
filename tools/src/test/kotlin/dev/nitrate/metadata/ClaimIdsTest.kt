package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

/** A franchise's sequels on Wikidata often carry the franchise's own ids: only the first entry keeps each. */
class ClaimIdsTest {
    @Test
    fun `an id another entry has is left out, the rest are claimed`() {
        val owners = mutableMapOf(("tvdb" to "82832") to "tv-franchise")
        val taken = claimIds(owners, "tv-sequel", mapOf(WIKIDATA to "Q2", "tvdb" to "82832", "anidb" to "7001"))
        assertEquals(mapOf("tvdb" to "tv-franchise"), taken)
        assertEquals("tv-sequel", owners["anidb" to "7001"])
        assertEquals("tv-franchise", owners["tvdb" to "82832"])
        assertEquals(null, owners[WIKIDATA to "Q2"])
    }

    @Test
    fun `an entry imported again keeps its own ids, and a second sequel in the same run is refused too`() {
        val owners = mutableMapOf<Pair<String, String>, String>()
        assertEquals(emptyMap(), claimIds(owners, "tv-first", mapOf("tmdb" to "34109")))
        assertEquals(emptyMap(), claimIds(owners, "tv-first", mapOf("tmdb" to "34109")))
        assertEquals(mapOf("tmdb" to "tv-first"), claimIds(owners, "tv-second", mapOf("tmdb" to "34109")))
    }
}
