package io.github.yusukeiwaki.rakuminimimamori.shared

import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object B64 {
    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
}

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun sha256Hex(text: String): String =
    sha256(text.toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * 端末/保護者の本人鍵。署名用と暗号化用の2つの P-256 鍵ペア (設計書 6章)。
 * 公開鍵は HPKE の非圧縮点 (65B) を Base64 化したものを wire 形式とする。
 */
class Identity(val signKeyPair: KeyPair, val encKeyPair: KeyPair) {
    val signPubB64: String = B64.encode(Ec256.publicToPoint(signKeyPair.public as ECPublicKey))
    val encPubB64: String = B64.encode(Ec256.publicToPoint(encKeyPair.public as ECPublicKey))

    fun fingerprint(): String = sha256Hex("$signPubB64.$encPubB64")

    fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").apply {
            initSign(signKeyPair.private)
            update(data)
        }.sign()

    fun sealTo(recipientEncPubB64: String, aad: String, plaintext: ByteArray): String =
        B64.encode(Hpke.seal(B64.decode(recipientEncPubB64), INFO, aad.toByteArray(), plaintext))

    fun open(aad: String, sealedB64: String): ByteArray =
        Hpke.open(encPrivateScalar(), B64.decode(encPubB64), INFO, aad.toByteArray(), B64.decode(sealedB64))

    fun encPrivateScalar(): ByteArray {
        val s = (encKeyPair.private as ECPrivateKey).s.toByteArray()
        return when {
            s.size == 32 -> s
            s.size > 32 -> s.copyOfRange(s.size - 32, s.size)
            else -> ByteArray(32 - s.size) + s
        }
    }

    fun signPrivatePkcs8(): ByteArray = signKeyPair.private.encoded
    fun encPrivatePkcs8(): ByteArray = encKeyPair.private.encoded

    companion object {
        val INFO = "mimamori/v1".toByteArray()

        fun generate(): Identity = Identity(Ec256.generateKeyPair(), Ec256.generateKeyPair())

        fun fromPkcs8(signPkcs8: ByteArray, signPubB64: String, encPkcs8: ByteArray, encPubB64: String): Identity {
            val kf = KeyFactory.getInstance("EC")
            val signPriv = kf.generatePrivate(PKCS8EncodedKeySpec(signPkcs8))
            val encPriv = kf.generatePrivate(PKCS8EncodedKeySpec(encPkcs8))
            return Identity(
                KeyPair(Ec256.publicFromPoint(B64.decode(signPubB64)), signPriv),
                KeyPair(Ec256.publicFromPoint(B64.decode(encPubB64)), encPriv),
            )
        }

        fun verify(signPubB64: String, data: ByteArray, signature: ByteArray): Boolean = try {
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(Ec256.publicFromPoint(B64.decode(signPubB64)))
                update(data)
            }.verify(signature)
        } catch (e: Exception) {
            false
        }
    }
}

data class MemberKeys(val id: String, val kind: String, val name: String, val signPub: String, val encPub: String, val callOrder: Int = 0)

/**
 * 家族の鍵リスト (設計書 6章)。body は改行区切りの正規形で、信頼済みの親の署名と
 * 版番号の前進を検証できたものだけを受け入れる。
 */
object KeyList {
    fun canonicalBody(version: Int, members: List<MemberKeys>): String {
        val lines = members.sortedBy { it.id }.joinToString("\n") { m ->
            "member=${m.id}|${m.kind}|${sanitize(m.name)}|${m.signPub}|${m.encPub}|${m.callOrder}"
        }
        return "mimamori-keylist-v1\nversion=$version\n$lines"
    }

    fun parseBody(body: String): Pair<Int, List<MemberKeys>> {
        val lines = body.split("\n")
        require(lines.firstOrNull() == "mimamori-keylist-v1") { "bad keylist header" }
        val version = lines.getOrNull(1)?.removePrefix("version=")?.toIntOrNull()
            ?: throw IllegalArgumentException("bad keylist version")
        val members = lines.drop(2).filter { it.startsWith("member=") }.map { line ->
            val p = line.removePrefix("member=").split("|")
            require(p.size == 6) { "bad member line" }
            MemberKeys(id = p[0], kind = p[1], name = p[2], signPub = p[3], encPub = p[4], callOrder = p[5].toIntOrNull() ?: 0)
        }
        return version to members
    }

    /** signatures: memberId -> Base64署名。trusted のいずれかの署名が正しく版が新しい場合のみ受理する。 */
    fun verify(body: String, signatures: Map<String, String>, trustedSignPubs: Map<String, String>, currentVersion: Int): List<MemberKeys> {
        val (version, members) = parseBody(body)
        require(version > currentVersion) { "stale keylist version: $version <= $currentVersion" }
        val ok = signatures.any { (by, sigB64) ->
            val pub = trustedSignPubs[by] ?: return@any false
            Identity.verify(pub, body.toByteArray(), B64.decode(sigB64))
        }
        require(ok) { "keylist has no trusted signature" }
        return members
    }

    private fun sanitize(name: String): String = name.replace("|", " ").replace("\n", " ").trim()
}

/** ペアリング時、親の公開鍵を一時コード由来鍵の MAC 付きで届ける (設計書 6章)。 */
object PairingMac {
    fun compute(code: String, parentId: String, signPub: String, encPub: String): String {
        val key = sha256("mimamori-pairing-v1:$code".toByteArray())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return B64.encode(mac.doFinal("$parentId|$signPub|$encPub".toByteArray()))
    }

    fun verify(code: String, parentId: String, signPub: String, encPub: String, macB64: String): Boolean =
        MessageDigest.isEqual(compute(code, parentId, signPub, encPub).toByteArray(), macB64.toByteArray())
}

/** 再送攻撃対策。kind+callId+送信者ごとに連番の後退を許さず、時刻も前後5分以内だけ通す。 */
class ReplayGuard(private val windowMs: Long = 5 * 60_000) {
    private val lastSeq = mutableMapOf<String, Long>()

    @Synchronized
    fun accept(fromId: String, kind: String, callId: String?, seq: Long, ts: Long, now: Long): Boolean {
        if (kotlin.math.abs(now - ts) > windowMs) return false
        val key = "$fromId|$kind|${callId ?: "-"}"
        val prev = lastSeq[key] ?: -1
        if (seq <= prev) return false
        lastSeq[key] = seq
        return true
    }
}
