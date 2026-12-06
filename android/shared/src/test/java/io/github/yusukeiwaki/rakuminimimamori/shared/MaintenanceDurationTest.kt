package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaintenanceDurationTest {
    @Test fun usesFifteenMinutesAndAcceptsValidDurations() {
        assertEquals(15, MaintenanceDuration.DEFAULT_MINUTES)
        assertEquals(1, MaintenanceDuration.parse("1"))
        assertEquals(20, MaintenanceDuration.parse(" 20 "))
        assertEquals(240, MaintenanceDuration.parse("240"))
    }

    @Test fun rejectsBlankAndOutOfRangeDurations() {
        for (value in listOf("", "zero", "-1", "0", "241", "999999999999")) {
            assertNull(MaintenanceDuration.parse(value))
        }
    }
}
