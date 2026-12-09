package org.frc2713.hawknet.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.Inflater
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
    const val PBKDF2_ITERATIONS = 600_000
    const val MIN_PASSPHRASE_LENGTH = 12
    const val MIN_PASSPHRASE_UNIQUE_CHARS = 4
    private val PBKDF2_SALT = "hawknet-v1-channel-key-derivation".toByteArray(Charsets.UTF_8)
    private val CHANNEL_ID_DOMAIN = "hawknet-v1-channel-id:".toByteArray(Charsets.UTF_8)

    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    const val MIN_SEALED_PAYLOAD_BYTES = GCM_IV_BYTES + GCM_TAG_BYTES

    /**
     * Upper bound of an encoded Record plaintext:
     * 1B typeLen + 64B type + 1B originLen + 32B origin + 32 KB JSON.
     */
    const val MAX_PLAINTEXT_BYTES = 1 + HawkNetProtocol.MAX_RECORD_TYPE_BYTES + 1 + 32 +
        HawkNetProtocol.MAX_RECORD_JSON_BYTES

    /** Production randomness source; callers may pass a different [Random] only from internal code. */
    private val secureRandom: Random = SecureRandom()

    private val deflaters = ThreadLocal.withInitial { Deflater(Deflater.BEST_COMPRESSION, true) }
    private val inflaters = ThreadLocal.withInitial { Inflater(true) }

    fun generateChannelKey(random: Random = secureRandom): ByteArray {
        return ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES).also { random.nextBytes(it) }
    }

    /** Generates a version 4 (random) Record UUID string from [random], matching [java.util.UUID.randomUUID]'s layout. */
    fun generateRecordUuid(random: Random = secureRandom): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        val buf = ByteBuffer.wrap(bytes)
        return java.util.UUID(buf.long, buf.long).toString()
    }

    fun deriveKeyFromPassphrase(passphrase: String): ByteArray {
        val trimmed = passphrase.trim()
        require(trimmed.isNotEmpty()) { "Channel passphrase must not be blank" }
        require(trimmed.length >= MIN_PASSPHRASE_LENGTH) {
            "Channel passphrase must be at least $MIN_PASSPHRASE_LENGTH non-padded characters; " +
                "prefer random 256-bit keys via createChannel() and QR Channel Invites"
        }
        require(trimmed.filterNot { it.isWhitespace() }.toSet().size >= MIN_PASSPHRASE_UNIQUE_CHARS) {
            "Channel passphrase is too repetitive (requires at least $MIN_PASSPHRASE_UNIQUE_CHARS distinct non-whitespace characters)"
        }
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
        random: Random = secureRandom,
    ): RecordEnvelope {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        val encodedPlaintext = encodePlaintext(plaintext)
        val deflated = deflateIfSmaller(encodedPlaintext)
        val plaintextBytes = deflated ?: encodedPlaintext
        val effectiveFlags = if (deflated != null) {
            flags or HawkNetProtocol.ENVELOPE_FLAG_DEFLATE
        } else {
            flags and HawkNetProtocol.ENVELOPE_FLAG_DEFLATE.inv()
        }
        val iv = ByteArray(GCM_IV_BYTES).also { random.nextBytes(it) }

        val template = RecordEnvelope(
            protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
            flags = effectiveFlags,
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
        val sealedPayload = ByteArray(GCM_IV_BYTES + cipher.getOutputSize(plaintextBytes.size))
        System.arraycopy(iv, 0, sealedPayload, 0, GCM_IV_BYTES)
        val written = cipher.doFinal(plaintextBytes, 0, plaintextBytes.size, sealedPayload, GCM_IV_BYTES)
        val payload = if (GCM_IV_BYTES + written == sealedPayload.size) {
            sealedPayload
        } else {
            sealedPayload.copyOf(GCM_IV_BYTES + written)
        }

        return template.copy(payloadBytes = payload)
    }

    fun openEnvelope(keyBytes: ByteArray, envelope: RecordEnvelope): RecordPlaintext {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        require(envelope.payloadBytes.size >= MIN_SEALED_PAYLOAD_BYTES) {
            "Encrypted payload too short (${envelope.payloadBytes.size} bytes)"
        }
        val payload = envelope.payloadBytes

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
        )
        cipher.updateAAD(envelope.aadBytes())
        val decrypted = cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
        val plaintextBytes = if ((envelope.flags and HawkNetProtocol.ENVELOPE_FLAG_DEFLATE) != 0) {
            inflateBounded(decrypted, MAX_PLAINTEXT_BYTES)
        } else {
            decrypted
        }
        return decodePlaintext(plaintextBytes)
    }

    /** Raw DEFLATE (RFC 1951, no zlib/gzip header); returns null when compression would not shrink [input]. */
    private fun deflateIfSmaller(input: ByteArray): ByteArray? {
        val deflater = deflaters.get()
        deflater.reset()
        deflater.setInput(input)
        deflater.finish()
        // Only worth keeping if strictly smaller than the input.
        val out = ByteArray(input.size)
        var written = 0
        while (!deflater.finished()) {
            if (written == out.size) return null
            written += deflater.deflate(out, written, out.size - written)
        }
        return if (written < input.size) out.copyOf(written) else null
    }

    private fun inflateBounded(input: ByteArray, maxOutputBytes: Int): ByteArray {
        val inflater = inflaters.get()
        inflater.reset()
        inflater.setInput(input)
        var out = ByteArray(minOf(maxOutputBytes, maxOf(256, input.size * 4)))
        var written = 0
        while (!inflater.finished()) {
            if (written == out.size) {
                require(out.size < maxOutputBytes) { "Inflated plaintext exceeds $maxOutputBytes bytes" }
                out = out.copyOf(minOf(maxOutputBytes, out.size * 2))
            }
            val n = inflater.inflate(out, written, out.size - written)
            if (n == 0) {
                require(!inflater.needsInput() && !inflater.needsDictionary()) { "Truncated DEFLATE plaintext" }
            }
            written += n
        }
        require(inflater.remaining == 0) { "Trailing bytes after DEFLATE plaintext" }
        return if (written == out.size) out else out.copyOf(written)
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
        require(bytes.size >= 2) { "Truncated plaintext" }
        var pos = 0
        val typeLen = bytes[pos++].toInt() and 0xFF
        require(typeLen in 1..HawkNetProtocol.MAX_RECORD_TYPE_BYTES && bytes.size - pos >= typeLen + 1) {
            "Invalid recordType length"
        }
        val typeOffset = pos
        pos += typeLen
        val originLen = bytes[pos++].toInt() and 0xFF
        require(originLen in 1..32 && bytes.size - pos >= originLen) {
            "Invalid originPeerId length"
        }
        val originOffset = pos
        pos += originLen
        val jsonLen = bytes.size - pos
        require(jsonLen <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
            "Decrypted jsonPayload exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }
        return RecordPlaintext(
            recordType = String(bytes, typeOffset, typeLen, Charsets.UTF_8),
            originPeerId = String(bytes, originOffset, originLen, Charsets.UTF_8),
            jsonPayload = String(bytes, pos, jsonLen, Charsets.UTF_8),
        )
    }
}
