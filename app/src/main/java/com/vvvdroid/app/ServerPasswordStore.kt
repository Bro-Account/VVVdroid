package com.vvvdroid.app

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Remembers the optional server password encrypted under a key that never
 * leaves the Android Keystore.
 *
 * The ciphertext lives in the app-private `server_connection` preferences
 * (excluded from backup and transfer); a plaintext value written by earlier
 * builds is migrated on first read. Decryption failures are not fatal: a
 * reset Keystore makes the saved password unreadable, so it is dropped and
 * the dialog simply opens without it.
 */
object ServerPasswordStore {
    private const val TAG = "VVVdroid"
    private const val ENCRYPTED_KEY = "passwordEnc"
    private const val LEGACY_KEY = "password"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "vvvdroid-server-password"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12

    /** The saved password, or "". Migrates a legacy plaintext entry. */
    fun load(prefs: SharedPreferences): String {
        val stored = prefs.getString(ENCRYPTED_KEY, null)
        if (stored != null) {
            val decrypted = decrypt(stored)
            if (decrypted != null) return decrypted
            prefs.edit().remove(ENCRYPTED_KEY).apply()
        }
        val legacy = prefs.getString(LEGACY_KEY, "").orEmpty()
        if (legacy.isNotEmpty()) {
            save(prefs, legacy)
            return legacy
        }
        return ""
    }

    /** Stores [password] encrypted, or forgets it when empty. */
    fun save(prefs: SharedPreferences, password: String) {
        val editor = prefs.edit().remove(LEGACY_KEY)
        if (password.isEmpty()) {
            editor.remove(ENCRYPTED_KEY).apply()
            return
        }
        val encrypted = encrypt(password)
        if (encrypted != null) editor.putString(ENCRYPTED_KEY, encrypted)
        editor.apply()
    }

    private fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(generate = true))
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(out, Base64.NO_WRAP)
    } catch (e: Throwable) {
        Log.e(TAG, "Could not encrypt the server password", e)
        null
    }

    private fun decrypt(stored: String): String? = try {
        val raw = Base64.decode(stored, Base64.NO_WRAP)
        val key = key(generate = false)
        if (key == null || raw.size <= IV_BYTES) {
            null
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            String(
                cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES),
                Charsets.UTF_8,
            )
        }
    } catch (e: Throwable) {
        Log.e(TAG, "Could not decrypt the server password", e)
        null
    }

    private fun key(generate: Boolean): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        if (!generate) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
