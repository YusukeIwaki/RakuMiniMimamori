package io.github.yusukeiwaki.rakuminimimamori.shared

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.LruCache
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** Stores thumbnails on the phone and relays them only in signed, recipient-encrypted messages. */
class ProfileAvatars(
    context: Context,
    private val store: IdentityStore,
    private val identity: Identity,
    private val trusted: TrustedMembers,
    private val signaling: SignalingClient,
    private val memberId: () -> String?,
    private val onPhoto: () -> Unit,
) {
    private val directory = File(context.noBackupFilesDir, "profile-avatars")
    private val cache = LruCache<String, Bitmap>(16)
    private val replayGuard = ReplayGuard()
    private val sequence = AtomicLong(System.currentTimeMillis())
    @Volatile private var metadata = store.get(METADATA)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    var pendingOwnDigest: String?
        get() = memberId()?.let { store.get("pending_own_avatar:$it") }?.takeIf(digestPattern::matches)
        set(value) { memberId()?.let { store.put("pending_own_avatar:$it", value) } }

    var stagedDigest: String?
        get() = store.get("staged_avatar_digest")?.takeIf(digestPattern::matches)
        set(value) = store.put("staged_avatar_digest", value)

    fun matches(latest: JSONObject): Boolean {
        val current = metadata
        return current.length() == latest.length() &&
            current.keys().asSequence().all { current.optString(it) == latest.optString(it) }
    }

    fun bitmap(profileId: String): Bitmap? {
        val digest = if (profileId == memberId()) pendingOwnDigest ?: digestFor(profileId) else digestFor(profileId)
        return digest?.let {
            cache.get(it) ?: BitmapFactory.decodeFile(file(it).path)?.also { bitmap -> cache.put(it, bitmap) }
        }
    }

    @Synchronized fun replace(latest: JSONObject, published: Pair<String, String>? = null) {
        val updated = JSONObject(latest.toString())
        published?.let { (id, digest) -> updated.put(id, digest) }
        metadata = updated
        store.put(METADATA, updated.toString())
        val publishedDigests = updated.keys().asSequence().mapNotNull(::digestFor).toSet()
        if (stagedDigest in publishedDigests) stagedDigest = null
        val retained = publishedDigests + listOfNotNull(pendingOwnDigest, stagedDigest)
        directory.listFiles()?.filter { digestPattern.matches(it.name) && it.name !in retained }?.forEach {
            cache.remove(it.name)
            it.delete()
        }
    }

    fun keepOwnPhoto() {
        pendingOwnDigest = memberId()?.let(::digestFor)?.takeIf { file(it).exists() } ?: pendingOwnDigest
    }

    @Synchronized fun forget(profileId: String) {
        replace(JSONObject(metadata.toString()).apply { remove(profileId) })
    }

    @Synchronized fun clear() {
        stagedDigest = null
        replace(JSONObject())
    }

    @Synchronized fun markPublished(id: String, digest: String) = replace(metadata, id to digest)

    @Synchronized fun savePhoto(photo: ByteArray): String {
        require(isThumbnail(photo))
        val digest = digest(photo)
        if (!file(digest).exists()) {
            check(directory.isDirectory || directory.mkdirs()) { "Avatar directory is unavailable" }
            val file = AtomicFile(file(digest))
            val output = file.startWrite()
            try {
                output.write(photo)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }
        return digest
    }

    @Synchronized fun discardUnpublished(digest: String) {
        if (digest != pendingOwnDigest && digest != stagedDigest && metadata.keys().asSequence().none { digestFor(it) == digest }) {
            file(digest).delete()
        }
    }

    fun hasMissing(): Boolean = metadata.keys().asSequence().any {
        digestFor(it)?.let { digest -> !file(digest).exists() } == true
    }

    fun requestMissing() {
        val current = metadata
        for (id in current.keys()) {
            val digest = current.optString(id).takeIf(digestPattern::matches) ?: continue
            if (!file(digest).exists()) signaling.send(frame("avatar.request", id, digest))
        }
    }

    fun handles(message: JSONObject): Boolean =
        message.optString("type") == "avatar.request" || message.optString("type") == "avatar.payload"

    fun handle(message: JSONObject) {
        val profile = message.optString("profileId")
        val digest = digestFor(profile)?.takeIf { it == message.optString("digest") } ?: return
        val from = message.optString("from")
        val member = trusted.get(from) ?: return
        val me = memberId() ?: return
        when (message.optString("type")) {
            "avatar.request" -> {
                val photo = runCatching { file(digest).readBytes() }.getOrNull() ?: return
                val encrypted = SealedEnvelope.sealSigned(identity, me, member.encPub, KIND, digest,
                    sequence.incrementAndGet(), JSONObject().put("profileId", profile).put("photo", B64.encode(photo)))
                signaling.send(frame("avatar.payload", profile, digest).put("to", from).put("sealed", encrypted))
            }
            "avatar.payload" -> {
                if (file(digest).exists()) return
                val sealed = message.optString("sealed").takeIf { it.length in 1..65_536 } ?: return
                val opened = SealedEnvelope.openSigned(identity, sealed, KIND, trusted::signPubOf, replayGuard)
                if (opened.fromId != from || opened.callId != digest || opened.body.optString("profileId") != profile) return
                val photo = B64.decode(opened.body.getString("photo"))
                if (photo.size > MAX_BYTES || digest(photo) != digest) return
                val saved = synchronized(this) {
                    if (digestFor(profile) != digest || file(digest).exists()) false
                    else { savePhoto(photo); true }
                }
                if (saved) onPhoto()
            }
        }
    }

    private fun digestFor(id: String): String? = metadata.optString(id).takeIf(digestPattern::matches)
    private fun file(digest: String) = File(directory, digest)
    private fun frame(type: String, id: String, digest: String) =
        JSONObject().put("type", type).put("profileId", id).put("digest", digest)

    companion object {
        const val SIZE = 128
        const val MAX_BYTES = 24 * 1024
        private const val KIND = "avatar.photo"
        private const val METADATA = "profile_avatar_digests"
        private val digestPattern = Regex("[a-f0-9]{64}")

        internal fun digest(photo: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(photo).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun isThumbnail(photo: ByteArray): Boolean {
            if (photo.size !in 1..MAX_BYTES) return false
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(photo, 0, photo.size, bounds)
            return bounds.outMimeType == "image/jpeg" && bounds.outWidth == SIZE && bounds.outHeight == SIZE
        }
    }
}
