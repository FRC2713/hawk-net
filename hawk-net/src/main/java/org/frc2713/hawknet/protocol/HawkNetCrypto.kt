package org.frc2713.hawknet.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class RecordPlaintext(
    val recordType: String,
    val originPeerId: String,
    val jsonPayload: String,
)

internal object HawkNetCrypto {
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 100_000
    private val PBKDF2_SALT = "hawknet-v1-channel-key-derivation".toByteArray(Charsets.UTF_8)
    private val CHANNEL_ID_DOMAIN = "hawknet-v1-channel-id:".toByteArray(Charsets.UTF_8)

    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    const val MIN_SEALED_PAYLOAD_BYTES = GCM_IV_BYTES + GCM_TAG_BYTES

    private val secureRandom = SecureRandom()

    fun generateChannelKey(): ByteArray {
        return ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES).also { secureRandom.nextBytes(it) }
    }

    fun deriveKeyFromPassphrase(passphrase: String): ByteArray {
        require(passphrase.isNotBlank()) { "Channel passphrase must not be blank" }
        val spec = PBEKeySpec(
            passphrase.toCharArray(),
            PBKDF2_SALT,
            PBKDF2_ITERATIONS,
            HawkNetProtocol.CHANNEL_KEY_BYTES * 8,
        )
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun deriveChannelId(keyBytes: ByteArray): ByteArray {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(CHANNEL_ID_DOMAIN)
        md.update(keyBytes)
        return md.digest().copyOf(HawkNetProtocol.CHANNEL_ID_BYTES)
    }

    fun deriveChannelIdHex(keyBytes: ByteArray): String = HawkNetProtocol.toHex(deriveChannelId(keyBytes))

    fun sealEnvelope(
        keyBytes: ByteArray,
        uuid: String,
        channelId: ByteArray,
        createdAtMs: Long,
        ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
        maxHops: Int = HawkNetProtocol.DEFAULT_MAX_HOPS,
        flags: Int = HawkNetProtocol.DEFAULT_ENVELOPE_FLAGS,
        plaintext: RecordPlaintext,
    ): RecordEnvelope {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        val plaintextBytes = encodePlaintext(plaintext)
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }

        val template = RecordEnvelope(
            protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
            flags = flags,
            channelId = channelId.copyOf(),
            uuid = uuid,
            createdAtMs = createdAtMs,
            ttlSec = ttlSec,
            maxHops = maxHops,
            hopCount = 0,
            payloadBytes = ByteArray(0),
        )

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        cipher.updateAAD(template.aadBytes())
        val ciphertextAndTag = cipher.doFinal(plaintextBytes)

        val sealedPayload = ByteArray(GCM_IV_BYTES + ciphertextAndTag.size)
        System.arraycopy(iv, 0, sealedPayload, 0, GCM_IV_BYTES)
        System.arraycopy(ciphertextAndTag, 0, sealedPayload, GCM_IV_BYTES, ciphertextAndTag.size)

        return template.copy(payloadBytes = sealedPayload)
    }

    fun openEnvelope(keyBytes: ByteArray, envelope: RecordEnvelope): RecordPlaintext {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        require(envelope.payloadBytes.size >= MIN_SEALED_PAYLOAD_BYTES) {
            "Encrypted payload too short (${envelope.payloadBytes.size} bytes)"
        }
        val iv = envelope.payloadBytes.copyOfRange(0, GCM_IV_BYTES)
        val ciphertextAndTag = envelope.payloadBytes.copyOfRange(GCM_IV_BYTES, envelope.payloadBytes.size)

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        cipher.updateAAD(envelope.aadBytes())
        val plaintextBytes = cipher.doFinal(ciphertextAndTag)
        return decodePlaintext(plaintextBytes)
    }

    /**
     * Plaintext binary layout inside AES-256-GCM ciphertext (big-endian):
     *   1B recordTypeLen | recordType UTF-8 | 1B originPeerIdLen | originPeerId UTF-8 | jsonPayload UTF-8
     */
    private fun encodePlaintext(plaintext: RecordPlaintext): ByteArray {
        val typeBytes = plaintext.recordType.toByteArray(Charsets.UTF_8)
        require(plaintext.recordType.isNotBlank() && typeBytes.size <= HawkNetProtocol.MAX_RECORD_TYPE_BYTES) {
            "recordType must be 1..${HawkNetProtocol.MAX_RECORD_TYPE_BYTES} non-blank UTF-8 bytes"
        }
        val originBytes = plaintext.originPeerId.toByteArray(Charsets.UTF_8)
        require(originBytes.isNotEmpty() && originBytes.size <= 32) {
            "originPeerId must be 1..32 UTF-8 bytes"
        }
        val jsonBytes = plaintext.jsonPayload.toByteArray(Charsets.UTF_8)
        require(jsonBytes.size <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
            "jsonPayload exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }

        return ByteBuffer.allocate(1 + typeBytes.size + 1 + originBytes.size + jsonBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(typeBytes.size.toByte())
            .put(typeBytes)
            .put(originBytes.size.toByte())
            .put(originBytes)
            .put(jsonBytes)
            .array()
    }

    private fun decodePlaintext(bytes: ByteArray): RecordPlaintext {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(buf.remaining() >= 2) { "Truncated plaintext" }
        val typeLen = buf.get().toInt() and 0xFF
        require(typeLen in 1..HawkNetProtocol.MAX_RECORD_TYPE_BYTES && buf.remaining() >= typeLen + 1) {
            "Invalid recordType length"
        }
        val typeBytes = ByteArray(typeLen)
        buf.get(typeBytes)
        val originLen = buf.get().toInt() and 0xFF
        require(originLen in 1..32 && buf.remaining() >= originLen) {
            "Invalid originPeerId length"
        }
        val originBytes = ByteArray(originLen)
        buf.get(originBytes)
        val jsonBytes = ByteArray(buf.remaining())
        buf.get(jsonBytes)
        require(jsonBytes.size <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
            "Decrypted jsonPayload exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }
        return RecordPlaintext(
            recordType = String(typeBytes, Charsets.UTF_8),
            originPeerId = String(originBytes, Charsets.UTF_8),
            jsonPayload = String(jsonBytes, Charsets.UTF_8),
        )
    }
}
