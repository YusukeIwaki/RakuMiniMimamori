package io.github.yusukeiwaki.rakuminimimamori.shared

internal object CallPreview {
    fun isOffered(requested: Boolean, sdp: String): Boolean =
        requested && sdp.lineSequence().any { line ->
            line.removeSuffix("\r").startsWith("m=video ") && line.split(' ').getOrNull(1)?.toIntOrNull()?.let { it > 0 } == true
        }

    fun canReceiveVideo(sdp: String): Boolean =
        isOffered(true, sdp) && videoDirection(sdp) !in setOf("sendonly", "inactive")

    fun videoDirection(sdp: String): String = sdp.lineSequence()
        .map { it.trimEnd() }
        .dropWhile { !it.startsWith("m=video ") }
        .drop(1)
        .takeWhile { !it.startsWith("m=") }
        .firstOrNull { it in setOf("a=sendonly", "a=recvonly", "a=sendrecv", "a=inactive") }
        ?.removePrefix("a=") ?: "none"
}
