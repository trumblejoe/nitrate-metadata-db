package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pictures on Wikimedia Commons: linked by file name, with a free license and whom to credit. */
class ImagesTest {
    private fun problems(root: java.nio.file.Path) = validate(root).problems.map { it.message }

    private fun assertProblem(root: java.nio.file.Path, fragment: String) {
        val found = problems(root)
        assertTrue(found.any { fragment in it }, "expected a problem containing \"$fragment\", got $found")
    }

    private val poster = Image(ImageKind.POSTER, "Example poster.jpg", "CC BY-SA 4.0", "Jane Photographer", 800, 1200)
    private val photo = Image(ImageKind.PHOTO, "Alice Example 2019.jpg", "CC BY 2.0", "John Bauld")

    @Test
    fun `pictures with a free license and a plain file name are accepted`() {
        val root = repo(
            series = listOf(EXAMPLE_SERIES.copy(images = listOf(poster, Image(ImageKind.LOGO, "Example logo.svg", "Public domain")))),
            people = listOf(alice.copy(images = listOf(photo)), bruno),
        )
        assertEquals(emptyList(), problems(root))
    }

    @Test
    fun `a picture needs a license we may link to, a Commons file name and the right kind`() {
        fun series(vararg images: Image) = repo(series = listOf(EXAMPLE_SERIES.copy(images = images.toList())))
        assertProblem(series(poster.copy(license = "CC BY-NC-SA 4.0")), "isn't one a CC BY-SA database may link to")
        assertProblem(series(poster.copy(file = "File:Example poster.jpg")), "not a Wikimedia Commons file name")
        assertProblem(series(poster.copy(file = "https://example.org/x.jpg")), "not a Wikimedia Commons file name")
        assertProblem(series(poster.copy(file = "Example.pdf")), "not a Wikimedia Commons file name")
        assertProblem(series(poster, poster), "listed twice")
        assertProblem(series(poster.copy(kind = ImageKind.PHOTO)), "doesn't belong here")
        assertProblem(repo(people = listOf(alice.copy(images = listOf(poster)), bruno)), "doesn't belong here")
        assertProblem(series(poster.copy(author = "<a href=x>Jane</a>")), "markup")
    }

    @Test
    fun `Commons' license names become the ones we store, and others are refused`() {
        assertEquals("CC BY-SA 4.0", commonsLicense("CC BY-SA 4.0"))
        assertEquals("CC BY-SA 3.0", commonsLicense("CC BY-SA 3.0 de"))
        assertEquals("CC BY 2.0", commonsLicense("CC-BY-2.0"))
        assertEquals("CC0", commonsLicense("CC0"))
        assertEquals("Public domain", commonsLicense("Public domain"))
        assertEquals("Public domain", commonsLicense("PD-textlogo"))
        assertNull(commonsLicense("CC BY-NC-SA 2.0"))
        assertNull(commonsLicense("GFDL"))
        assertNull(commonsLicense(null))
    }

    @Test
    fun `an author's markup is removed`() {
        assertEquals("John Bauld from Toronto, Canada", withoutMarkup("<a href=\"https://www.flickr.com/people/x\">John Bauld</a> from Toronto, Canada"))
        assertEquals("Tom & Jerry", withoutMarkup("Tom &amp; Jerry"))
    }
}
