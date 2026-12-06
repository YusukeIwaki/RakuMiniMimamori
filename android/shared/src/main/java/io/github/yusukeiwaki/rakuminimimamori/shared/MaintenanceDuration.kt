package io.github.yusukeiwaki.rakuminimimamori.shared

object MaintenanceDuration {
    const val DEFAULT_MINUTES = 15
    val allowedMinutes = 1..240

    fun parse(input: String): Int? = input.trim().toIntOrNull()?.takeIf { it in allowedMinutes }
}
