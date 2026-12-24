package org.frc2713.hawknet

import kotlinx.coroutines.flow.Flow
import org.frc2713.hawknet.engine.MeshEngine
import org.frc2713.hawknet.protocol.ChannelInvite
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Thrown by [HawkNetChannel.publish] when a Record with the same [uuid] already exists in [channelIdHex].
 */
class DuplicateRecordException(
    val channelIdHex: String,
    val uuid: String,
) : IllegalStateException("Record with uuid '$uuid' already exists in channel '$channelIdHex'")

/**
 * Channel-scoped handle for publishing and observing end-to-end encrypted [HawkNetRecord]s.
 *
 * Obtained from [HawkNetClient.createChannel], [HawkNetClient.joinChannel],
 * [HawkNetClient.joinFromUri], or [HawkNetClient.joinedChannels].
 */
class HawkNetChannel internal constructor(
    val channelIdHex: String,
    val name: String?,
    private val inviteKey: InviteKey,
    private val engine: MeshEngine,
) {
    /**
     * Encrypts and stores a new immutable JSON Record in this Channel and triggers Mesh propagation.
     *
     * @param recordType Short non-blank type tag (e.g. [RecordTypes.MATCH_REPORT]), up to 64 UTF-8 bytes.
     * @param jsonPayload UTF-8 JSON string, up to 32 KB.
     * @param uuid Optional UUID string; defaults to a newly generated random UUID.
     * @param ttlSec Envelope lifetime in seconds for foreign Relay Buffers; defaults to 7,200 s (2 hours).
     * @return The decrypted [HawkNetRecord] stored locally.
     * @throws DuplicateRecordException if a Record with [uuid] already exists in this Channel.
     */
    suspend fun publish(
        recordType: String,
        jsonPayload: String,
        uuid: String = engine.newRecordUuid(),
        ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC,
    ): HawkNetRecord = engine.publish(
        channelIdHex = channelIdHex,
        recordType = recordType,
        jsonPayload = jsonPayload,
        uuid = uuid,
        ttlSec = ttlSec,
    )

    fun observeRecords(): Flow<List<HawkNetRecord>> = engine.observeRecords(channelIdHex)

    fun observeRecordsByType(recordType: String): Flow<List<HawkNetRecord>> =
        engine.observeRecordsByType(channelIdHex, recordType)

    /**
     * Observes raw encrypted [HawkNetEnvelope]s stored locally for this Channel without decrypting them.
     */
    fun observeRawEnvelopes(): Flow<List<HawkNetEnvelope>> = engine.observeRawEnvelopes(channelIdHex)

    suspend fun getLatestByType(recordType: String): HawkNetRecord? =
        engine.getLatestByType(channelIdHex, recordType)

    /**
     * Deletes all locally stored Records for this Channel without propagating tombstones.
     * Nearby Peers in the Mesh will automatically re-sync their Records back to this Peer.
     */
    suspend fun clearLocalRecords() = engine.clearLocalRecords(channelIdHex)

    internal class InviteKey(private val bytes: ByteArray) {
        private var revoked = false

        @Synchronized
        fun encode(name: String?): String {
            check(!revoked) { "Channel has been left; invite URI is revoked" }
            return ChannelInvite.encodeUri(bytes, name)
        }

        @Synchronized
        fun revoke() {
            revoked = true
            bytes.fill(0)
        }
    }

    internal fun withName(name: String?): HawkNetChannel =
        if (this.name == name) this else HawkNetChannel(channelIdHex, name, inviteKey, engine)

    /**
     * Encodes this Channel's 256-bit key and optional label as a shareable
     * `hawknet://v1/channel?k=<base64url-32B-key>&name=<optional-label>` Channel Invite URI.
     *
     * @throws IllegalStateException if [leave] has been called on this Channel.
     */
    fun toInviteUri(): String = inviteKey.encode(name)

    /** Unsubscribes from this Channel and removes its persisted key from local storage. */
    suspend fun leave() = engine.leaveChannel(channelIdHex)

    internal fun revoke() = inviteKey.revoke()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HawkNetChannel) return false
        return channelIdHex == other.channelIdHex && name == other.name
    }

    override fun hashCode(): Int = 31 * channelIdHex.hashCode() + (name?.hashCode() ?: 0)

    override fun toString(): String = "HawkNetChannel(channelIdHex=$channelIdHex, name=$name)"
}
