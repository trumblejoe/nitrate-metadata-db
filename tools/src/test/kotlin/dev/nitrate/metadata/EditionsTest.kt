package dev.nitrate.metadata

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Home-video editions: contributors' facts about each disc release, and the best one there is. */
class EditionsTest {
    private fun problems(root: java.nio.file.Path) = validate(root).problems.map { it.message }

    private fun assertProblem(edition: Edition, fragment: String, key: String = "us-bluray") {
        val found = problems(repo(series = listOf(EXAMPLE_SERIES.copy(editions = mapOf(key to edition)))))
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private val uhd = Edition(
        format = DiscFormat.UHD_BLURAY, country = "US", regions = listOf("free"), released = "2021-11",
        resolution = Resolution.P2160, hdr = listOf(HdrFormat.DOLBY_VISION, HdrFormat.HDR10),
        audio = EditionAudio(AudioFormat.DOLBY_ATMOS, "7.1.4"), discs = 3, runtimeMinutes = 228,
        cutName = mapOf("en" to "Extended Edition"), cutDescription = mapOf("en" to "Twenty minutes of added scenes."),
        ordering = "aired",
    )
    private val dvd = Edition(DiscFormat.DVD, country = "GB", regions = listOf("2", "4"), resolution = Resolution.I576, audio = EditionAudio(AudioFormat.DOLBY_DIGITAL, "5.1"), discs = 4)

    @Test
    fun `editions are accepted when right, on series and movies`() {
        val root = repo(
            series = listOf(EXAMPLE_SERIES.copy(editions = mapOf("us-4k" to uhd, "uk-dvd" to dvd))),
            movies = listOf(movie.copy(editions = mapOf("us-4k" to uhd.copy(ordering = null)))),
        )
        assertEquals(emptyList(), problems(root))
    }

    @Test
    fun `keys are short hyphenated words`() = assertProblem(dvd, "keys are lower case", key = "UK DVD")

    @Test
    fun `regions belong to the format, and free stands alone`() {
        assertProblem(dvd.copy(regions = listOf("A")), "isn't a dvd region")
        assertProblem(uhd.copy(regions = listOf("9")), "isn't a uhd_bluray region")
        assertProblem(dvd.copy(regions = listOf("free", "2")), "free stands alone")
        assertProblem(dvd.copy(regions = listOf("2", "2")), "listed twice")
    }

    @Test
    fun `resolution fits the format`() {
        assertProblem(dvd.copy(resolution = Resolution.P1080), "can't hold 1080p")
        assertProblem(uhd.copy(resolution = Resolution.P1080), "can't hold 1080p")
        assertProblem(Edition(DiscFormat.BLURAY, resolution = Resolution.P2160), "can't hold 2160p")
    }

    @Test
    fun `only Ultra HD Blu-rays carry HDR`() {
        assertProblem(Edition(DiscFormat.BLURAY, hdr = listOf(HdrFormat.HDR10)), "only Ultra HD")
        assertProblem(uhd.copy(hdr = listOf(HdrFormat.HDR10, HdrFormat.HDR10)), "listed twice")
    }

    @Test
    fun `audio channels, disc counts, dates and countries are checked`() {
        assertProblem(dvd.copy(audio = EditionAudio(AudioFormat.DTS, "surround")), "not a layout")
        assertProblem(dvd.copy(discs = 0), "discs")
        assertProblem(dvd.copy(runtimeMinutes = 0), "runtime_minutes")
        assertProblem(dvd.copy(runtimeMinutes = 50_000), "runtime_minutes")
        assertProblem(dvd.copy(released = "2021-13"), "no month")
        assertProblem(dvd.copy(country = "UK1"), "not a country code")
    }

    @Test
    fun `a cut description needs a cut name`() = assertProblem(dvd.copy(cutDescription = mapOf("en" to "Longer.")), "needs a cut_name")

    @Test
    fun `a series edition follows one of its orderings, a movie's none`() {
        assertProblem(dvd.copy(ordering = "netflix"), "has no ordering netflix")
        val found = problems(repo(movies = listOf(movie.copy(editions = mapOf("us" to dvd.copy(ordering = "aired"))))))
        assertTrue(found.any { "only series editions" in it }, found.toString())
    }

    @Test
    fun `cut names are plain text`() = assertProblem(dvd.copy(cutName = mapOf("en" to "<b>Uncut</b>")), "markup")

    @Test
    fun `editions rank by resolution, then HDR, then audio`() {
        val bluray = Edition(DiscFormat.BLURAY, resolution = Resolution.P1080, audio = EditionAudio(AudioFormat.DTS_HD_MA, "5.1"))
        val hdr10 = uhd.copy(hdr = listOf(HdrFormat.HDR10))
        val ranks = rankEditions(mapOf("dvd" to dvd, "bluray" to bluray, "uhd-hdr10" to hdr10, "uhd-dv" to uhd, "unknown" to Edition(DiscFormat.BLURAY)))
        assertEquals(mapOf("uhd-dv" to 1, "uhd-hdr10" to 2, "bluray" to 3, "dvd" to 4, "unknown" to 5), ranks)
    }

    @Test
    fun `imports keep contributors' editions`() {
        fun json(s: Series): JsonObject = DataJson.encodeToJsonElement(Series.serializer(), s).jsonObject
        val old = EXAMPLE_SERIES.copy(editions = mapOf("us-4k" to uhd))
        val fresh = EXAMPLE_SERIES.copy(editions = emptyMap())
        val merged = DataJson.decodeFromJsonElement(Series.serializer(), ImportMerger(note = { }).merge(json(old), json(fresh), isSeries = true, what = "test"))
        assertEquals(mapOf("us-4k" to uhd), merged.editions)
    }
}
