package io.github.yusukeiwaki.rakuminimimamori.shared

import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HPKE (RFC 9180) Base モード、単発メッセージ用 (SealBase / OpenBase 相当)。
 * スイート: DHKEM(P-256, HKDF-SHA256) / HKDF-SHA256 / AES-256-GCM。
 * 設計書は DHKEM(X25519) 指定だが、Android 9 の JCA には X25519 が無いため
 * P-256 に置き換えた。iOS 側は CryptoKit の P256_SHA256_AES_GCM_256 と相互運用できる。
 * 出力形式は enc(65B) || ciphertext で、RFC 9180 のテストベクタ A.3.1 と突き合わせて検証している。
 */
object Hpke {
    private const val KEM_ID = 0x0010
    private const val KDF_ID = 0x0001
    private const val AEAD_ID_AES256 = 0x0002
    private const val NH = 32

    data class KeySchedule(val key: ByteArray, val baseNonce: ByteArray)

    fun seal(
        recipientPublicPoint: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
        ephemeral: KeyPair = Ec256.generateKeyPair(),
    ): ByteArray {
        val (enc, sharedSecret) = encap(recipientPublicPoint, ephemeral)
        val schedule = keySchedule(sharedSecret, info, keyLen = 32, aeadId = AEAD_ID_AES256)
        return enc + aeadSeal(schedule.key, schedule.baseNonce, aad, plaintext)
    }

    fun open(
        recipientPrivateScalar: ByteArray,
        recipientPublicPoint: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        sealed: ByteArray,
    ): ByteArray {
        require(sealed.size > 65) { "sealed too short" }
        val enc = sealed.copyOfRange(0, 65)
        val ct = sealed.copyOfRange(65, sealed.size)
        val sharedSecret = decap(enc, recipientPrivateScalar, recipientPublicPoint)
        val schedule = keySchedule(sharedSecret, info, keyLen = 32, aeadId = AEAD_ID_AES256)
        return aeadOpen(schedule.key, schedule.baseNonce, aad, ct)
    }

    /** Encap。全テストから呼べるよう internal にしている。 */
    internal fun encap(recipientPublicPoint: ByteArray, ephemeral: KeyPair): Pair<ByteArray, ByteArray> {
        val enc = Ec256.publicToPoint(ephemeral.public as ECPublicKey)
        val dh = Ec256.ecdh(
            ephemeral.private as java.security.interfaces.ECPrivateKey,
            Ec256.publicFromPoint(recipientPublicPoint),
        )
        return enc to extractAndExpand(dh, enc + recipientPublicPoint)
    }

    internal fun decap(enc: ByteArray, recipientPrivateScalar: ByteArray, recipientPublicPoint: ByteArray): ByteArray {
        val dh = Ec256.ecdh(Ec256.privateFromScalar(recipientPrivateScalar), Ec256.publicFromPoint(enc))
        return extractAndExpand(dh, enc + recipientPublicPoint)
    }

    internal fun keySchedule(sharedSecret: ByteArray, info: ByteArray, keyLen: Int, aeadId: Int): KeySchedule {
        val suiteId = "HPKE".toByteArray() + i2osp(KEM_ID, 2) + i2osp(KDF_ID, 2) + i2osp(aeadId, 2)
        val pskIdHash = labeledExtract(ByteArray(0), suiteId, "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(ByteArray(0), suiteId, "info_hash", info)
        val context = byteArrayOf(0) + pskIdHash + infoHash
        val secret = labeledExtract(sharedSecret, suiteId, "secret", ByteArray(0))
        val key = labeledExpand(secret, suiteId, "key", context, keyLen)
        val baseNonce = labeledExpand(secret, suiteId, "base_nonce", context, 12)
        return KeySchedule(key, baseNonce)
    }

    internal fun aeadSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    internal fun aeadOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun extractAndExpand(dh: ByteArray, kemContext: ByteArray): ByteArray {
        val suiteId = "KEM".toByteArray() + i2osp(KEM_ID, 2)
        val eaePrk = labeledExtract(ByteArray(0), suiteId, "eae_prk", dh)
        return labeledExpand(eaePrk, suiteId, "shared_secret", kemContext, NH)
    }

    private fun labeledExtract(salt: ByteArray, suiteId: ByteArray, label: String, ikm: ByteArray): ByteArray =
        hkdfExtract(salt, "HPKE-v1".toByteArray() + suiteId + label.toByteArray() + ikm)

    private fun labeledExpand(prk: ByteArray, suiteId: ByteArray, label: String, info: ByteArray, len: Int): ByteArray =
        hkdfExpand(prk, i2osp(len, 2) + "HPKE-v1".toByteArray() + suiteId + label.toByteArray() + info, len)

    internal fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(NH) else salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    internal fun hkdfExpand(prk: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        var t = ByteArray(0)
        var okm = ByteArray(0)
        var counter = 1
        while (okm.size < len) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            okm += t
            counter++
        }
        return okm.copyOf(len)
    }

    private fun i2osp(value: Int, len: Int): ByteArray {
        val out = ByteArray(len)
        for (i in 0 until len) out[len - 1 - i] = (value shr (8 * i)).toByte()
        return out
    }
}
