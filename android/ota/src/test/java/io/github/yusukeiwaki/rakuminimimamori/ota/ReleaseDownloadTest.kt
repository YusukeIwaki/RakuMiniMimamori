package io.github.yusukeiwaki.rakuminimimamori.ota

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = "signed apk example".toByteArray()
    private val release = Release("mimamori", 2, "0.2", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

    @Test
    fun interruptedBodyResumesAcrossDownloaderInstancesAtLastWrittenByte() {
        val partial = folder.newFile()
        val interrupted = ReleaseDownload({ start, end ->
            assertEquals(0, start)
            response(start, end, bytes.copyOf(3))
        }, chunkBytes = 8)
        assertThrows(IOException::class.java) { runBlocking { interrupted.fetch(release, partial) } }
        assertEquals(3, partial.length())

        val offsets = mutableListOf<Long>()
        val resumed = ReleaseDownload({ start, end ->
            offsets += start
            response(start, end, bytes.copyOfRange(start.toInt(), end.toInt() + 1))
        }, chunkBytes = 8)
        runBlocking { resumed.fetch(release, partial) }
        assertEquals(listOf(3L, 11L), offsets)
        assertArrayEquals(bytes, partial.readBytes())
    }

    @Test
    fun ignoresFullBodyOrWrongContentRangeWithoutChangingPartial() {
        val partial = folder.newFile().apply { writeBytes(bytes.copyOf(3)) }
        for ((code, range) in listOf(200 to null, 206 to "bytes 2-17/18", 206 to "bytes 3-17/19")) {
            val downloader = ReleaseDownload({ _, _ -> Range(code, range, bytes) })
            assertThrows(IOException::class.java) { runBlocking { downloader.fetch(release, partial) } }
            assertArrayEquals(bytes.copyOf(3), partial.readBytes())
        }
    }

    @Test
    fun deletesCorruptCompleteFile() {
        val partial = folder.newFile().apply { writeBytes(ByteArray(bytes.size)) }
        val downloader = ReleaseDownload({ _, _ -> error("APK is already complete") })
        assertThrows(InvalidApk::class.java) { runBlocking { downloader.fetch(release, partial) } }
        assertFalse(partial.exists())
    }

    @Test
    fun rejectsWrongAppOldVersionsAndMalformedHashes() {
        val manifest = release.json()
        assertEquals(release, Release.parse(manifest, "mimamori", 1))
        assertNull(Release.parse(manifest, "different", 1))
        assertNull(Release.parse(manifest, "mimamori", 2))
        assertNull(Release.parse(manifest.put("versionCode", 2.5), "mimamori", 1))
        assertNull(Release.parse(release.json().put("sha256", "../wrong"), "mimamori", 1))
    }

    private fun response(start: Long, end: Long, data: ByteArray) =
        Range(206, "bytes $start-$end/${release.bytes}", data)

    private class Range(
        override val status: Int,
        override val contentRange: String?,
        data: ByteArray,
    ) : ReleaseDownload.RangeResponse {
        override val stream = ByteArrayInputStream(data)
        override fun close() = stream.close()
    }
}
