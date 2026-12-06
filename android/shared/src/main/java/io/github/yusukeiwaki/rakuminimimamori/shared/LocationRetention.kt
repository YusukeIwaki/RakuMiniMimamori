package io.github.yusukeiwaki.rakuminimimamori.shared

object LocationRetention {
    const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1_000L
    private const val CLOCK_SKEW_MILLIS = 60_000L

    fun isRecent(measuredAt: Long, now: Long = System.currentTimeMillis()): Boolean =
        measuredAt > now - MAX_AGE_MILLIS && measuredAt <= now + CLOCK_SKEW_MILLIS
}
