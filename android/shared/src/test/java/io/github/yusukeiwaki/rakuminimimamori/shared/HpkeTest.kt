package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPair
import java.security.interfaces.ECPublicKey

class HpkeTest {
    private fun hex(text: String): ByteArray =
        text.replace(Regex("\\s"), "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** RFC 9180 A.3.1 (DHKEM(P-256, HKDF-SHA256), HKDF-SHA256, AES-128-GCM) Base。 */
    @Test
    fun rfc9180_A31_base_vector() {
        val info = hex("4f6465206f6e2061204772656369616e2055726e")
        val skEm = hex("4995788ef4b9d6132b249ce59a77281493eb39af373d236a1fe415cb0c2d7beb")
        val pkEm = hex(
            "04a92719c6195d5085104f469a8b9814d5838ff72b60501e2c4466e5e67b32" +
                "5ac98536d7b61a1af4b78e5b7f951c0900be863c403ce65c9bfcb9382657222d18c4",
        )
        val pkRm = hex(
            "04fe8c19ce0905191ebc298a9245792531f26f0cece2460639e8bc39cb7f70" +
                "6a826a779b4cf969b8a0e539c7f62fb3d30ad6aa8f80e30f1d128aafd68a2ce72ea0",
        )
        val ephemeral = KeyPair(Ec256.publicFromPoint(pkEm), Ec256.privateFromScalar(skEm))
        // 自分で点へ戻しても一致すること (点の符号化の検証)
        assertEquals(pkEm.toHex(), Ec256.publicToPoint(ephemeral.public as ECPublicKey).toHex())

        val (enc, sharedSecret) = Hpke.encap(pkRm, ephemeral)
        assertEquals(pkEm.toHex(), enc.toHex())
        assertEquals("c0d26aeab536609a572b07695d933b589dcf363ff9d93c93adea537aeabb8cb8", sharedSecret.toHex())

        // A.3.1 のスケジュールは AES-128 (aead_id=1, 鍵長16) なのでテスト時だけ合わせる
        val schedule = Hpke.keySchedule(sharedSecret, info, keyLen = 16, aeadId = 1)
        assertEquals("868c066ef58aae6dc589b6cfdd18f97e", schedule.key.toHex())
        assertEquals("4e0bc5018beba4bf004cca59", schedule.baseNonce.toHex())

        val pt = hex("4265617574792069732074727574682c20747275746820626561757479")
        val aad = hex("436f756e742d30")
        val ct = Hpke.aeadSeal(schedule.key, schedule.baseNonce, aad, pt)
        assertEquals(
            "5ad590bb8baa577f8619db35a36311226a896e7342a6d836d8b7bcd2f20b6c7f" +
                "9076ac232e3ab2523f39513434",
            ct.toHex(),
        )
    }

    @Test
    fun sealOpenRoundtrip_andTamperFails() {
        val bob = Identity.generate()
        val sealed = Hpke.seal(B64.decode(bob.encPubB64), Identity.INFO, "kind".toByteArray(), "hello".toByteArray())
        val opened = Hpke.open(bob.encPrivateScalar(), B64.decode(bob.encPubB64), Identity.INFO, "kind".toByteArray(), sealed)
        assertEquals("hello", String(opened))

        val tampered = sealed.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 1).toByte()
        try {
            Hpke.open(bob.encPrivateScalar(), B64.decode(bob.encPubB64), Identity.INFO, "kind".toByteArray(), tampered)
            fail("tampered ciphertext must be rejected")
        } catch (expected: Exception) {
            // AEAD の検証失敗が正しい挙動
        }

        // AAD が違えば開けない
        try {
            Hpke.open(bob.encPrivateScalar(), B64.decode(bob.encPubB64), Identity.INFO, "other".toByteArray(), sealed)
            fail("wrong AAD must be rejected")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun signVerify_andFingerprint() {
        val alice = Identity.generate()
        val data = "offer-dtls-fingerprint".toByteArray()
        val sig = alice.sign(data)
        assertTrue(Identity.verify(alice.signPubB64, data, sig))
        assertFalse(Identity.verify(alice.signPubB64, "tampered".toByteArray(), sig))
        assertEquals(sha256Hex("${alice.signPubB64}.${alice.encPubB64}"), alice.fingerprint())
        // PKCS8 で保存し直しても同じ鍵になる
        val restored = Identity.fromPkcs8(alice.signPrivatePkcs8(), alice.signPubB64, alice.encPrivatePkcs8(), alice.encPubB64)
        assertTrue(Identity.verify(restored.signPubB64, data, restored.sign(data)))
        assertEquals(alice.fingerprint(), restored.fingerprint())
    }

    @Test
    fun keyList_requiresTrustedSignatureAndNewerVersion() {
        val parent = Identity.generate()
        val device = Identity.generate()
        val parentId = "parent-1"
        val members = listOf(
            MemberKeys(parentId, "parent", "ぱぱ", parent.signPubB64, parent.encPubB64, 0),
            MemberKeys("device-1", "device", "たろう", device.signPubB64, device.encPubB64, 0),
        )
        val body = KeyList.canonicalBody(2, members)
        val sig = mapOf(parentId to B64.encode(parent.sign(body.toByteArray())))
        val trusted = mapOf(parentId to parent.signPubB64)

        assertEquals(2, KeyList.verify(body, sig, trusted, currentVersion = 1).size)
        // 古い版は拒否
        try {
            KeyList.verify(body, sig, trusted, currentVersion = 2)
            fail("stale version must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
        // 知らない署名者は拒否
        val stranger = Identity.generate()
        val badSig = mapOf("stranger" to B64.encode(stranger.sign(body.toByteArray())))
        try {
            KeyList.verify(body, badSig, trusted + ("stranger" to stranger.signPubB64), currentVersion = 1)
            // stranger を trusted に足してしまった場合に限って通るのが仕様。ここでは trusted に含めないケースを確認:
        } catch (expected: IllegalArgumentException) {
        }
        try {
            KeyList.verify(body, badSig, trusted, currentVersion = 1)
            fail("untrusted signer must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun pairingMac_andReplayGuard() {
        val mac = PairingMac.compute("CODE1234", "p1", "sign", "enc")
        assertTrue(PairingMac.verify("CODE1234", "p1", "sign", "enc", mac))
        assertFalse(PairingMac.verify("WRONGCOD", "p1", "sign", "enc", mac))
        assertFalse(PairingMac.verify("CODE1234", "p1", "sign-swapped", "enc", mac))

        val now = 1_700_000_000_000
        val guard = ReplayGuard()
        assertTrue(guard.accept("a", "call.ice", "c1", seq = 0, ts = now, now = now))
        assertTrue(guard.accept("a", "call.ice", "c1", seq = 1, ts = now, now = now))
        assertFalse(guard.accept("a", "call.ice", "c1", seq = 1, ts = now, now = now)) // 再送
        assertFalse(guard.accept("a", "call.ice", "c1", seq = 5, ts = now - 10 * 60_000, now = now)) // 古い
        assertTrue(guard.accept("a", "call.ice", "c2", seq = 0, ts = now, now = now)) // 別の通話
    }
}
