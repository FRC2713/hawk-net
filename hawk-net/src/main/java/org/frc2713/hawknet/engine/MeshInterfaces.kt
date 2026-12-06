package org.frc2713.hawknet.engine

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.protocol.HawkNetProtocol

internal data class PeerIdentity(
    val peerIdBytes: ByteArray,
    val peerIdHex: String,
) {
    init {
        require(peerIdBytes.size == HawkNetProtocol.PEER_ID_BYTES) {
            "peerIdBytes must be ${HawkNetProtocol.PEER_ID_BYTES} bytes"
        }
        require(peerIdHex == HawkNetProtocol.toHex(peerIdBytes)) {
            "peerIdHex must match lowercase hex of peerIdBytes"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerIdentity) return false
        return peerIdHex == other.peerIdHex
    }

    override fun hashCode(): Int = peerIdHex.hashCode()

    companion object {
        fun fromBytes(bytes: ByteArray): PeerIdentity {
            val copy = bytes.copyOf()
            return PeerIdentity(copy, HawkNetProtocol.toHex(copy))
        }

        fun fromHex(hex: String): PeerIdentity {
            val normalized = hex.lowercase()
            require(normalized.length == HawkNetProtocol.PEER_ID_BYTES * 2) {
                "peerIdHex must be ${HawkNetProtocol.PEER_ID_BYTES * 2} hex characters"
            }
            val bytes = ByteArray(HawkNetProtocol.PEER_ID_BYTES)
            for (i in bytes.indices) {
                bytes[i] = normalized.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return PeerIdentity(bytes, normalized)
        }
    }
}

internal interface MeshLocalStore {
    fun observeAll(): Flow<List<HawkNetRecord>>
    fun observeByType(recordType: String): Flow<List<HawkNetRecord>>
    suspend fun getLatestByType(recordType: String): HawkNetRecord?
    suspend fun getAllUuidsSorted(): List<String>
    suspend fun getByUuids(uuids: List<String>): List<HawkNetRecord>
    suspend fun insertIgnore(record: HawkNetRecord): Boolean
    suspend fun deleteAll()
}

internal interface MeshConnection {
    val remoteAddress: String
    val mtu: Int
    val incomingFrames: ReceiveChannel<ByteArray>
    suspend fun sendFrame(frame: ByteArray)
    fun close()
}

internal interface MeshTransportCallbacks {
    fun onAdvertisementReceived(address: String, rssi: Int, serviceData: ByteArray)
    fun onIncomingConnection(connection: MeshConnection)
    fun onTransportLog(message: String)
}

internal interface MeshTransport {
    fun start(callbacks: MeshTransportCallbacks): Boolean
    fun stop()
    suspend fun updateAdvertisement(serviceData: ByteArray)
    suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection?
}

internal data class MeshEngineConfig(
    val schedulerIntervalMs: Long = 500L,
    val stalePeerTimeoutMs: Long = 15_000L,
    val syncRetryCooldownMs: Long = 4_000L,
    val digestDebounceMs: Long = 150L,
    val sessionTimeoutMs: Long = 90_000L,
)
