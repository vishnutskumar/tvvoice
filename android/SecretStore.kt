package local.tvvoice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM credential store (zero external library dependency).
 * Generates a fresh IV per write and binds ciphertext to the credential [alias] via GCM AAD.
 * Never logs or exposes plaintext secrets in toString().
 */
internal class SecretStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasSecret(alias: String): Boolean = !prefs.getString(alias, null).isNullOrEmpty()

    fun saveSecret(alias: String, plaintext: String, persist: Boolean = false): Boolean {
        val trimmed = plaintext.trim()
        if (trimmed.isEmpty()) {
            deleteSecret(alias)
            return true
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))
            val packed = "v1:${Base64.encodeToString(iv, Base64.NO_WRAP)}:" +
                Base64.encodeToString(ciphertext, Base64.NO_WRAP)
            val editor = prefs.edit().putString(alias, packed)
            if (persist) {
                editor.commit()
            } else {
                editor.apply()
                true
            }
        } catch (err: GeneralSecurityException) {
            Log.w("TVVoice", "Failed to encrypt credential alias=$alias", err)
            false
        } catch (err: RuntimeException) {
            Log.w("TVVoice", "Failed to encrypt credential alias=$alias", err)
            false
        }
    }

    fun readSecret(alias: String): String? {
        val raw = prefs.getString(alias, null) ?: return null
        val parts = raw.split(':')
        if (parts.size != 3 || parts[0] != "v1") return null
        return try {
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(alias.toByteArray(StandardCharsets.UTF_8))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (err: GeneralSecurityException) {
            Log.w("TVVoice", "Credential decrypt failed for alias=$alias; re-entry required", err)
            null
        } catch (err: IllegalArgumentException) {
            null
        }
    }

    fun deleteSecret(alias: String) {
        prefs.edit().remove(alias).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "tvvoice.credentials.v1"
        private const val PREFS_NAME = "tvvoice_encrypted_secrets"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        const val MASKED_PLACEHOLDER = "••••••••••••"
    }
}
