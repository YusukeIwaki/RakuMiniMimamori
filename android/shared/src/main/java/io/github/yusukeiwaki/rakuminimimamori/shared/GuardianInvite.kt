package io.github.yusukeiwaki.rakuminimimamori.shared

import java.net.URI

data class GuardianInvite(val familyId: String, val deviceId: String, val code: String, val fingerprint: String) {
    fun toQr(): String = "mimamori://guardian?familyId=$familyId&deviceId=$deviceId&code=$code&fp=$fingerprint"

    companion object {
        private val id = Regex("[a-zA-Z0-9-]{1,64}")
        private val token = Regex("[a-zA-Z0-9_-]{43}")
        private val fingerprint = Regex("[a-f0-9]{64}")

        fun parse(text: String): GuardianInvite? = runCatching {
            val uri = URI(text.trim())
            if (uri.scheme != "mimamori" || uri.rawAuthority != "guardian" ||
                !uri.rawPath.isNullOrEmpty() || uri.rawFragment != null) return null
            val fields = uri.rawQuery?.split("&")?.map {
                val pair = it.split("=", limit = 2)
                require(pair.size == 2)
                pair[0] to pair[1]
            } ?: return null
            val params = fields.toMap()
            require(fields.size == 4 && params.size == 4)
            GuardianInvite(
                params.getValue("familyId").also { require(id.matches(it)) },
                params.getValue("deviceId").also { require(id.matches(it)) },
                params.getValue("code").also { require(token.matches(it)) },
                params.getValue("fp").also { require(fingerprint.matches(it)) },
            )
        }.getOrNull()
    }
}
