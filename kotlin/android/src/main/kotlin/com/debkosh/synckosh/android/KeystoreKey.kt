package com.debkosh.synckosh.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.debkosh.synckosh.DataKey
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * KeystoreKey keeps a device's data key: sealed with AES-GCM under a key that the Android
 * Keystore holds and never lets out, in the app's private preferences. Another app, or a copy of
 * the app's files, can't open it. It keeps one data key per alias.
 */
public class KeystoreKey(context: Context, private val alias: String = "synckosh") {
    private val prefs = context.applicationContext.getSharedPreferences("synckosh.keystore", Context.MODE_PRIVATE)
    private val keyAlias = "synckosh.$alias"

    /** save keeps the data key, replacing any this alias held. */
    public fun save(key: DataKey) {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, wrapKey(create = true))
        val box = c.doFinal(key.bytes())
        val ok = prefs.edit()
            .putString("$alias.id", key.id)
            .putString("$alias.iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .putString("$alias.box", Base64.encodeToString(box, Base64.NO_WRAP))
            .commit()
        check(ok) { "KeystoreKey: the data key wasn't saved" }
    }

    /**
     * load returns the data key this alias holds, or null if none was saved. It is null too when
     * the Keystore no longer holds the key that sealed it, as when the app's preferences were
     * restored from a backup onto another phone: the device joins again with a passphrase.
     */
    public fun load(): DataKey? {
        val id = prefs.getString("$alias.id", null) ?: return null
        val iv = Base64.decode(prefs.getString("$alias.iv", null) ?: return null, Base64.NO_WRAP)
        val box = Base64.decode(prefs.getString("$alias.box", null) ?: return null, Base64.NO_WRAP)
        val wrap = wrapKey(create = false)
        if (wrap == null) {
            clear()
            return null
        }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, iv))
        val raw = c.doFinal(box)
        return try {
            DataKey.from(id, raw)
        } finally {
            raw.fill(0)
        }
    }

    /** clear forgets the data key and the Keystore key that sealed it, as when sync is turned off on this device. */
    public fun clear() {
        prefs.edit().remove("$alias.id").remove("$alias.iv").remove("$alias.box").commit()
        keyStore().deleteEntry(keyAlias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

    private fun wrapKey(create: Boolean): SecretKey? {
        (keyStore().getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        if (!create) return null
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        g.init(
            KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
