package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Premises: the story's setup from Wikipedia's premise sections, kept apart from the encyclopedic overview. */
class PremiseTest {
    private val en = PREMISE_HEADINGS.getValue("en")

    private fun article(vararg sections: Pair<String, String>) =
        "Lead paragraph about the production.\n\n" + sections.joinToString("\n\n") { (h, body) -> "$h\n$body" }

    @Test
    fun `the premise section's paragraphs are taken, and nothing after it`() {
        val text = article(
            "== Premise ==" to "A chef goes home to run the family shop.\nHis cousin is against it.",
            "== Cast ==" to "Someone plays the chef.",
        )
        assertEquals("A chef goes home to run the family shop.\n\nHis cousin is against it.", premiseSection(text, en))
    }

    @Test
    fun `paragraphs stop at a subsection and once the premise is long enough`() {
        val long = "x".repeat(500)
        assertEquals("Setup.", premiseSection(article("== Synopsis ==" to "Setup.\n=== Season 1 ===\nMore."), en))
        assertEquals("Setup.\n\n$long", premiseSection(article("== Premise ==" to "Setup.\n$long\n$long"), en))
    }

    @Test
    fun `no premise heading, a plot-length paragraph or another heading give none`() {
        assertNull(premiseSection(article("== Plot ==" to "The whole story."), en))
        assertNull(premiseSection(article("== Premise and world ==" to "World-building."), en))
        assertNull(premiseSection(article("=== Premise ===" to "Only a subsection."), en))
        assertNull(premiseSection(article("== Premise ==" to "y".repeat(1300)), en))
        assertNull(premiseSection(article("== Premise ==" to ""), en))
    }

    @Test
    fun `a series' overview or plot section gives only its first paragraph`() {
        val setup = SERIES_SETUP_HEADINGS.getValue("en")
        assertEquals("The setup.", premiseSection(article("== Plot ==" to "The setup.\nSeason one in detail."), setup, firstParagraphOnly = true))
    }

    @Test
    fun `text with markup or a link is left out`() {
        assertEquals("Fine.", premiseSection(article("== Premise ==" to "Fine.\nSee https://example.org for more."), en))
    }

    @Test
    fun `premises are checked like other text and may be AI-written`() {
        val ok = EXAMPLE_SERIES.copy(
            premise = mapOf("en" to "A setup."),
            sources = EXAMPLE_SERIES.sources + EntrySource("wikipedia:en", "Example", "2026-01-01"),
            provenance = EXAMPLE_SERIES.provenance + ("premise.en" to Provenance("wikipedia:en", aiGenerated = true)),
        )
        assertEquals(emptyList(), validate(repo(series = listOf(ok))).problems.map { it.message })
        val bad = validate(repo(series = listOf(EXAMPLE_SERIES.copy(premise = mapOf("english" to "<b>A setup.</b>"))))).problems.map { it.message }
        assertTrue(bad.any { "premise.english" in it && "language tag" in it }, "$bad")
        assertTrue(bad.any { "markup" in it }, "$bad")
    }

    @Test
    fun `a machine translation names its model, which must be known and AI-written`() {
        fun with(p: Provenance) = EXAMPLE_SERIES.copy(
            premise = mapOf("en" to "A setup."),
            sources = EXAMPLE_SERIES.sources + EntrySource("wikipedia:fr", "Exemple", "2026-01-01"),
            provenance = EXAMPLE_SERIES.provenance + ("premise.en" to p),
        )
        fun problems(p: Provenance) = validate(repo(series = listOf(with(p)))).problems.map { it.message }
        assertEquals(emptyList(), problems(Provenance("wikipedia:fr", aiGenerated = true, aiModel = "opus-mt")))
        assertTrue(problems(Provenance("wikipedia:fr", aiModel = "opus-mt")).any { "add ai_generated" in it })
        assertTrue(problems(Provenance("wikipedia:fr", aiGenerated = true, aiModel = "something")).any { "must be one of" in it })
    }

    @Test
    fun `filling premises reads the series' own article, not its episode list`() {
        val sources = listOf(
            EntrySource("wikidata", "Q8539", "2026-12-07"),
            EntrySource("wikipedia:en", "List of The Big Bang Theory episodes", "2026-12-07"),
            EntrySource("wikipedia:en", "The Big Bang Theory", "2026-12-07"),
        )
        assertEquals("The Big Bang Theory", mainArticle(sources, "en"))
        assertNull(mainArticle(sources.take(2), "en"))
    }
}
