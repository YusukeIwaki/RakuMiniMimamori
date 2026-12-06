package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationRetentionTest {
    @Test fun retainsOnlyTheLastDayWithLimitedClockSkew() {
        val now = 2_000_000_000_000L
        val cutoff = now - LocationRetention.MAX_AGE_MILLIS
        assertFalse(LocationRetention.isRecent(cutoff - 1, now))
        assertFalse(LocationRetention.isRecent(cutoff, now))
        assertTrue(LocationRetention.isRecent(cutoff + 1, now))
        assertTrue(LocationRetention.isRecent(now, now))
        assertFalse(LocationRetention.isRecent(now + 60_001, now))
    }
}
