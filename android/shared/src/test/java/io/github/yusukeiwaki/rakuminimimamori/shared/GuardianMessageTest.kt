package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuardianMessageTest {
    @Test fun acceptsShortMessagesAndCountsUnicodeCharacters() {
        assertEquals("おかえり", GuardianMessage.normalize("  おかえり "))
        val maximum = "🌸".repeat(120)
        assertEquals(maximum, GuardianMessage.normalize(maximum))
        assertNull(GuardianMessage.normalize(maximum + "!"))
        assertNull(GuardianMessage.normalize("  "))
    }
}
