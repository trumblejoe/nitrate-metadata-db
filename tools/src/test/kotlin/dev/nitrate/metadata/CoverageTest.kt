package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject

class CoverageTest {
    @Test
    fun `coverage scores entries and lists what's missing`() {
        val full = coverage(EXAMPLE_SERIES, locked = false)
        val bare = coverage(EXAMPLE_SERIES.copy(overview = emptyMap(), credits = emptyList(), episodes = emptyList(), orderings = emptyMap()), locked = true)
        assertTrue(bare.score < full.score, "${bare.score} < ${full.score}")
        assertTrue(bare.locked)
        assertTrue(bare.gaps.any { it.field == "overview.en" })
        assertTrue(bare.gaps.any { it.field == "episodes" })
        val report = coverageReport(validate(repo()).database)
        assertEquals(2, report.size)
        assertTrue(coverageMarkdown(report, 10).contains("Least complete"))
        assertTrue(coverageCsv(report).lines().first().startsWith("id,kind,title,score"))
    }

    @Test
    fun `fields are compared with what the sources give now`() {
        val stored = EXAMPLE_SERIES.copy(
            overview = mapOf("en" to "Old words.", "de" to "Eigene Worte."),
            firstAired = "2019-03-01",
            provenance = mapOf("overview.en" to Provenance("wikipedia:en"), "first_aired" to Provenance("wikidata")),
        )
        val fresh = stored.copy(overview = mapOf("en" to "New words.", "de" to "Andere Worte.", "fr" to "Des mots."), firstAired = "2019-03-01")
        fun json(s: Series) = DataJson.encodeToJsonElement(Series.serializer(), s).jsonObject
        val byField = compareFields(json(stored), json(fresh.copy(provenance = fresh.provenance + ("overview.fr" to Provenance("wikipedia:fr"))))).associateBy { it.field }
        assertEquals("would_update", byField.getValue("overview.en").status)
        assertEquals("contributor_differs", byField.getValue("overview.de").status)
        assertEquals("would_add", byField.getValue("overview.fr").status)
        assertEquals("same", byField.getValue("first_aired").status)
        assertEquals("contributor", byField.getValue("overview.de").ourSource)
        val offline = compareFields(json(stored), null).associateBy { it.field }
        assertEquals("imported", offline.getValue("overview.en").status)
    }
}
