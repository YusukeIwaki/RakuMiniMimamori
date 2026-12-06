package io.github.yusukeiwaki.rakuminimimamori

internal enum class GuardianInviteStage {
    NONE, REQUEST, QR, REVIEW, UNAVAILABLE;

    companion object {
        fun from(phase: String?, hasQr: Boolean, expired: Boolean): GuardianInviteStage {
            if (expired) return NONE
            return when (phase) {
                "requested" -> REQUEST
                "issued" -> if (hasQr) QR else UNAVAILABLE
                "claimed" -> if (hasQr) REVIEW else UNAVAILABLE
                else -> NONE
            }
        }
    }
}
