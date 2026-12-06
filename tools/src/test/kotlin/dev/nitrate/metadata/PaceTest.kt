package dev.nitrate.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

class PaceTest {
    @Test
    fun `doubles after a 429 and eases back after successes`() {
        val pace = Pace(500, max = 4000)
        pace.slowDown()
        assertEquals(1000, pace.millis)
        repeat(5) { pace.slowDown() }
        assertEquals(4000, pace.millis)
        repeat(100) { pace.success() }
        assertEquals(500, pace.millis)
    }
}
