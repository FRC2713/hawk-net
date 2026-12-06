package org.frc2713.hawknet.protocol

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal object HawkNetProtocol {
    val RX_CHAR_UUID: UUID = UUID.fromString("27130002-7268-7220-7363-6f7574696e67")
    val TX_CHAR_UUID: UUID = UUID.fromString("27130003-7268-7220-7363-6f7574696e67")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val PEER_ID_BYTES = 4
    const val DIGEST_BYTES = 8
    const val SERVICE_DATA_BYTES = PEER_ID_BYTES + DIGEST_BYTES
    const val MAX_RECORD_JSON_BYTES = 32 * 1024
    const val FRAME_HEADER_BYTES = 7
    const val DEFAULT_MTU = 23
    const val REQUESTED_MTU = 517

    const val FRAME_MANIFEST: Byte = 0x01
    const val FRAME_WANT: Byte = 0x02
    const val FRAME_RECORD: Byte = 0x03
    const val FRAME_SYNC_DONE: Byte = 0x04

    fun computeStateDigest(sortedUuids: List<String>): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (i in sortedUuids.indices) {
            if (i > 0) md.update('\n'.code.toByte())
            md.update(sortedUuids[i].toByteArray(Charsets.UTF_8))
        }
        return md.digest().copyOf(DIGEST_BYTES)
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun encodeServiceData(peerIdBytes: ByteArray, stateDigest: ByteArray): ByteArray {
        require(peerIdBytes.size == PEER_ID_BYTES) { "peerId must be $PEER_ID_BYTES bytes" }
        require(stateDigest.size == DIGEST_BYTES) { "stateDigest must be $DIGEST_BYTES bytes" }
        return peerIdBytes + stateDigest
    }

    fun decodeServiceData(data: ByteArray): Pair<String, String>? {
        if (data.size < SERVICE_DATA_BYTES) return null
        val peerIdHex = toHex(data.copyOfRange(0, PEER_ID_BYTES))
        val digestHex = toHex(data.copyOfRange(PEER_ID_BYTES, SERVICE_DATA_BYTES))
        return peerIdHex to digestHex
    }

    fun shouldInitiate(localPeerIdHex: String, remotePeerIdHex: String): Boolean {
        return localPeerIdHex > remotePeerIdHex
    }

    fun gzip(input: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(input) }
        return bos.toByteArray()
    }

    fun gunzip(input: ByteArray, maxOutputBytes: Int = MAX_RECORD_JSON_BYTES * 4): ByteArray {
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
    val uuid: String,
    val recordType: String,
    val originPeerId: String,
    val hopCount: Int,
    val createdAtMs: Long,
    val jsonPayload: String,
) {
    fun toWireBytes(): ByteArray {
        val payloadBytes = jsonPayload.toByteArray(Charsets.UTF_8)
        require(payloadBytes.size <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
            "Record JSON exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
        }
        require(recordType.isNotBlank() && recordType.length <= 64) {
            "recordType must be 1..64 non-blank characters"
        }
        val obj = JSONObject().apply {
            put("uuid", uuid)
            put("recordType", recordType)
            put("originPeerId", originPeerId)
            put("hopCount", hopCount)
            put("createdAtMs", createdAtMs)
            put("jsonPayload", jsonPayload)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun fromWireBytes(bytes: ByteArray): RecordEnvelope {
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            val jsonPayload = obj.getString("jsonPayload")
            require(jsonPayload.toByteArray(Charsets.UTF_8).size <= HawkNetProtocol.MAX_RECORD_JSON_BYTES) {
                "Record JSON exceeds ${HawkNetProtocol.MAX_RECORD_JSON_BYTES} bytes"
            }
            val recordType = obj.optString("recordType", "match_report").ifBlank { "match_report" }
            return RecordEnvelope(
                uuid = obj.getString("uuid"),
                recordType = recordType,
                originPeerId = obj.getString("originPeerId"),
                hopCount = obj.getInt("hopCount"),
                createdAtMs = obj.getLong("createdAtMs"),
                jsonPayload = jsonPayload,
            )
        }
    }
}

internal sealed class HawkNetMessage {
    data class Manifest(val uuids: List<String>) : HawkNetMessage()
    data class Want(val uuids: List<String>) : HawkNetMessage()
    data class Record(val envelope: RecordEnvelope) : HawkNetMessage()
    data object SyncDone : HawkNetMessage()
}

internal object FrameCodec {
    fun maxChunkPayloadForMtu(mtu: Int): Int {
        val attPayload = (mtu - 3).coerceIn(20, 512)
        return (attPayload - HawkNetProtocol.FRAME_HEADER_BYTES).coerceAtLeast(13)
    }

    fun encode(message: HawkNetMessage, transferId: Int, mtu: Int): List<ByteArray> {
        val frameType: Byte
        val bodyBytes: ByteArray

        when (message) {
            is HawkNetMessage.Manifest -> {
                frameType = HawkNetProtocol.FRAME_MANIFEST
                bodyBytes = wrapWithCrcAndGzip(message.uuids.joinToString("\n").toByteArray(Charsets.UTF_8))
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
                val raw = String(FrameCodec.unwrapAndVerify(body), Charsets.UTF_8)
                val uuids = if (raw.isEmpty()) emptyList() else raw.split("\n").filter { it.isNotEmpty() }
                HawkNetMessage.Manifest(uuids)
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
            else -> null
        }
    }
}
