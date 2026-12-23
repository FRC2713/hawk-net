package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol

internal enum class FocusMode {
    OFF, RANKED, STRICT, ADAPTIVE, RESERVED;

    val adaptive: Boolean get() = this == ADAPTIVE || this == RESERVED
}

/** Each holder tracks at most three distinct non-progress recipients per stored Record. */
internal class FocusHistory {
    private enum class Status { PENDING, SENT }

    private val recipients = mutableMapOf<RecordKey, MutableMap<String, Status>>()

    @Synchronized
    fun retain(keys: Set<RecordKey>) {
        recipients.keys.retainAll(keys)
    }

    /** A pending send occupies a slot until it succeeds or is released. */
    @Synchronized
    fun reserve(key: RecordKey, peer: String, allowLast: Boolean = true): Boolean {
        val peers = recipients.getOrPut(key) { mutableMapOf() }
        peers[peer]?.let { return it == Status.SENT }
        if (peers.size >= 3 || (!allowLast && peers.size >= 2)) return false
        peers[peer] = Status.PENDING
        return true
    }

    @Synchronized
    fun finish(key: RecordKey, peer: String, sent: Boolean) {
        val peers = recipients[key] ?: return
        if (peers[peer] != Status.PENDING) return
        if (sent) peers[peer] = Status.SENT else peers.remove(peer)
        if (peers.isEmpty()) recipients.remove(key)
    }
}

/** Compare the distances advertised before the Peers learn from this exchange. */
internal class FocusSession(
    private val mode: FocusMode,
    private val history: FocusHistory,
    private val peer: String,
    localManifest: List<ChannelManifest>,
    remoteManifest: List<ChannelManifest>,
    private val firstSeenMs: Long? = null,
) {
    private val local = localManifest.associateBy { it.channelIdHex }
    private val remote = remoteManifest.associateBy { it.channelIdHex }
    private val reserveLast = mode == FocusMode.RESERVED && localManifest.none { it.isSubscribed }
    private val pending = mutableSetOf<RecordKey>()

    private fun distance(channel: ChannelManifest?): Int = when {
        channel == null -> HawkNetProtocol.UNKNOWN_HOPS
        channel.isSubscribed -> 0
        else -> channel.minHopsToSubscriber
    }

    private fun progress(receiver: ChannelManifest?, holder: ChannelManifest?): Boolean {
        val routes = receiver?.anchors ?: return distance(receiver) < distance(holder)
        return routes.any { route ->
            val previous = holder?.anchors?.firstOrNull { it.tag == route.tag }
            route.minHops < (previous?.minHops ?: HawkNetProtocol.UNKNOWN_HOPS)
        }
    }

    fun pullProgress(channel: ChannelManifest): Boolean = progress(local[channel.channelIdHex], channel)

    enum class Priority { SUBSCRIBER, PROGRESS, FALLBACK }

    fun priority(channel: String): Priority = when {
        remote[channel]?.isSubscribed == true -> Priority.SUBSCRIBER
        progress(remote[channel], local[channel]) -> Priority.PROGRESS
        else -> Priority.FALLBACK
    }

    // Only non-progress Focus consumes slots. Hop count includes any subscriber reset.
    fun allow(key: RecordKey, sendHops: Int, share: Int? = null, receivedAtMs: Long? = null): Boolean {
        val spray = share?.let { it > 0 } ?: (sendHops <= HawkNetProtocol.SPRAY_MAX_HOPS)
        if (spray || priority(key.channelIdHex) != Priority.FALLBACK) return true
        if (mode == FocusMode.STRICT || mode == FocusMode.ADAPTIVE) return false
        if (mode == FocusMode.OFF) return true
        // Keep the last fallback for a neighbour discovered after this copy arrived.
        val allowLast = !reserveLast ||
            (firstSeenMs != null && receivedAtMs != null && firstSeenMs > receivedAtMs)
        if (!history.reserve(key, peer, allowLast)) return false
        pending.add(key)
        return true
    }

    fun sent(key: RecordKey) {
        if (pending.remove(key)) history.finish(key, peer, true)
    }

    fun finish(sent: Boolean) {
        for (key in pending) history.finish(key, peer, sent)
        pending.clear()
    }
}
