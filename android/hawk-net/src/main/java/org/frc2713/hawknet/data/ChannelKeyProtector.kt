package org.frc2713.hawknet.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and authenticates 32-byte Channel symmetric keys before persisting them in SQLite.
 */
internal interface ChannelKeyProtector {
    fun isWrapped(persistedBytes: ByteArray): Boolean
    fun wrap(channelIdHex: String, rawKeyBytes: ByteArray): ByteArray
    fun unwrap(channelIdHex: String, persistedBytes: ByteArray): ByteArray
}

/**
 * Wraps 32-byte Channel keys with AES-256-GCM using a key-encryption key supplied by [secretKeyProvider].
 *
 * Persisted layout: `MAGIC ("HNK1", 4B) || IV (12B) || ciphertext+tag (32B + 16B = 48B)` (64 bytes total).
 * `channelIdHex` UTF-8 bytes are bound as AAD so wrapped keys cannot be transplanted across rows.
 * Legacy 32-byte plaintext rows are unwrapped transparently so existing installs migrate without data loss.
 */
internal class AesGcmChannelKeyProtector(
    private val secretKeyProvider: () -> SecretKey,
) : ChannelKeyProtector {

    override fun isWrapped(persistedBytes: ByteArray): Boolean {
        if (persistedBytes.size < WRAPPED_HEADER_BYTES + GCM_TAG_BYTES + HawkNetProtocol.CHANNEL_KEY_BYTES) {
            return false
        }
        for (i in MAGIC.indices) {
            if (persistedBytes[i] != MAGIC[i]) return false
        }
        return true
    }

    override fun wrap(channelIdHex: String, rawKeyBytes: ByteArray): ByteArray {
        require(rawKeyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        // Let the provider (including AndroidKeyStore) generate a fresh random 12-byte GCM IV.
        cipher.init(Cipher.ENCRYPT_MODE, secretKeyProvider())
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_BYTES) {
            "Expected $GCM_IV_BYTES-byte GCM IV from key provider"
        }
        cipher.updateAAD(channelIdHex.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(rawKeyBytes)
        val out = ByteArray(MAGIC.size + GCM_IV_BYTES + ciphertext.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        System.arraycopy(iv, 0, out, MAGIC.size, GCM_IV_BYTES)
        System.arraycopy(ciphertext, 0, out, MAGIC.size + GCM_IV_BYTES, ciphertext.size)
        return out
    }

    override fun unwrap(channelIdHex: String, persistedBytes: ByteArray): ByteArray {
        if (!isWrapped(persistedBytes)) {
            require(persistedBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
                "Corrupt persisted channel key (${persistedBytes.size} bytes)"
            }
            return persistedBytes.copyOf()
        }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val ivOffset = MAGIC.size
        val ctOffset = MAGIC.size + GCM_IV_BYTES
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKeyProvider(),
            GCMParameterSpec(GCM_TAG_BITS, persistedBytes, ivOffset, GCM_IV_BYTES),
        )
        cipher.updateAAD(channelIdHex.toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(persistedBytes, ctOffset, persistedBytes.size - ctOffset)
        require(plaintext.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Unwrapped channel key has invalid length (${plaintext.size} bytes)"
        }
        return plaintext
    }

    companion object {
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private val MAGIC = byteArrayOf('H'.code.toByte(), 'N'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())
        private val WRAPPED_HEADER_BYTES = MAGIC.size + GCM_IV_BYTES
    }
}

/**
 * Obtains or generates a non-exportable AES-256-GCM key-encryption key inside AndroidKeyStore.
 */
internal object AndroidKeyStoreChannelKeyProvider {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS_PREFIX = "hawknet_channel_kek_v1_"
    private val keyGenLock = Any()

    fun forDatabase(databaseName: String): () -> SecretKey {
        val alias = ALIAS_PREFIX + databaseName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return { getOrCreateKey(alias) }
    }

    private fun getOrCreateKey(alias: String): SecretKey {
        synchronized(keyGenLock) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(alias, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }
    }
}
