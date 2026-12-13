package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Content ratings from Wikidata, as the words Jellyfin's rating tables use. */
class RatingsTest {
    private fun item(vararg claims: Pair<String, String>) = WdEntity(
        "Q1", mapOf("en" to "Example"), emptyMap(),
        claims.groupBy({ it.first }, { Statement(WdValue.Item(it.second), emptyMap()) }),
        emptyMap(),
    )

    @Test
    fun `each country's rating item becomes Jellyfin's word for it`() {
        val e = item("P1657" to "Q18665339", "P1981" to "Q20644797", "P2629" to "Q4550895", "P3402" to "Q27915575")
        assertEquals(mapOf("DE" to "16", "GB" to "15", "RO" to "AP-12", "US" to "PG-13"), ratingsOf(e))
    }

    @Test
    fun `ratings with no current equivalent, and values that aren't ratings, are left out`() {
        // The US "GP" rating, France's "warning", and a person entered by mistake.
        assertTrue(ratingsOf(item("P1657" to "Q29841078", "P2758" to "Q23817739", "P5970" to "Q229184")).isEmpty())
    }

    @Test
    fun `every country is a valid country code, and every rating plain text`() {
        RATINGS.forEach { (country, rule) ->
            assertTrue(Regex("^[A-Z]{2}$").matches(country), country)
            rule.second.values.forEach { assertEquals(it, plainText(it), "$country $it") }
        }
    }
}
