package app.remotetv.android.brain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import app.remotetv.shared.KeyValueStore
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secret storage for the brain (TV token per host, gadget key pin, model-download token).
 * Values are AES-256-GCM encrypted with a non-exportable Android Keystore key and kept in
 * private SharedPreferences; backups are disabled in the manifest, so tokens never leave
 * the phone (addendum 4: each phone has its own TV token).
 *
 * Transient Keystore failures preserve the encrypted value for later retries.
 */
class KeystoreStore(context: Context) : KeyValueStore {
    private val prefs = context.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
    @Volatile private var cachedKey: SecretKey? = null

    override fun get(key: String): String? {
        val blob = prefs.getString(key, null) ?: return null
        return try {
            val bytes = Base64.decode(blob, Base64.NO_WRAP)
            if (bytes.size <= IV_LEN) {
                prefs.edit().remove(key).apply()
                return null
            }
            val iv = bytes.copyOfRange(0, IV_LEN)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(bytes, IV_LEN, bytes.size - IV_LEN), Charsets.UTF_8)
        } catch (e: Exception) {
            if (isPermanentDecryptFailure(e)) {
                // Key lost or ciphertext corrupted (e.g. device restore) -> treat as absent.
                clearCachedKey()
                prefs.edit().remove(key).apply()
            }
            null
        }
    }

    override fun put(key: String, value: String?) {
        if (value == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val out = cipher.iv + ct
        prefs.edit().putString(key, Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    fun keys(): Set<String> = prefs.all.keys

    @Synchronized
    private fun clearCachedKey() {
        cachedKey = null
    }

    @Synchronized
    private fun key(): SecretKey {
        cachedKey?.let { return it }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            cachedKey = it.secretKey
            return it.secretKey
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey().also { cachedKey = it }
    }

    companion object {
        const val ALIAS = "remotetv.store.v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12

        /** Only remove an encrypted preference when the ciphertext or key is provably permanently invalid.
         *  Transient Keystore binder/provider errors must preserve the stored blob for later retries. */
        internal fun isPermanentDecryptFailure(e: Throwable): Boolean = when (e) {
            is AEADBadTagException,
            is BadPaddingException,
            is KeyPermanentlyInvalidatedException,
            is InvalidKeyException,
            is IllegalArgumentException -> true
            else -> false
        }
    }
}
