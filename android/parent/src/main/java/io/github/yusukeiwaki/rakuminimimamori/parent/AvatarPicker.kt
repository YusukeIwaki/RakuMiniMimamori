package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.yusukeiwaki.rakuminimimamori.shared.ProfileAvatars
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun AppCompatActivity.avatarPicker(save: suspend (ByteArray) -> Unit) =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val photo = withContext(Dispatchers.IO) { thumbnail(contentResolver, uri) }
                save(photo)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(this@avatarPicker, "アイコンを保存できませんでした", Toast.LENGTH_LONG).show()
            }
        }
    }

private fun thumbnail(resolver: ContentResolver, uri: Uri): ByteArray {
    val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > 768) {
            decoder.setTargetSize(maxOf(1, info.size.width * 768L / longest).toInt(),
                maxOf(1, info.size.height * 768L / longest).toInt())
        }
    }
    val side = minOf(image.width, image.height)
    val square = Bitmap.createBitmap(image, (image.width - side) / 2, (image.height - side) / 2, side, side)
    val size = ProfileAvatars.SIZE
    val scaled = Bitmap.createScaledBitmap(square, size, size, true)
    val output = ByteArrayOutputStream()
    for (quality in listOf(88, 76, 62)) {
        output.reset()
        check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, output))
        if (output.size() <= ProfileAvatars.MAX_BYTES) return output.toByteArray()
    }
    error("Avatar thumbnail exceeds the size limit")
}
