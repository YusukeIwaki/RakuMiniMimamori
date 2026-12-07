package io.github.yusukeiwaki.rakuminimimamori.ota

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class Release(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val bytes: Long,
    val sha256: String,
) {
    val key get() = "$versionCode-$sha256"

    fun json() = JSONObject().put("packageName", packageName).put("versionCode", versionCode)
        .put("versionName", versionName).put("bytes", bytes).put("sha256", sha256)

    companion object {
        fun parse(json: JSONObject, packageName: String, installed: Long): Release? {
            val code = (json.opt("versionCode") as? Number)?.toLong() ?: return null
            val bytes = (json.opt("bytes") as? Number)?.toLong() ?: return null
            val name = json.opt("versionName") as? String ?: return null
            val hash = json.opt("sha256") as? String ?: return null
            if (json.opt("packageName") != packageName || code <= installed || code !in 1..2_100_000_000 ||
                json.optDouble("versionCode") != code.toDouble() || json.optDouble("bytes") != bytes.toDouble() ||
                bytes !in 1..500L * 1024 * 1024 || name.isBlank() || name.length > 80 ||
                name.any { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() } ||
                !hash.matches(Regex("[0-9a-f]{64}"))) return null
            return Release(packageName, code, name, bytes, hash)
        }
    }
}

internal class InvalidApk(message: String) : IOException(message)

internal class ReleaseDownload(
    private val openRange: (Long, Long) -> RangeResponse,
    private val chunkBytes: Long = 4 * 1024 * 1024,
) {
    interface RangeResponse : AutoCloseable {
        val status: Int
        val contentRange: String?
        val stream: InputStream
    }

    suspend fun fetch(release: Release, partial: File) {
        val coroutine = currentCoroutineContext()
        if (partial.length() > release.bytes) partial.delete()
        val buffer = ByteArray(64 * 1024)
        var offset = partial.length()
        while (offset < release.bytes) {
            coroutine.ensureActive()
            val last = minOf(offset + chunkBytes, release.bytes) - 1
            openRange(offset, last).use { response ->
                if (response.status != 206 || response.contentRange != "bytes $offset-$last/${release.bytes}") {
                    throw IOException("Unexpected APK range response")
                }
                partial.outputStreamAtEnd().use { output ->
                    while (offset <= last) {
                        coroutine.ensureActive()
                        val count = response.stream.read(buffer, 0, minOf(buffer.size.toLong(), last - offset + 1).toInt())
                        if (count < 0) throw EOFException("APK transfer interrupted")
                        output.write(buffer, 0, count)
                        offset += count
                    }
                }
            }
        }
        if (fileHash(partial) != release.sha256) {
            partial.delete()
            throw InvalidApk("APK SHA-256 mismatch")
        }
    }

    private fun File.outputStreamAtEnd() = java.io.FileOutputStream(this, true)
}

internal suspend fun fileHash(file: File): String {
    val coroutine = currentCoroutineContext()
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    file.inputStream().use { stream ->
        while (true) {
            coroutine.ensureActive()
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
