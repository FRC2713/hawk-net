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

    /** `flags` bit 2: the Peer can't put a Beacon in its Scan Response, so it serves it only over GATT. */
    val isGattOnly: Boolean
        get() = (flags and HawkNetProtocol.SCAN_FLAG_GATT_ONLY) != 0
}

internal object HawkNetProtocol {
    val RX_CHAR_UUID: UUID = UUID.fromString("27130002-7268-7220-7363-6f7574696e67")
    val TX_CHAR_UUID: UUID = UUID.fromString("27130003-7268-7220-7363-6f7574696e67")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Read-only characteristic serving this Peer's 12-byte Beacon (same bytes as the Scan Response Service Data). */
    val BEACON_CHAR_UUID: UUID = UUID.fromString("27130004-7268-7220-7363-6f7574696e67")

    const val PROTOCOL_VERSION = 1
    const val DEFAULT_SCAN_FLAGS = 0
    const val SCAN_FLAG_WILLINGNESS_MASK = 0x03
    /** Beacon `flags` bit 2: GATT-only Peer (no Service Data in its Scan Response). */
    const val SCAN_FLAG_GATT_ONLY = 0x04
    const val SCAN_FLAG_RESERVED_MASK = 0x08
    const val DEFAULT_ENVELOPE_FLAGS = 0

    /** Envelope `flags` bit 0: the sealed plaintext is raw-DEFLATE compressed before AES-256-GCM. */
    const val ENVELOPE_FLAG_DEFLATE = 0x01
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

    /** Cap on concurrently reassembling transfers per connection; oldest transfer is evicted first. */
    const val MAX_IN_FLIGHT_TRANSFERS = 8

    /** Cap on the reassembled body of one message (4B CRC32 + compressed/raw body). */
    const val MAX_REASSEMBLED_BODY_BYTES = MAX_ENVELOPE_PAYLOAD_BYTES * 4 + 1024

    /** Max chunks a valid message can span at minimum MTU 23 (12 bytes per chunk). */
    const val MAX_CHUNKS_PER_TRANSFER = MAX_REASSEMBLED_BODY_BYTES / 12 + 1

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    /** Thread-confined reusable SHA-256 digest; callers must not retain it across suspension points. */
    fun sha256(): MessageDigest = sha256Local.get().also { it.reset() }

    fun computeStateDigest(sortedUuids: List<String>): ByteArray =
        sha256OverSortedUuids(sortedUuids).copyOf(DIGEST_BYTES)

    fun computeChannelDigest(uuids: Collection<String>): ByteArray {
        val sorted = if (uuids.isEmpty()) emptyList() else uuids.sorted()
        return sha256OverSortedUuids(sorted).copyOf(CHANNEL_DIGEST_BYTES)
    }

    fun bucketForUuid(uuid: String): Int {
        val md = sha256()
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
        val md = sha256()
        for (i in sortedUuids.indices) {
            if (i > 0) md.update('\n'.code.toByte())
            md.update(sortedUuids[i].toByteArray(Charsets.UTF_8))
        }
        return md.digest()
    }

    fun toHex(bytes: ByteArray): String = toHex(bytes, 0, bytes.size)

    fun toHex(bytes: ByteArray, offset: Int, length: Int): String {
        val out = CharArray(length * 2)
        for (i in 0 until length) {
            val v = bytes[offset + i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character in \"$hex\"" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun encodeScanFlags(
        willingness: RelayWillingness,
        gattOnly: Boolean = false,
        reservedFlags: Int = 0,
    ): Int {
        require((reservedFlags and SCAN_FLAG_RESERVED_MASK.inv()) == 0) {
            "reservedFlags must only use bit 3 (0x00 or 0x08)"
        }
        val gattOnlyBit = if (gattOnly) SCAN_FLAG_GATT_ONLY else 0
        return reservedFlags or gattOnlyBit or (willingness.wireValue and SCAN_FLAG_WILLINGNESS_MASK)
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

    /**
     * Value for a GATT read of [BEACON_CHAR_UUID] at [offset], or `null` when the offset is past the end
     * (answer `GATT_INVALID_OFFSET`). Reads at offset 0 return all 12 bytes.
     */
    fun beaconReadResponse(beacon: ByteArray, offset: Int): ByteArray? {
        if (offset < 0 || offset > beacon.size) return null
        return beacon.copyOfRange(offset, beacon.size)
    }

    fun decodeServiceData(data: ByteArray): ServiceData? {
        if (data.size < SERVICE_DATA_BYTES) return null
        val versionAndFlags = data[0].toInt() and 0xFF
        val version = (versionAndFlags ushr 4) and 0x0F
        val flags = versionAndFlags and 0x0F
        if (version != PROTOCOL_VERSION) return null
        val peerIdHex = toHex(data, 1, PEER_ID_BYTES)
        val digestHex = toHex(data, 1 + PEER_ID_BYTES, DIGEST_BYTES)
        return ServiceData(
            protocolVersion = version,
            flags = flags,
            peerIdHex = peerIdHex,
            digestHex = digestHex,
        )
    }

    /**
     * Whether the local Peer opens the GATT connection for a Sync Session with the remote Peer.
     *
     * When exactly one side is a GATT-only Peer, that side initiates: it already knows both Beacons (it
     * reads the other's Scan Response), while the other side may never see its advertisement at all.
     * Otherwise Pairwise-Hash tie-breaking decides.
     */
    fun shouldInitiate(
        localPeerIdHex: String,
        remotePeerIdHex: String,
        localGattOnly: Boolean = false,
        remoteGattOnly: Boolean = false,
    ): Boolean {
        val local = localPeerIdHex.lowercase()
        val remote = remotePeerIdHex.lowercase()
        if (local == remote) return false
        if (localGattOnly != remoteGattOnly) return localGattOnly
        val localBytes = fromHex(local)
        val remoteBytes = fromHex(remote)
        require(localBytes.size == PEER_ID_BYTES) { "localPeerId must be $PEER_ID_BYTES bytes" }
        require(remoteBytes.size == PEER_ID_BYTES) { "remotePeerId must be $PEER_ID_BYTES bytes" }
        val localIsHigher = local > remote
        val minBytes = if (localIsHigher) remoteBytes else localBytes
        val maxBytes = if (localIsHigher) localBytes else remoteBytes
        val md = sha256()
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

    fun gunzip(
        input: ByteArray,
        offset: Int = 0,
        length: Int = input.size - offset,
        maxOutputBytes: Int = MAX_ENVELOPE_PAYLOAD_BYTES * 4,
    ): ByteArray {
        GZIPInputStream(ByteArrayInputStream(input, offset, length)).use { gis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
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

    fun crc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        val crc = CRC32()
        crc.update(bytes, offset, length)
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
    val copyTickets: Int? = null,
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
        require(copyTickets == null || copyTickets in 0..4)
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
     *   aadBytes | 1B hopCount | [1B Copy Tickets only in #84 mode] | 4B payloadLen | payloadBytes
     */
    fun toWireBytes(): ByteArray {
        val aad = aadBytes()
        return ByteBuffer.allocate(aad.size + (if (copyTickets == null) 1 else 2) + 4 + payloadBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(aad)
            .put(hopCount.toByte())
            .apply { if (copyTickets != null) put(copyTickets.toByte()) }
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
            copyTickets == other.copyTickets &&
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
        result = 31 * result + copyTickets.hashCode()
        result = 31 * result + payloadBytes.contentHashCode()
        return result
    }

    companion object {
        fun fromWireBytes(bytes: ByteArray, withTickets: Boolean = false): RecordEnvelope {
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
            require(buf.remaining() >= if (withTickets) 5 else 4)
            val tickets = if (withTickets) buf.get().toInt() and 0xFF else null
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
                copyTickets = tickets,
                payloadBytes = payloadBytes,
            )
        }
    }
}

internal data class AnchorGradient(val tag: Int, val minHops: Int, val score: Int) {
    init {
        require(tag in 0..65535 && minHops in 0..7 && score in 1..255)
    }

    companion object {
        const val LIMIT = 4

        fun subscriber(peerIdHex: String, channelIdHex: String): AnchorGradient {
            val hash = HawkNetProtocol.sha256()
            hash.update(HawkNetProtocol.fromHex(peerIdHex))
            val tag = ByteBuffer.wrap(hash.digest(HawkNetProtocol.fromHex(channelIdHex))).short.toInt() and 0xffff
            return AnchorGradient(tag, 0, HawkNetProtocol.MAX_ENCOUNTER_SCORE)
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
    // null uses the original v1 encoding, an empty list advertises no known Anchor.
    val anchors: List<AnchorGradient>? = null,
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
        if (anchors != null) {
            require(anchors.size <= AnchorGradient.LIMIT && anchors.distinctBy { it.tag }.size == anchors.size)
            if (isSubscribed) require(anchors.singleOrNull()?.minHops == 0)
            else require(anchors.all { it.minHops > 0 })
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

private fun ByteArrayOutputStream.putShort(v: Int) {
    write((v ushr 8) and 0xFF)
    write(v and 0xFF)
}

private fun ByteArrayOutputStream.putInt(v: Int) {
    write((v ushr 24) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 8) and 0xFF)
    write(v and 0xFF)
}

// Zero is an otherwise invalid UUID length. Only pack IDs with an exact text round trip.
internal fun packedUuid(text: String): UUID? {
    if (text.length != 36) return null
    val id = try { UUID.fromString(text) } catch (_: IllegalArgumentException) { return null }
    return id.takeIf { it.toString() == text }
}

private fun ByteArrayOutputStream.putUuidList(uuids: List<String>, label: String, compact: Boolean = false) {
    putInt(uuids.size)
    for (uuid in uuids) {
        val packed = if (compact) packedUuid(uuid) else null
        if (packed != null) {
            write(0)
            write(ByteBuffer.allocate(16).putLong(packed.mostSignificantBits).putLong(packed.leastSignificantBits).array())
            continue
        }
        val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
        require(uuidBytes.isNotEmpty() && uuidBytes.size <= HawkNetProtocol.MAX_UUID_BYTES) {
            "$label UUID length invalid: ${uuidBytes.size}"
        }
        write(uuidBytes.size)
        write(uuidBytes)
    }
}

private fun ByteBuffer.getUuidList(label: String, compact: Boolean = false): List<String> {
    require(remaining() >= 4) { "Truncated $label uuidCount" }
    val uuidCount = int
    require(uuidCount >= 0) { "Negative uuidCount in $label" }
    val uuids = ArrayList<String>(uuidCount.coerceAtMost(1024))
    for (j in 0 until uuidCount) {
        require(remaining() >= 1) { "Truncated $label UUID length" }
        val uuidLen = get().toInt() and 0xFF
        if (compact && uuidLen == 0) {
            require(remaining() >= 16) { "Truncated packed UUID" }
            uuids.add(UUID(long, long).toString())
            continue
        }
        require(uuidLen in 1..HawkNetProtocol.MAX_UUID_BYTES && remaining() >= uuidLen) {
            "Invalid $label UUID length: $uuidLen"
        }
        val uuidBytes = ByteArray(uuidLen)
        get(uuidBytes)
        uuids.add(String(uuidBytes, Charsets.UTF_8))
    }
    return uuids
}

internal object ManifestCodec {
    private const val FLAG_SUBSCRIBED = 0x01
    private const val FLAG_BUCKETED = 0x02
    private const val FLAG_ANCHORS = 0x04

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
    fun encode(channels: List<ChannelManifest>, compact: Boolean = false): ByteArray {
        require(channels.size <= 0xFFFF) { "Manifest channel count exceeds 65535" }
        val out = ByteArrayOutputStream()
        out.putShort(channels.size)
        for (ch in channels) {
            val idBytes = HawkNetProtocol.fromHex(ch.channelIdHex)
            require(idBytes.size == HawkNetProtocol.CHANNEL_ID_BYTES)
            val digestBytes = HawkNetProtocol.fromHex(ch.channelDigestHex)
            require(digestBytes.size == HawkNetProtocol.CHANNEL_DIGEST_BYTES)
            out.write(idBytes)
            var flags = 0
            if (ch.isSubscribed) flags = flags or FLAG_SUBSCRIBED
            if (ch.isBucketed) flags = flags or FLAG_BUCKETED
            if (ch.anchors != null) flags = flags or FLAG_ANCHORS
            out.write(flags)
            out.write(ch.minHopsToSubscriber and 0xFF)
            out.write(ch.encounterScore and 0xFF)
            ch.anchors?.let { anchors ->
                out.write(anchors.size)
                for (anchor in anchors) {
                    out.putShort(anchor.tag)
                    out.write(anchor.minHops)
                    out.write(anchor.score)
                }
            }
            out.write(digestBytes)
            if (ch.isBucketed) {
                for (bucketHash in ch.bucketHashes) {
                    out.putInt(bucketHash)
                }
            } else {
                out.putUuidList(ch.uuids, label = "Manifest", compact = compact)
            }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray, allowAnchors: Boolean = false, compact: Boolean = false): List<ChannelManifest> {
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
            val anchors = if (allowAnchors && flags and FLAG_ANCHORS != 0) {
                require(buf.hasRemaining())
                val count = buf.get().toInt() and 0xff
                require(count <= AnchorGradient.LIMIT && buf.remaining() >= count * 4 + HawkNetProtocol.CHANNEL_DIGEST_BYTES)
                List(count) {
                    AnchorGradient(buf.short.toInt() and 0xffff, buf.get().toInt() and 0xff, buf.get().toInt() and 0xff)
                }
            } else null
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
                        anchors = anchors,
                        bucketHashes = hashes,
                        minHopsToSubscriber = minHopsToSubscriber,
                        encounterScore = encounterScore,
                    ),
                )
            } else {
                val uuids = buf.getUuidList(label = "manifest", compact = compact)
                channels.add(
                    ChannelManifest(
                        channelIdHex = HawkNetProtocol.toHex(idBytes),
                        isSubscribed = isSubscribed,
                        channelDigestHex = digestHex,
                        anchors = anchors,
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
        out.putShort(channels.size)
        for (ch in channels) {
            val idBytes = HawkNetProtocol.fromHex(ch.channelIdHex)
            require(idBytes.size == HawkNetProtocol.CHANNEL_ID_BYTES)
            out.write(idBytes)
            out.putUuidList(ch.uuids, label = "Bucket")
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
            val uuids = buf.getUuidList(label = "bucket UUIDs")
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

    fun encode(
        message: HawkNetMessage,
        transferId: Int,
        mtu: Int,
        compactManifest: Boolean = false,
        compactWant: Boolean = false,
        remoteManifest: List<ChannelManifest>? = null,
    ): List<ByteArray> {
        val frameType: Byte
        val bodyBytes: ByteArray

        when (message) {
            is HawkNetMessage.Manifest -> {
                frameType = HawkNetProtocol.FRAME_MANIFEST
                val raw = ManifestCodec.encode(message.channels, compactManifest)
                bodyBytes = if (compactManifest) wrapCompact(raw) else wrapWithCrcAndGzip(raw)
            }
            is HawkNetMessage.Want -> {
                frameType = HawkNetProtocol.FRAME_WANT
                bodyBytes = if (compactWant) {
                    indexedWant(message.uuids, remoteManifest) ?: run {
                        val out = ByteArrayOutputStream()
                        out.putUuidList(message.uuids, "WANT", compact = true)
                        wrapCompact(out.toByteArray())
                    }
                } else wrapWithCrcAndGzip(message.uuids.joinToString("\n").toByteArray(Charsets.UTF_8))
            }
            is HawkNetMessage.Record -> {
                frameType = HawkNetProtocol.FRAME_RECORD
                // Envelope ciphertext is incompressible (plaintext is DEFLATEd before sealing), so no gzip.
                bodyBytes = wrapWithCrc(message.envelope.toWireBytes())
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

    // Both endpoints retain the immutable opening Manifest. Never index bucket replies.
    private fun indexedWant(ids: List<String>, manifest: List<ChannelManifest>?): ByteArray? {
        if (manifest == null) return null
        val positions = HashMap<String, Int>()
        if (ids.isNotEmpty()) {
            var index = 0
            for (channel in manifest) for (id in channel.uuids) {
                if (index > 0xffff) return null
                positions[id] = index++
            }
        }
        val raw = ByteArrayOutputStream()
        for (id in ids) raw.putShort(positions[id] ?: return null)
        return byteArrayOf(2) + wrapWithCrc(raw.toByteArray())
    }

    private fun wrapCompact(raw: ByteArray): ByteArray {
        // A gzip member alone needs at least 18 bytes.
        if (raw.size < 18) return byteArrayOf(0) + wrapWithCrc(raw)
        val zipped = wrapWithCrcAndGzip(raw)
        return if (raw.size + 4 <= zipped.size) byteArrayOf(0) + wrapWithCrc(raw) else byteArrayOf(1) + zipped
    }

    private fun wrapWithCrc(raw: ByteArray): ByteArray {
        val out = ByteArray(4 + raw.size)
        ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(HawkNetProtocol.crc32(raw))
        System.arraycopy(raw, 0, out, 4, raw.size)
        return out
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
        val raw = HawkNetProtocol.gunzip(body, offset = 4)
        val actualCrc = HawkNetProtocol.crc32(raw)
        require(actualCrc == expectedCrc) {
            "CRC32 mismatch: expected $expectedCrc, got $actualCrc"
        }
        return raw
    }

    /** Verifies an uncompressed `CRC32 || raw` body (used by `RECORD`) and returns the raw bytes. */
    fun unwrapAndVerifyUncompressed(body: ByteArray): ByteArray {
        require(body.size >= 4) { "Truncated payload" }
        val expectedCrc = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val actualCrc = HawkNetProtocol.crc32(body, offset = 4)
        require(actualCrc == expectedCrc) {
            "CRC32 mismatch: expected $expectedCrc, got $actualCrc"
        }
        return body.copyOfRange(4, body.size)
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

internal class FrameReassembler(
    private val allowAnchors: Boolean = false,
    private val withTickets: Boolean = false,
    private val compactManifest: Boolean = false,
    private val compactWant: Boolean = false,
    private val localManifest: () -> List<ChannelManifest>? = { null },
) {
    private data class Key(val frameType: Byte, val transferId: Int)
    private class InFlight(val totalChunks: Int) {
        val chunks: HashMap<Int, ByteArray> = HashMap()
        var bytes: Int = 0
    }

    // Insertion-ordered so the oldest stalled transfer is evicted first when the cap is hit.
    private val inFlight = LinkedHashMap<Key, InFlight>()

    internal val inFlightCount: Int
        get() = inFlight.size

    fun onFrame(frame: ByteArray): HawkNetMessage? {
        if (frame.size < HawkNetProtocol.FRAME_HEADER_BYTES) return null
        val buf = ByteBuffer.wrap(frame, 0, HawkNetProtocol.FRAME_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        val protocolVersion = buf.get().toInt() and 0xFF
        if (protocolVersion != HawkNetProtocol.PROTOCOL_VERSION) return null
        val frameType = buf.get()
        val transferId = buf.short.toInt() and 0xFFFF
        val chunkIndex = buf.short.toInt() and 0xFFFF
        val totalChunks = buf.short.toInt() and 0xFFFF
        if (totalChunks <= 0 || totalChunks > HawkNetProtocol.MAX_CHUNKS_PER_TRANSFER || chunkIndex >= totalChunks) {
            return null
        }

        val payloadLen = frame.size - HawkNetProtocol.FRAME_HEADER_BYTES
        val key = Key(frameType, transferId)

        // Fast path: single-chunk message never touches the in-flight map.
        if (totalChunks == 1) {
            inFlight.remove(key)
            if (payloadLen > HawkNetProtocol.MAX_REASSEMBLED_BODY_BYTES) return null
            return decodeMessage(frameType, frame.copyOfRange(HawkNetProtocol.FRAME_HEADER_BYTES, frame.size))
        }

        var state = inFlight[key]
        if (state != null && state.totalChunks != totalChunks) {
            inFlight.remove(key)
            return null
        }
        if (state == null) {
            while (inFlight.size >= HawkNetProtocol.MAX_IN_FLIGHT_TRANSFERS) {
                val oldest = inFlight.keys.iterator()
                oldest.next()
                oldest.remove()
            }
            state = InFlight(totalChunks)
            inFlight[key] = state
        }

        if (!state.chunks.containsKey(chunkIndex)) {
            if (state.bytes + payloadLen > HawkNetProtocol.MAX_REASSEMBLED_BODY_BYTES) {
                inFlight.remove(key)
                return null
            }
            state.chunks[chunkIndex] = frame.copyOfRange(HawkNetProtocol.FRAME_HEADER_BYTES, frame.size)
            state.bytes += payloadLen
        }

        if (state.chunks.size < state.totalChunks) return null
        inFlight.remove(key)

        val combined = ByteArray(state.bytes)
        var offset = 0
        for (idx in 0 until state.totalChunks) {
            val c = state.chunks[idx] ?: return null
            System.arraycopy(c, 0, combined, offset, c.size)
            offset += c.size
        }

        return decodeMessage(frameType, combined)
    }

    private fun unwrapCompact(body: ByteArray): ByteArray {
        require(body.size >= 5) { "Truncated compact message" }
        val payload = body.copyOfRange(1, body.size)
        return when (body[0].toInt()) {
            0 -> FrameCodec.unwrapAndVerifyUncompressed(payload)
            1 -> FrameCodec.unwrapAndVerify(payload)
            else -> throw IllegalArgumentException("Unknown compression")
        }
    }

    private fun decodeMessage(frameType: Byte, body: ByteArray): HawkNetMessage? {
        return when (frameType) {
            HawkNetProtocol.FRAME_SYNC_DONE -> HawkNetMessage.SyncDone
            HawkNetProtocol.FRAME_MANIFEST -> {
                val raw = if (compactManifest) unwrapCompact(body) else FrameCodec.unwrapAndVerify(body)
                HawkNetMessage.Manifest(ManifestCodec.decode(raw, allowAnchors, compactManifest))
            }
            HawkNetProtocol.FRAME_WANT -> {
                if (compactWant) {
                    if (body.firstOrNull()?.toInt() == 2) {
                        val raw = FrameCodec.unwrapAndVerifyUncompressed(body.copyOfRange(1, body.size))
                        require(raw.size % 2 == 0) { "Truncated WANT index" }
                        val manifest = requireNotNull(localManifest())
                        if (raw.isEmpty()) return HawkNetMessage.Want(emptyList())
                        val ids = manifest.flatMap { it.uuids }
                        val input = ByteBuffer.wrap(raw)
                        return HawkNetMessage.Want(List(raw.size / 2) {
                            val index = input.short.toInt() and 0xffff
                            require(index < ids.size) { "Invalid WANT index" }
                            ids[index]
                        })
                    }
                    val buf = ByteBuffer.wrap(unwrapCompact(body))
                    val ids = buf.getUuidList("WANT", compact = true)
                    require(!buf.hasRemaining()) { "Trailing bytes in WANT" }
                    return HawkNetMessage.Want(ids)
                }
                val raw = String(FrameCodec.unwrapAndVerify(body), Charsets.UTF_8)
                val uuids = if (raw.isEmpty()) emptyList() else raw.split("\n").filter { it.isNotEmpty() }
                HawkNetMessage.Want(uuids)
            }
            HawkNetProtocol.FRAME_RECORD -> {
                val raw = FrameCodec.unwrapAndVerifyUncompressed(body)
                HawkNetMessage.Record(RecordEnvelope.fromWireBytes(raw, withTickets))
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
