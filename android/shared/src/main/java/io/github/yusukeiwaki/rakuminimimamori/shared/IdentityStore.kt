package io.github.yusukeiwaki.rakuminimimamori.shared

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本人鍵とトークンの保管。秘密鍵は Android Keystore のマスター鍵 (AES-256-GCM) で
 * 包んで SharedPreferences に置く (設計書 6章: Tink の鍵セットを Keystore で包むのと同じ形)。
 */
class IdentityStore(context: Context, prefsName: String = "mimamori-identity") {
    private val prefs: SharedPreferences = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    @Synchronized
    fun identity(): Identity {
        val signPub = prefs.getString("sign_pub", null)
        val encPub = prefs.getString("enc_pub", null)
        val signPriv = prefs.getString("sign_priv_wrapped", null)
        val encPriv = prefs.getString("enc_priv_wrapped", null)
        if (signPub != null && encPub != null && signPriv != null && encPriv != null) {
            return Identity.fromPkcs8(unwrap(signPriv), signPub, unwrap(encPriv), encPub)
        }
        val created = Identity.generate()
        prefs.edit()
            .putString("sign_pub", created.signPubB64)
            .putString("enc_pub", created.encPubB64)
            .putString("sign_priv_wrapped", wrap(created.signPrivatePkcs8()))
            .putString("enc_priv_wrapped", wrap(created.encPrivatePkcs8()))
            .apply()
        return created
    }

    fun putSecret(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove("secret:$key") else putString("secret:$key", wrap(value.toByteArray()))
        }.apply()
    }

    @Synchronized
    fun adoptGuardianIdentity(identity: Identity, token: String) {
        check(prefs.edit().putString("sign_pub", identity.signPubB64).putString("enc_pub", identity.encPubB64)
            .putString("sign_priv_wrapped", wrap(identity.signPrivatePkcs8()))
            .putString("enc_priv_wrapped", wrap(identity.encPrivatePkcs8()))
            .putString("secret:jwt", wrap(token.toByteArray())).putBoolean("installation_pending", false).commit()) {
            "Could not save the linked device"
        }
    }

    fun getSecret(key: String): String? = prefs.getString("secret:$key", null)?.let { String(unwrap(it)) }

    fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }

    fun get(key: String): String? = prefs.getString(key, null)

    fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()
    fun getLong(key: String, default: Long = 0): Long = prefs.getLong(key, default)
    fun putInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
    fun getInt(key: String, default: Int = 0): Int = prefs.getInt(key, default)
    fun putBoolean(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
    fun getBoolean(key: String, default: Boolean = false): Boolean = prefs.getBoolean(key, default)

    fun clear() {
        check(prefs.edit().clear().commit()) { "Could not clear the app identity store" }
    }

    private fun wrap(data: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        return B64.encode(cipher.iv + cipher.doFinal(data))
    }

    private fun unwrap(wrappedB64: String): ByteArray {
        val wrapped = B64.decode(wrappedB64)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, wrapped.copyOfRange(0, 12)))
        return cipher.doFinal(wrapped.copyOfRange(12, wrapped.size))
    }

    private fun masterKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ALIAS = "mimamori.master"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
