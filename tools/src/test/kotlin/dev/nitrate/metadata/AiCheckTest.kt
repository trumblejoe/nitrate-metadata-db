package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiCheckTest {
    private val ordinary = setOf("war", "world", "keeper", "light")

    @Test
    fun `names and numbers must be in the source`() {
        val source = "Bane, un ancien membre de la Ligue, mène une attaque au-dessus de l'Ouzbékistan au XIXe siècle, en 1890."
        assertTrue(ungrounded("Bane leads an attack over Uzbekistan in the 19th century, in 1890.", source, sameLanguage = false, ordinary).isEmpty)
        assertEquals(listOf("1891"), ungrounded("Bane leads an attack in 1891.", source, sameLanguage = false, ordinary).numbers)
        // Numbers the source writes in words: ages, round thousands, decades.
        assertTrue(ungrounded("Mitsuha, 17, earns 10,000 yen in the 1970s.", "Mitsuha, dix-sept ans, gagne dix mille yens dans les années soixante-dix.", sameLanguage = false, ordinary).isEmpty)
        // A translation changes names rightly ("Pologne" is "Poland"), so only numbers are checked.
        assertTrue(ungrounded("In Poland, Bane attacks.", source, sameLanguage = false, ordinary).isEmpty)
    }

    @Test
    fun `text condensed in its source's language has the source's names`() {
        val source = "The Lighthouse Keepers follows Ada and Tom Reyes, keepers of a light in Cornwall from 3,000 BC."
        assertTrue(ungrounded("In Cornwall, the keepers Ada and Tom Reyes tend a light from 3000 BC.", source, sameLanguage = true, ordinary).isEmpty)
        val made = ungrounded("Ada and Tom Reyes, helped by their friend Spock, tend a Light after the World War of 2266.", source, sameLanguage = true, ordinary)
        assertEquals(listOf("Spock"), made.names)
        assertEquals(listOf("2266"), made.numbers)
        // Its titles count as source too.
        assertTrue(ungrounded("Ada tends Lighthouse Rock.", source, sameLanguage = true, ordinary, extra = "Lighthouse Rock").isEmpty)
    }
}
