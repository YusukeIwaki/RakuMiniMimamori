package io.github.yusukeiwaki.rakuminimimamori.shared

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/** P-256 の鍵と点の相互変換。HPKE (RFC 9180) の SerializePublicKey は非圧縮点 (65B)。 */
object Ec256 {
    val paramSpec: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun publicToPoint(key: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        copyPadded(key.w.affineX, out, 1)
        copyPadded(key.w.affineY, out, 33)
        return out
    }

    fun publicFromPoint(point: ByteArray): ECPublicKey {
        require(point.size == 65 && point[0] == 0x04.toByte()) { "invalid P-256 point" }
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), paramSpec)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    fun privateFromScalar(scalar: ByteArray): ECPrivateKey {
        val spec = ECPrivateKeySpec(BigInteger(1, scalar), paramSpec)
        return KeyFactory.getInstance("EC").generatePrivate(spec) as ECPrivateKey
    }

    /** ECDH の共有秘密。プロバイダ依存の先行ゼロ有無を吸収して 32B に正規化する。 */
    fun ecdh(privateKey: ECPrivateKey, publicKey: ECPublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        val secret = agreement.generateSecret()
        return when {
            secret.size == 32 -> secret
            secret.size > 32 -> secret.copyOfRange(secret.size - 32, secret.size)
            else -> ByteArray(32 - secret.size) + secret
        }
    }

    private fun copyPadded(value: BigInteger, out: ByteArray, offset: Int) {
        val bytes = value.toByteArray()
        val src = if (bytes.size > 32) bytes.copyOfRange(bytes.size - 32, bytes.size) else bytes
        System.arraycopy(src, 0, out, offset + (32 - src.size), src.size)
    }
}
