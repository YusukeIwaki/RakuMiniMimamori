package io.github.yusukeiwaki.rakuminimimamori.shared

data class GuardianMessage(val id: String, val text: String) {
    companion object {
        const val MAX_CHARACTERS = 120

        fun normalize(input: String): String? = input.trim().takeIf {
            it.isNotEmpty() && it.codePointCount(0, it.length) <= MAX_CHARACTERS
        }
    }
}
