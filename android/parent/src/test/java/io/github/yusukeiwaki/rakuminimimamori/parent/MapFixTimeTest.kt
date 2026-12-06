package io.github.yusukeiwaki.rakuminimimamori.parent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MapFixTimeTest {
    @Test fun timeUsesMeasurementAndShowsDateAcrossLocalMidnight() {
        val japan = ZoneId.of("Asia/Tokyo")
        val now = Instant.parse("2026-12-06T15:05:00Z")
        val beforeMidnight = Instant.parse("2026-12-06T14:59:00Z").toEpochMilli()
        val afterMidnight = Instant.parse("2026-12-06T15:02:00Z").toEpochMilli()
        assertEquals("12/6 23:59", formatMapFixTime(beforeMidnight, now, japan))
        assertEquals("00:02", formatMapFixTime(afterMidnight, now, japan))
    }
}
