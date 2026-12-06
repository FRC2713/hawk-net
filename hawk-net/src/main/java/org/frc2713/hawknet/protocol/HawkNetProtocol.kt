package org.frc2713.hawknet.protocol

import org.frc2713.hawknet.RelayWillingness
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class ServiceData(
    val protocolVersion: Int,
    val flags: Int,
    val peerIdHex: String,
    val digestHex: String,
) {
    val relayWillingness: RelayWillingness
        get() = HawkNetProtocol.decodeRelayWillingness(flags)
}

internal object HawkNetProtocol {
    val RX_CHAR_UUID: UUID = UUID.fromString("27130002-7268-7220-7363-6f7574696e67")
    val TX_CHAR_UUID: UUID = UUID.fromString("27130003-7268-7220-7363-6f7574696e67")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val PROTOCOL_VERSION = 1
    const val DEFAULT_SCAN_FLAGS = 0
    const val SCAN_FLAG_WILLINGNESS_MASK = 0x03
    const val SCAN_FLAG_RESERVED_MASK = 0x0C
    const val DEFAULT_ENVELOPE_FLAGS = 0
    const val DEFAULT_TTL_SEC = 7_200
    const val DEFAULT_MAX_HOPS = 8

    const val VERSION_FLAGS_BYTES = 1
    const val PEER_ID_BYTES = 4
    const val DIGEST_BYTES = 7
    const val SERVICE_DATA_BYTES = VERSION_FLAGS_BYTES + PEER_ID_BYTES + DIGEST_BYTES // 12 bytes
    const val CHANNEL_ID_BYTES = 8
    const val CHANNEL_DIGEST_BYTES = 8
    const val CHANNEL_KEY_BYTES = 32
    const val MANIFEST_INLINE_THRESHOLD = 32
    const val MANIFEST_BUCKET_COUNT = 16
    const val MANIFEST_BUCKET_HASH_BYTES = 4
    const val ALL_BUCKETS_MASK = 0xFFFF
    const val UNKNOWN_HOPS = 255
    const val MAX_ENCOUNTER_SCORE = 255
    const val SPRAY_MAX_HOPS = 2
    const val MAX_UUID_BYTES = 64
    const val MAX_RECORD_TYPE_BYTES = 64
    const val MAX_RECORD_JSON_BYTES = 32 * 1024
    const val MAX_ENVELOPE_PAYLOAD_BYTES = MAX_RECORD_JSON_BYTES + 1024

    // v1 frame header: 1B protocolVersion + 1B frameType + 2B transferId + 2B chunkIndex + 2B totalChunks
    const val FRAME_HEADER_BYTES = 8
    const val DEFAULT_MTU = 23
    const val REQUESTED_MTU = 517

    const val FRAME_MANIFEST: Byte = 0x01
    const val FRAME_WANT: Byte = 0x02
    const val FRAME_RECORD: Byte = 0x03
    const val FRAME_SYNC_DONE: Byte = 0x04
    const val FRAME_BUCKET_REQ: Byte = 0x05
    const val FRAME_BUCKET_UUIDS: Byte = 0x06

    fun computeStateDigest(sortedUuids: List<String>): ByteArray =
        sha256OverSortedUuids(sortedUuids).copyOf(DIGEST_BYTES)

    fun computeChannelDigest(uuids: Collection<String>): ByteArray {
        val sorted = if (uuids.isEmpty()) emptyList() else uuids.sorted()
        return sha256OverSortedUuids(sorted).copyOf(CHANNEL_DIGEST_BYTES)
    }

    fun bucketForUuid(uuid: String): Int {
        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(uuid.toByteArray(Charsets.UTF_8))
        return (hash[0].toInt() and 0xFF) ushr 4
    }

    fun computeBucketHashes(uuids: Collection<String>): List<Int> {
        val buckets = Array<MutableList<String>?>(MANIFEST_BUCKET_COUNT) { null }
        for (uuid in uuids) {
            val idx = bucketForUuid(uuid)
            val list = buckets[idx] ?: ArrayList<String>().also { buckets[idx] = it }
            list.add(uuid)
        }
        val result = ArrayList<Int>(MANIFEST_BUCKET_COUNT)
        for (i in 0 until MANIFEST_BUCKET_COUNT) {
            val bucket = buckets[i]
            val digest = if (bucket == null || bucket.isEmpty()) {
                sha256OverSortedUuids(emptyList())
            } else {
                bucket.sort()
                sha256OverSortedUuids(bucket)
            }
            result.add(ByteBuffer.wrap(digest, 0, MANIFEST_BUCKET_HASH_BYTES).order(ByteOrder.BIG_ENDIAN).int)
        }
        return result
    }

    private fun sha256OverSortedUuids(sortedUuids: List<String>): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (i in sortedUuids.indices) {
            if (i > 0) md.update('\n'.code.toByte())
            md.update(sortedUuids[i].toByteArray(Charsets.UTF_8))
        }
        return md.digest()
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun fromHex(hex: String): ByteArray {
        val normalized = hex.lowercase()
        require(normalized.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(normalized.length / 2)
        for (i in out.indices) {
            out[i] = normalized.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun encodeScanFlags(
        willingness: RelayWillingness,
        reservedFlags: Int = 0,
    ): Int {
        require((reservedFlags and SCAN_FLAG_WILLINGNESS_MASK) == 0 && reservedFlags in 0..0x0F) {
            "reservedFlags must only use bits 2..3 (0x00, 0x04, 0x08, 0x0C)"
        }
        return (reservedFlags and SCAN_FLAG_RESERVED_MASK) or (willingness.wireValue and SCAN_FLAG_WILLINGNESS_MASK)
    }

    fun decodeRelayWillingness(flags: Int): RelayWillingness =
        RelayWillingness.fromWireValue(flags and SCAN_FLAG_WILLINGNESS_MASK)

    fun encodeServiceData(
        peerIdBytes: ByteArray,
        stateDigest: ByteArray,
        flags: Int = DEFAULT_SCAN_FLAGS,
    ): ByteArray {
        require(peerIdBytes.size == PEER_ID_BYTES) { "peerId must be $PEER_ID_BYTES bytes" }
        require(stateDigest.size == DIGEST_BYTES) { "stateDigest must be $DIGEST_BYTES bytes" }
        require(flags in 0..0x0F) { "flags must fit in 4 bits (0..15)" }
        val versionAndFlags = ((PROTOCOL_VERSION and 0x0F) shl 4) or (flags and 0x0F)
        val out = ByteArray(SERVICE_DATA_BYTES)
        out[0] = versionAndFlags.toByte()
        System.arraycopy(peerIdBytes, 0, out, 1, PEER_ID_BYTES)
        System.arraycopy(stateDigest, 0, out, 1 + PEER_ID_BYTES, DIGEST_BYTES)
        return out
    }

    fun decodeServiceData(data: ByteArray): ServiceData? {
        if (data.size < SERVICE_DATA_BYTES) return null
        val versionAndFlags = data[0].toInt() and 0xFF
        val version = (versionAndFlags ushr 4) and 0x0F
        val flags = versionAndFlags and 0x0F
        if (version != PROTOCOL_VERSION) return null
        val peerIdHex = toHex(data.copyOfRange(1, 1 + PEER_ID_BYTES))
        val digestHex = toHex(data.copyOfRange(1 + PEER_ID_BYTES, SERVICE_DATA_BYTES))
        return ServiceData(
            protocolVersion = version,
            flags = flags,
            peerIdHex = peerIdHex,
            digestHex = digestHex,
        )
    }

    fun shouldInitiate(localPeerIdHex: String, remotePeerIdHex: String): Boolean {
        val local = localPeerIdHex.lowercase()
        val remote = remotePeerIdHex.lowercase()
        if (local == remote) return false
        val localBytes = fromHex(local)
        val remoteBytes = fromHex(remote)
        require(localBytes.size == PEER_ID_BYTES) { "localPeerId must be $PEER_ID_BYTES bytes" }
        require(remoteBytes.size == PEER_ID_BYTES) { "remotePeerId must be $PEER_ID_BYTES bytes" }
        val localIsHigher = local > remote
        val minBytes = if (localIsHigher) remoteBytes else localBytes
        val maxBytes = if (localIsHigher) localBytes else remoteBytes
        val md = MessageDigest.getInstance("SHA-256")
        md.update(minBytes)
        md.update(maxBytes)
        val higherInitiates = (md.digest()[0].toInt() and 0x01) == 1
        return localIsHigher == higherInitiates
    }

    fun gzip(input: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(input) }
        return bos.toByteArray()
    }

    fun gunzip(input: ByteArray, maxOutputBytes: Int = MAX_ENVELOPE_PAYLOAD_BYTES * 4): ByteArray {
        GZIPInputStream(ByteArrayInputStream(input)).use { gis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var total = 0
            while (true) {
                val n = gis.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxOutputBytes) { "Decompressed payload exceeds limit ($maxOutputBytes bytes)" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    fun crc32(bytes: ByteArray): Int {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value.toInt()
    }
}

internal data class RecordEnvelope(
    val protocolVersion: Int = HawkNetProtocol.PROTOCOL_VERSION,
    val flags: Int = HawkNetProtocol.DEFAULT_ENVELOPE_FLAGS,
    val channelId: ByteArray,
    val uuid: String,
    val createdAtMs: Long,
    val ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
    val maxHops: Int = HawkNetProtocol.DEFAULT_MAX_HOPS,
    val hopCount: Int = 0,
    val payloadBytes: ByteArray,
) {
    val channelIdHex: String
        get() = HawkNetProtocol.toHex(channelId)

    init {
        require(protocolVersion in 0..0xFF) { "protocolVersion must be 0..255" }
        require(flags in 0..0xFF) { "flags must be 0..255" }
        require(channelId.size == HawkNetProtocol.CHANNEL_ID_BYTES) {
            "channelId must be ${HawkNetProtocol.CHANNEL_ID_BYTES} bytes"
        }
        val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
        require(uuidBytes.isNotEmpty() && uuidBytes.size <= HawkNetProtocol.MAX_UUID_BYTES) {
            "uuid must be 1..${HawkNetProtocol.MAX_UUID_BYTES} UTF-8 bytes"
        }
        require(ttlSec >= 0) { "ttlSec must be non-negative" }
        require(maxHops in 0..0xFF) { "maxHops must be 0..255" }
        require(hopCount in 0..0xFF) { "hopCount must be 0..255" }
        require(payloadBytes.size <= HawkNetProtocol.MAX_ENVELOPE_PAYLOAD_BYTES) {
            "payloadBytes exceeds ${HawkNetProtocol.MAX_ENVELOPE_PAYLOAD_BYTES} bytes"
        }
    }

    /**
     * Exact immutable cleartext Envelope prefix bound as AES-256-GCM Associated Authenticated Data.
     * Layout (big-endian):
     *   1B protocolVersion | 1B flags | 8B channelId | 1B uuidLen | uuid UTF-8 |
     *   8B createdAtMs | 4B ttlSec | 1B maxHops
     */
    fun aadBytes(): ByteArray {
        val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
        val size = 1 + 1 + HawkNetProtocol.CHANNEL_ID_BYTES + 1 + uuidBytes.size + 8 + 4 + 1
        return ByteBuffer.allocate(size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(protocolVersion.toByte())
            .put(flags.toByte())
            .put(channelId)
            .put(uuidBytes.size.toByte())
            .put(uuidBytes)
            .putLong(createdAtMs)
            .putInt(ttlSec)
            .put(maxHops.toByte())
            .array()
    }

    /**
     * Full binary v1 Envelope wire layout (big-endian):
     *   aadBytes | 1B hopCount | 4B payloadLen | payloadBytes
     */
    fun toWireBytes(): ByteArray {
        val aad = aadBytes()
        return ByteBuffer.allocate(aad.size + 1 + 4 + payloadBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(aad)
            .put(hopCount.toByte())
            .putInt(payloadBytes.size)
            .put(payloadBytes)
            .array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RecordEnvelope) return false
        return protocolVersion == other.protocolVersion &&
            flags == other.flags &&
            channelId.contentEquals(other.channelId) &&
            uuid == other.uuid &&
            createdAtMs == other.createdAtMs &&
            ttlSec == other.ttlSec &&
            maxHops == other.maxHops &&
            hopCount == other.hopCount &&
            payloadBytes.contentEquals(other.payloadBytes)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + flags
        result = 31 * result + channelId.contentHashCode()
        result = 31 * result + uuid.hashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + ttlSec
        result = 31 * result + maxHops
        result = 31 * result + hopCount
        result = 31 * result + payloadBytes.contentHashCode()
        return result
    }

    companion object {
        fun fromWireBytes(bytes: ByteArray): RecordEnvelope {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            require(buf.remaining() >= 1 + 1 + HawkNetProtocol.CHANNEL_ID_BYTES + 1) { "Truncated envelope header" }
            val protocolVersion = buf.get().toInt() and 0xFF
            require(protocolVersion == HawkNetProtocol.PROTOCOL_VERSION) {
                "Unsupported envelope protocolVersion: $protocolVersion"
            }
            val flags = buf.get().toInt() and 0xFF
            val channelId = ByteArray(HawkNetProtocol.CHANNEL_ID_BYTES)
            buf.get(channelId)
            val uuidLen = buf.get().toInt() and 0xFF
            require(uuidLen in 1..HawkNetProtocol.MAX_UUID_BYTES && buf.remaining() >= uuidLen + 8 + 4 + 1 + 1 + 4) {
                "Invalid or truncated envelope UUID"
            }
            val uuidBytes = ByteArray(uuidLen)
            buf.get(uuidBytes)
            val uuid = String(uuidBytes, Charsets.UTF_8)
            val createdAtMs = buf.long
            val ttlSec = buf.int
            val maxHops = buf.get().toInt() and 0xFF
            val hopCount = buf.get().toInt() and 0xFF
            val payloadLen = buf.int
            require(payloadLen in 0..HawkNetProtocol.MAX_ENVELOPE_PAYLOAD_BYTES && buf.remaining() == payloadLen) {
                "Invalid envelope payload length: $payloadLen (remaining=${buf.remaining()})"
            }
            val payloadBytes = ByteArray(payloadLen)
            buf.get(payloadBytes)
            return RecordEnvelope(
                protocolVersion = protocolVersion,
                flags = flags,
                channelId = channelId,
                uuid = uuid,
                createdAtMs = createdAtMs,
                ttlSec = ttlSec,
                maxHops = maxHops,
                hopCount = hopCount,
                payloadBytes = payloadBytes,
            )
        }
    }
}

internal data class ChannelManifest(
    val channelIdHex: String,
    val isSubscribed: Boolean,
    val channelDigestHex: String,
    val uuids: List<String> = emptyList(),
    val bucketHashes: List<Int> = emptyList(),
    val minHopsToSubscriber: Int = if (isSubscribed) 0 else HawkNetProtocol.UNKNOWN_HOPS,
    val encounterScore: Int = if (isSubscribed) HawkNetProtocol.MAX_ENCOUNTER_SCORE else 0,
) {
    val isBucketed: Boolean
        get() = bucketHashes.isNotEmpty()

    init {
        require(channelIdHex.length == HawkNetProtocol.CHANNEL_ID_BYTES * 2) {
            "channelIdHex must be ${HawkNetProtocol.CHANNEL_ID_BYTES * 2} hex chars"
        }
        require(channelDigestHex.length == HawkNetProtocol.CHANNEL_DIGEST_BYTES * 2) {
            "channelDigestHex must be ${HawkNetProtocol.CHANNEL_DIGEST_BYTES * 2} hex chars"
        }
        require(minHopsToSubscriber in 0..0xFF) {
            "minHopsToSubscriber must be 0..255"
        }
        require(encounterScore in 0..0xFF) {
            "encounterScore must be 0..255"
        }
        require(bucketHashes.isEmpty() || bucketHashes.size == HawkNetProtocol.MANIFEST_BUCKET_COUNT) {
            "bucketHashes must be empty (inline) or ${HawkNetProtocol.MANIFEST_BUCKET_COUNT} entries (bucketed)"
        }
        require(!(isBucketed && uuids.isNotEmpty())) {
            "Bucketed ChannelManifest cannot carry inline uuids"
        }
    }

    companion object {
        fun fromUuids(
            channelIdHex: String,
            isSubscribed: Boolean,
            uuids: List<String>,
            inlineThreshold: Int = HawkNetProtocol.MANIFEST_INLINE_THRESHOLD,
            minHopsToSubscriber: Int = if (isSubscribed) 0 else HawkNetProtocol.UNKNOWN_HOPS,
            encounterScore: Int = if (isSubscribed) HawkNetProtocol.MAX_ENCOUNTER_SCORE else 0,
        ): ChannelManifest {
            val digestHex = HawkNetProtocol.toHex(HawkNetProtocol.computeChannelDigest(uuids))
            return if (uuids.size <= inlineThreshold) {
                ChannelManifest(
                    channelIdHex = channelIdHex,
                    isSubscribed = isSubscribed,
                    channelDigestHex = digestHex,
                    uuids = uuids,
                    minHopsToSubscriber = minHopsToSubscriber,
                    encounterScore = encounterScore,
                )
            } else {
                ChannelManifest(
                    channelIdHex = channelIdHex,
                    isSubscribed = isSubscribed,
                    channelDigestHex = digestHex,
                    bucketHashes = HawkNetProtocol.computeBucketHashes(uuids),
                    minHopsToSubscriber = minHopsToSubscriber,
                    encounterScore = encounterScore,
                )
            }
        }
    }
}

internal data class ChannelBucketRequest(
    val channelIdHex: String,
    val bucketBitmask: Int,
) {
    init {
        require(channelIdHex.length == HawkNetProtocol.CHANNEL_ID_BYTES * 2) {
            "channelIdHex must be ${HawkNetProtocol.CHANNEL_ID_BYTES * 2} hex chars"
        }
        require(bucketBitmask in 0..HawkNetProtocol.ALL_BUCKETS_MASK) {
            "bucketBitmask must fit in uint16 (0..0xFFFF)"
        }
    }
}

internal data class ChannelBucketUuids(
    val channelIdHex: String,
    val uuids: List<String>,
) {
    init {
        require(channelIdHex.length == HawkNetProtocol.CHANNEL_ID_BYTES * 2) {
            "channelIdHex must be ${HawkNetProtocol.CHANNEL_ID_BYTES * 2} hex chars"
        }
    }
}

internal sealed class HawkNetMessage {
    data class Manifest(val channels: List<ChannelManifest>) : HawkNetMessage()
    data class Want(val uuids: List<String>) : HawkNetMessage()
    data class Record(val envelope: RecordEnvelope) : HawkNetMessage()
    data object SyncDone : HawkNetMessage()
    data class BucketReq(val requests: List<ChannelBucketRequest>) : HawkNetMessage()
    data class BucketUuids(val channels: List<ChannelBucketUuids>) : HawkNetMessage()
}

internal object ManifestCodec {
    private const val FLAG_SUBSCRIBED = 0x01
    private const val FLAG_BUCKETED = 0x02

    /**
     * Binary v1 Bucketed Merkle Manifest layout (big-endian):
     *   2B channelCount (uint16)
     *   For each channel:
     *     8B channelId
     *     1B flags (bit 0 = isSubscribed, bit 1 = isBucketed)
     *     1B minHopsToSubscriber (uint8: 0 = subscribed, 1..7 = shortest known hops, 255 = unknown)
     *     1B encounterScore (uint8: 0..255 PRoPHET delivery predictability; 255 = subscribed)
     *     8B channelDigest
     *     If isBucketed == 0 (inline, uuidCount <= 32):
     *       4B uuidCount (int32)
     *       For each uuid:
     *         1B uuidLen (1..64) | uuidLen bytes UTF-8
     *     If isBucketed == 1 (bucketed, uuidCount > 32):
     *       64B bucketHashes (16 x 4B big-endian int32)
     */
    fun encode(channels: List<ChannelManifest>): ByteArray {
        require(channels.size <= 0xFFFF) { "Manifest channel count exceeds 65535" }
        val out = ByteArrayOutputStream()
        fun putShort(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun putInt(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        putShort(channels.size)
        for (ch in channels) {
            val idBytes = HawkNetProtocol.fromHex(ch.channelIdHex)
            require(idBytes.size == HawkNetProtocol.CHANNEL_ID_BYTES)
            val digestBytes = HawkNetProtocol.fromHex(ch.channelDigestHex)
            require(digestBytes.size == HawkNetProtocol.CHANNEL_DIGEST_BYTES)
            out.write(idBytes)
            var flags = 0
            if (ch.isSubscribed) flags = flags or FLAG_SUBSCRIBED
            if (ch.isBucketed) flags = flags or FLAG_BUCKETED
            out.write(flags)
            out.write(ch.minHopsToSubscriber and 0xFF)
            out.write(ch.encounterScore and 0xFF)
            out.write(digestBytes)
            if (ch.isBucketed) {
                for (bucketHash in ch.bucketHashes) {
                    putInt(bucketHash)
                }
            } else {
                putInt(ch.uuids.size)
                for (uuid in ch.uuids) {
                    val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
                    require(uuidBytes.isNotEmpty() && uuidBytes.size <= HawkNetProtocol.MAX_UUID_BYTES) {
                        "Manifest UUID length invalid: ${uuidBytes.size}"
                    }
                    out.write(uuidBytes.size)
                    out.write(uuidBytes)
                }
            }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): List<ChannelManifest> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(buf.remaining() >= 2) { "Truncated manifest header" }
        val channelCount = buf.short.toInt() and 0xFFFF
        val channels = ArrayList<ChannelManifest>(channelCount)
        for (i in 0 until channelCount) {
            require(buf.remaining() >= HawkNetProtocol.CHANNEL_ID_BYTES + 1 + 2 + HawkNetProtocol.CHANNEL_DIGEST_BYTES) {
                "Truncated manifest channel entry"
            }
            val idBytes = ByteArray(HawkNetProtocol.CHANNEL_ID_BYTES)
            buf.get(idBytes)
            val flags = buf.get().toInt() and 0xFF
            val isSubscribed = (flags and FLAG_SUBSCRIBED) != 0
            val isBucketed = (flags and FLAG_BUCKETED) != 0
            val minHopsToSubscriber = buf.get().toInt() and 0xFF
            val encounterScore = buf.get().toInt() and 0xFF
            val digestBytes = ByteArray(HawkNetProtocol.CHANNEL_DIGEST_BYTES)
            buf.get(digestBytes)
            val digestHex = HawkNetProtocol.toHex(digestBytes)

            if (isBucketed) {
                val bucketBytesNeeded = HawkNetProtocol.MANIFEST_BUCKET_COUNT * HawkNetProtocol.MANIFEST_BUCKET_HASH_BYTES
                require(buf.remaining() >= bucketBytesNeeded) { "Truncated manifest bucket hashes" }
                val hashes = ArrayList<Int>(HawkNetProtocol.MANIFEST_BUCKET_COUNT)
                for (b in 0 until HawkNetProtocol.MANIFEST_BUCKET_COUNT) {
                    hashes.add(buf.int)
                }
                channels.add(
                    ChannelManifest(
                        channelIdHex = HawkNetProtocol.toHex(idBytes),
                        isSubscribed = isSubscribed,
                        channelDigestHex = digestHex,
                        bucketHashes = hashes,
                        minHopsToSubscriber = minHopsToSubscriber,
                        encounterScore = encounterScore,
                    ),
                )
            } else {
                require(buf.remaining() >= 4) { "Truncated manifest inline uuidCount" }
                val uuidCount = buf.int
                require(uuidCount >= 0) { "Negative uuidCount in manifest" }
                val uuids = ArrayList<String>(uuidCount.coerceAtMost(1024))
                for (j in 0 until uuidCount) {
                    require(buf.remaining() >= 1) { "Truncated manifest UUID length" }
                    val uuidLen = buf.get().toInt() and 0xFF
                    require(uuidLen in 1..HawkNetProtocol.MAX_UUID_BYTES && buf.remaining() >= uuidLen) {
                        "Invalid manifest UUID length: $uuidLen"
                    }
                    val uuidBytes = ByteArray(uuidLen)
                    buf.get(uuidBytes)
                    uuids.add(String(uuidBytes, Charsets.UTF_8))
                }
                channels.add(
                    ChannelManifest(
                        channelIdHex = HawkNetProtocol.toHex(idBytes),
                        isSubscribed = isSubscribed,
                        channelDigestHex = digestHex,
                        uuids = uuids,
                        minHopsToSubscriber = minHopsToSubscriber,
                        encounterScore = encounterScore,
                    ),
                )
            }
        }
        require(!buf.hasRemaining()) { "Trailing bytes in manifest payload" }
        return channels
    }
}

internal object BucketCodec {
    /**
     * Binary FRAME_BUCKET_REQ (0x05) layout (big-endian):
     *   2B channelCount (uint16)
     *   For each channel:
     *     8B channelId | 2B bucketBitmask (uint16)
     */
    fun encodeRequest(requests: List<ChannelBucketRequest>): ByteArray {
        require(requests.size <= 0xFFFF) { "Bucket request channel count exceeds 65535" }
        val buf = ByteBuffer.allocate(2 + requests.size * (HawkNetProtocol.CHANNEL_ID_BYTES + 2))
            .order(ByteOrder.BIG_ENDIAN)
        buf.putShort((requests.size and 0xFFFF).toShort())
        for (req in requests) {
            val idBytes = HawkNetProtocol.fromHex(req.channelIdHex)
            require(idBytes.size == HawkNetProtocol.CHANNEL_ID_BYTES)
            buf.put(idBytes)
            buf.putShort((req.bucketBitmask and 0xFFFF).toShort())
        }
        return buf.array()
    }

    fun decodeRequest(bytes: ByteArray): List<ChannelBucketRequest> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(buf.remaining() >= 2) { "Truncated bucket request header" }
        val channelCount = buf.short.toInt() and 0xFFFF
        val expectedRemaining = channelCount * (HawkNetProtocol.CHANNEL_ID_BYTES + 2)
        require(buf.remaining() == expectedRemaining) {
            "Invalid bucket request size: expected $expectedRemaining, remaining ${buf.remaining()}"
        }
        val result = ArrayList<ChannelBucketRequest>(channelCount)
        for (i in 0 until channelCount) {
            val idBytes = ByteArray(HawkNetProtocol.CHANNEL_ID_BYTES)
            buf.get(idBytes)
            val mask = buf.short.toInt() and 0xFFFF
            result.add(ChannelBucketRequest(HawkNetProtocol.toHex(idBytes), mask))
        }
        return result
    }

    /**
     * Binary FRAME_BUCKET_UUIDS (0x06) layout (big-endian):
     *   2B channelCount (uint16)
     *   For each channel:
     *     8B channelId | 4B uuidCount (int32)
     *     For each uuid:
     *       1B uuidLen (1..64) | uuidLen bytes UTF-8
     */
    fun encodeUuids(channels: List<ChannelBucketUuids>): ByteArray {
        require(channels.size <= 0xFFFF) { "Bucket UUIDs channel count exceeds 65535" }
        val out = ByteArrayOutputStream()
        fun putShort(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun putInt(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        putShort(channels.size)
        for (ch in channels) {
            val idBytes = HawkNetProtocol.fromHex(ch.channelIdHex)
            require(idBytes.size == HawkNetProtocol.CHANNEL_ID_BYTES)
            out.write(idBytes)
            putInt(ch.uuids.size)
            for (uuid in ch.uuids) {
                val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
                require(uuidBytes.isNotEmpty() && uuidBytes.size <= HawkNetProtocol.MAX_UUID_BYTES) {
                    "Bucket UUID length invalid: ${uuidBytes.size}"
                }
                out.write(uuidBytes.size)
                out.write(uuidBytes)
            }
        }
        return out.toByteArray()
    }

    fun decodeUuids(bytes: ByteArray): List<ChannelBucketUuids> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(buf.remaining() >= 2) { "Truncated bucket UUIDs header" }
        val channelCount = buf.short.toInt() and 0xFFFF
        val channels = ArrayList<ChannelBucketUuids>(channelCount)
        for (i in 0 until channelCount) {
            require(buf.remaining() >= HawkNetProtocol.CHANNEL_ID_BYTES + 4) {
                "Truncated bucket UUIDs channel entry"
            }
            val idBytes = ByteArray(HawkNetProtocol.CHANNEL_ID_BYTES)
            buf.get(idBytes)
            val uuidCount = buf.int
            require(uuidCount >= 0) { "Negative uuidCount in bucket UUIDs" }
            val uuids = ArrayList<String>(uuidCount.coerceAtMost(1024))
            for (j in 0 until uuidCount) {
                require(buf.remaining() >= 1) { "Truncated bucket UUID length" }
                val uuidLen = buf.get().toInt() and 0xFF
                require(uuidLen in 1..HawkNetProtocol.MAX_UUID_BYTES && buf.remaining() >= uuidLen) {
                    "Invalid bucket UUID length: $uuidLen"
                }
                val uuidBytes = ByteArray(uuidLen)
                buf.get(uuidBytes)
                uuids.add(String(uuidBytes, Charsets.UTF_8))
            }
            channels.add(ChannelBucketUuids(HawkNetProtocol.toHex(idBytes), uuids))
        }
        require(!buf.hasRemaining()) { "Trailing bytes in bucket UUIDs payload" }
        return channels
    }
}

internal object FrameCodec {
    fun maxChunkPayloadForMtu(mtu: Int): Int {
        val attPayload = (mtu - 3).coerceIn(20, 512)
        return (attPayload - HawkNetProtocol.FRAME_HEADER_BYTES).coerceAtLeast(12)
    }

    fun encode(message: HawkNetMessage, transferId: Int, mtu: Int): List<ByteArray> {
        val frameType: Byte
        val bodyBytes: ByteArray

        when (message) {
            is HawkNetMessage.Manifest -> {
                frameType = HawkNetProtocol.FRAME_MANIFEST
                bodyBytes = wrapWithCrcAndGzip(ManifestCodec.encode(message.channels))
            }
            is HawkNetMessage.Want -> {
                frameType = HawkNetProtocol.FRAME_WANT
                bodyBytes = wrapWithCrcAndGzip(message.uuids.joinToString("\n").toByteArray(Charsets.UTF_8))
            }
            is HawkNetMessage.Record -> {
                frameType = HawkNetProtocol.FRAME_RECORD
                bodyBytes = wrapWithCrcAndGzip(message.envelope.toWireBytes())
            }
            HawkNetMessage.SyncDone -> {
                frameType = HawkNetProtocol.FRAME_SYNC_DONE
                bodyBytes = ByteArray(0)
            }
            is HawkNetMessage.BucketReq -> {
                frameType = HawkNetProtocol.FRAME_BUCKET_REQ
                bodyBytes = wrapWithCrcAndGzip(BucketCodec.encodeRequest(message.requests))
            }
            is HawkNetMessage.BucketUuids -> {
                frameType = HawkNetProtocol.FRAME_BUCKET_UUIDS
                bodyBytes = wrapWithCrcAndGzip(BucketCodec.encodeUuids(message.channels))
            }
        }

        if (bodyBytes.isEmpty()) {
            val frame = ByteArray(HawkNetProtocol.FRAME_HEADER_BYTES)
            writeHeader(frame, frameType, transferId, 0, 1)
            return listOf(frame)
        }

        val maxChunk = maxChunkPayloadForMtu(mtu)
        val totalChunks = (bodyBytes.size + maxChunk - 1) / maxChunk
        val frames = ArrayList<ByteArray>(totalChunks)
        for (i in 0 until totalChunks) {
            val start = i * maxChunk
            val end = minOf(start + maxChunk, bodyBytes.size)
            val chunkLen = end - start
            val frame = ByteArray(HawkNetProtocol.FRAME_HEADER_BYTES + chunkLen)
            writeHeader(frame, frameType, transferId, i, totalChunks)
            System.arraycopy(bodyBytes, start, frame, HawkNetProtocol.FRAME_HEADER_BYTES, chunkLen)
            frames.add(frame)
        }
        return frames
    }

    private fun wrapWithCrcAndGzip(raw: ByteArray): ByteArray {
        val crc = HawkNetProtocol.crc32(raw)
        val gz = HawkNetProtocol.gzip(raw)
        return ByteBuffer.allocate(4 + gz.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(crc)
            .put(gz)
            .array()
    }

    fun unwrapAndVerify(body: ByteArray): ByteArray {
        require(body.size >= 4) { "Truncated payload" }
        val expectedCrc = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val compressed = body.copyOfRange(4, body.size)
        val raw = HawkNetProtocol.gunzip(compressed)
        val actualCrc = HawkNetProtocol.crc32(raw)
        require(actualCrc == expectedCrc) {
            "CRC32 mismatch: expected $expectedCrc, got $actualCrc"
        }
        return raw
    }

    private fun writeHeader(
        frame: ByteArray,
        frameType: Byte,
        transferId: Int,
        chunkIndex: Int,
        totalChunks: Int,
    ) {
        val buf = ByteBuffer.wrap(frame, 0, HawkNetProtocol.FRAME_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        buf.put(HawkNetProtocol.PROTOCOL_VERSION.toByte())
        buf.put(frameType)
        buf.putShort((transferId and 0xFFFF).toShort())
        buf.putShort((chunkIndex and 0xFFFF).toShort())
        buf.putShort((totalChunks and 0xFFFF).toShort())
    }
}

internal class FrameReassembler {
    private data class Key(val frameType: Byte, val transferId: Int)
    private data class InFlight(val totalChunks: Int, val chunks: Array<ByteArray?>, var received: Int = 0)

    private val inFlight = HashMap<Key, InFlight>()

    fun onFrame(frame: ByteArray): HawkNetMessage? {
        if (frame.size < HawkNetProtocol.FRAME_HEADER_BYTES) return null
        val buf = ByteBuffer.wrap(frame, 0, HawkNetProtocol.FRAME_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        val protocolVersion = buf.get().toInt() and 0xFF
        if (protocolVersion != HawkNetProtocol.PROTOCOL_VERSION) return null
        val frameType = buf.get()
        val transferId = buf.short.toInt() and 0xFFFF
        val chunkIndex = buf.short.toInt() and 0xFFFF
        val totalChunks = buf.short.toInt() and 0xFFFF
        if (totalChunks <= 0 || chunkIndex >= totalChunks) return null

        val payload = frame.copyOfRange(HawkNetProtocol.FRAME_HEADER_BYTES, frame.size)
        val key = Key(frameType, transferId)
        val state = inFlight.getOrPut(key) { InFlight(totalChunks, arrayOfNulls(totalChunks)) }
        if (state.totalChunks != totalChunks) {
            inFlight.remove(key)
            return null
        }

        if (state.chunks[chunkIndex] == null) {
            state.chunks[chunkIndex] = payload
            state.received++
        }

        if (state.received < state.totalChunks) return null
        inFlight.remove(key)

        val totalBytes = state.chunks.sumOf { it?.size ?: 0 }
        val combined = ByteArray(totalBytes)
        var offset = 0
        for (chunk in state.chunks) {
            val c = chunk ?: return null
            System.arraycopy(c, 0, combined, offset, c.size)
            offset += c.size
        }

        return decodeMessage(frameType, combined)
    }

    private fun decodeMessage(frameType: Byte, body: ByteArray): HawkNetMessage? {
        return when (frameType) {
            HawkNetProtocol.FRAME_SYNC_DONE -> HawkNetMessage.SyncDone
            HawkNetProtocol.FRAME_MANIFEST -> {
                val raw = FrameCodec.unwrapAndVerify(body)
                HawkNetMessage.Manifest(ManifestCodec.decode(raw))
            }
            HawkNetProtocol.FRAME_WANT -> {
                val raw = String(FrameCodec.unwrapAndVerify(body), Charsets.UTF_8)
                val uuids = if (raw.isEmpty()) emptyList() else raw.split("\n").filter { it.isNotEmpty() }
                HawkNetMessage.Want(uuids)
            }
            HawkNetProtocol.FRAME_RECORD -> {
                val raw = FrameCodec.unwrapAndVerify(body)
                HawkNetMessage.Record(RecordEnvelope.fromWireBytes(raw))
            }
            HawkNetProtocol.FRAME_BUCKET_REQ -> {
                val raw = FrameCodec.unwrapAndVerify(body)
                HawkNetMessage.BucketReq(BucketCodec.decodeRequest(raw))
            }
            HawkNetProtocol.FRAME_BUCKET_UUIDS -> {
                val raw = FrameCodec.unwrapAndVerify(body)
                HawkNetMessage.BucketUuids(BucketCodec.decodeUuids(raw))
            }
            else -> null
        }
    }
}
